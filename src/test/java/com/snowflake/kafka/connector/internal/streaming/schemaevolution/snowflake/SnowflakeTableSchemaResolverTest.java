package com.snowflake.kafka.connector.internal.streaming.schemaevolution.snowflake;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.snowflake.kafka.connector.Utils;
import com.snowflake.kafka.connector.internal.TestUtils;
import com.snowflake.kafka.connector.internal.streaming.schemaevolution.ColumnInfos;
import com.snowflake.kafka.connector.internal.streaming.schemaevolution.FetchSchemaClient;
import com.snowflake.kafka.connector.internal.streaming.schemaevolution.TableSchema;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.connect.data.Decimal;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaAndValue;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.json.JsonConverter;
import org.apache.kafka.connect.sink.SinkRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class SnowflakeTableSchemaResolverTest {

  private final SnowflakeTableSchemaResolver schemaResolver = new SnowflakeTableSchemaResolver();
  private FetchSchemaClient originalInstance;
  private FetchSchemaClient mockInstance;

  @BeforeEach
  public void setUp() throws Exception {
    Field instanceField = FetchSchemaClient.class.getDeclaredField("instance");
    instanceField.setAccessible(true);
    originalInstance = (FetchSchemaClient) instanceField.get(null);
    mockInstance = mock(FetchSchemaClient.class);
    instanceField.set(null, mockInstance);
  }

  @AfterEach
  public void tearDown() throws Exception {
    Field instanceField = FetchSchemaClient.class.getDeclaredField("instance");
    instanceField.setAccessible(true);
    instanceField.set(null, originalInstance);
  }

  @Test
  public void testGetColumnTypesWithoutSchema() throws JsonProcessingException {
    String columnName = "test";
    String nonExistingColumnName = "random";
    ObjectMapper mapper = new ObjectMapper();
    JsonConverter jsonConverter = new JsonConverter();
    Map<String, ?> config = Collections.singletonMap("schemas.enable", false);
    jsonConverter.configure(config, false);
    Map<String, String> jsonMap = new HashMap<>();
    jsonMap.put(columnName, "value");
    SchemaAndValue schemaAndValue =
        jsonConverter.toConnectData("topic", mapper.writeValueAsBytes(jsonMap));
    SinkRecord recordWithoutSchema =
        new SinkRecord(
            "topic",
            0,
            null,
            null,
            schemaAndValue.schema(),
            schemaAndValue.value(),
            0,
            System.currentTimeMillis(),
            TimestampType.CREATE_TIME);

    String processedColumnName = Utils.quoteNameIfNeeded(columnName);
    String processedNonExistingColumnName = Utils.quoteNameIfNeeded(nonExistingColumnName);
    TableSchema tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            recordWithoutSchema, Collections.singletonList(processedColumnName));

    assertThat(tableSchema.getColumnInfos())
        .containsExactlyInAnyOrderEntriesOf(
            Collections.singletonMap(processedColumnName, new ColumnInfos("VARCHAR", null)));
    // Get non-existing column name should return nothing
    tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            recordWithoutSchema, Collections.singletonList(processedNonExistingColumnName));
    assertThat(tableSchema.getColumnInfos()).isEmpty();
  }

  @Test
  public void testGetColumnTypesWithSchema() {
    JsonConverter converter = new JsonConverter();
    Map<String, String> converterConfig = new HashMap<>();
    converterConfig.put("schemas.enable", "true");
    converter.configure(converterConfig, false);
    SchemaAndValue schemaAndValue =
        converter.toConnectData(
            "topic", TestUtils.JSON_WITH_SCHEMA.getBytes(StandardCharsets.UTF_8));
    String columnName1 = Utils.quoteNameIfNeeded("regionid");
    String columnName2 = Utils.quoteNameIfNeeded("gender");
    SinkRecord recordWithoutSchema =
        new SinkRecord(
            "topic",
            0,
            null,
            null,
            schemaAndValue.schema(),
            schemaAndValue.value(),
            0,
            System.currentTimeMillis(),
            TimestampType.CREATE_TIME);

    TableSchema tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            recordWithoutSchema, Arrays.asList(columnName1, columnName2));

    assertThat(tableSchema.getColumnInfos().get(columnName1).getColumnType()).isEqualTo("VARCHAR");
    assertThat(tableSchema.getColumnInfos().get(columnName1).getComments()).isEqualTo("doc");
    assertThat(tableSchema.getColumnInfos().get(columnName2).getColumnType()).isEqualTo("VARCHAR");
    assertThat(tableSchema.getColumnInfos().get(columnName2).getComments()).isNull();
  }

  @Test
  public void testLucernaTypesMapping_ZonedTimestamp() {
    String avroSchemaJson =
        "{\"type\": \"record\", \"name\": \"Value\", \"fields\": ["
            + "{\"name\": \"last_login\", \"type\": [\"null\", {\"type\": \"string\","
            + " \"connect.version\": 1, \"connect.name\": \"io.debezium.time.ZonedTimestamp\"}]},"
            + "{\"name\": \"date_joined\", \"type\": {\"type\": \"string\","
            + " \"connect.version\": 1, \"connect.name\": \"io.debezium.time.ZonedTimestamp\"}},"
            + "{\"name\": \"regular_field\", \"type\": \"string\"}]}";
    when(mockInstance.getSchema("test-topic-value"))
        .thenReturn(new org.apache.avro.Schema.Parser().parse(avroSchemaJson));

    Schema connectSchema =
        SchemaBuilder.struct()
            .name("Value")
            .field("last_login", Schema.OPTIONAL_STRING_SCHEMA)
            .field("date_joined", Schema.STRING_SCHEMA)
            .field("regular_field", Schema.STRING_SCHEMA)
            .build();
    Struct value =
        new Struct(connectSchema)
            .put("last_login", "2023-01-01T10:00:00Z")
            .put("date_joined", "2023-01-01T08:00:00Z")
            .put("regular_field", "test");

    TableSchema tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            record("test-topic", connectSchema, value),
            columns("last_login", "date_joined", "regular_field"));

    assertThat(columnType(tableSchema, "last_login")).isEqualTo("TIMESTAMP_TZ");
    assertThat(columnType(tableSchema, "date_joined")).isEqualTo("TIMESTAMP_TZ");
    assertThat(columnType(tableSchema, "regular_field"))
        .isEqualTo(stockType(connectSchema, "regular_field"));
  }

  @Test
  public void testLucernaTypesMapping_AllTimestampTypes() {
    // Avro types as Debezium writes them.
    String[][] fields = {
      {"zoned_timestamp", "io.debezium.time.ZonedTimestamp", "string"},
      {"zoned_time", "io.debezium.time.ZonedTime", "string"},
      {"date_field", "io.debezium.time.Date", "int"},
      {"time_field", "io.debezium.time.Time", "int"},
      {"micro_time", "io.debezium.time.MicroTime", "long"},
      {"timestamp", "io.debezium.time.Timestamp", "long"},
      {"micro_timestamp", "io.debezium.time.MicroTimestamp", "long"},
      {"zoned_timestamp_named", "io.debezium.time.ZonedTimestamp", "string"},
      {"zoned_time_named", "io.debezium.time.ZonedTime", "string"}
    };
    StringBuilder avroFields = new StringBuilder();
    SchemaBuilder connectBuilder = SchemaBuilder.struct().name("TestRecord");
    for (String[] f : fields) {
      avroFields
          .append(avroFields.length() == 0 ? "" : ",")
          .append("{\"name\": \"" + f[0] + "\", \"type\": {\"type\": \"" + f[2] + "\",")
          .append(" \"connect.name\": \"" + f[1] + "\"}}");
      // The converter may or may not copy connect.name onto the Connect schema.
      connectBuilder.field(
          f[0],
          f[0].endsWith("_named") ? SchemaBuilder.string().name(f[1]).build() : connectType(f[2]));
    }
    String avroSchemaJson =
        "{\"type\": \"record\", \"name\": \"TestRecord\", \"fields\": [" + avroFields + "]}";
    when(mockInstance.getSchema("test-topic-value"))
        .thenReturn(new org.apache.avro.Schema.Parser().parse(avroSchemaJson));

    Schema connectSchema = connectBuilder.build();
    Struct value = new Struct(connectSchema);
    for (String[] f : fields) {
      value.put(f[0], f[2].equals("int") ? (Object) 1 : f[2].equals("long") ? (Object) 1L : "text");
    }

    TableSchema tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            record("test-topic", connectSchema, value),
            columns(
                "zoned_timestamp",
                "zoned_time",
                "date_field",
                "time_field",
                "micro_time",
                "timestamp",
                "micro_timestamp",
                "zoned_timestamp_named",
                "zoned_time_named"));

    assertThat(columnType(tableSchema, "zoned_timestamp")).isEqualTo("TIMESTAMP_TZ");
    assertThat(columnType(tableSchema, "zoned_time")).isEqualTo("TIME");
    assertThat(columnType(tableSchema, "date_field")).isEqualTo("DATE");
    assertThat(columnType(tableSchema, "time_field")).isEqualTo("TIME(3)");
    assertThat(columnType(tableSchema, "micro_time")).isEqualTo("TIME(6)");
    assertThat(columnType(tableSchema, "timestamp")).isEqualTo("TIMESTAMP_NTZ(3)");
    assertThat(columnType(tableSchema, "micro_timestamp")).isEqualTo("TIMESTAMP_NTZ(6)");
    assertThat(columnType(tableSchema, "zoned_timestamp_named")).isEqualTo("TIMESTAMP_TZ");
    assertThat(columnType(tableSchema, "zoned_time_named")).isEqualTo("TIME");
  }

  @Test
  public void testComplexDebeziumSchema() {
    String zonedTs =
        "{\"type\": \"string\", \"connect.version\": 1, \"connect.name\":"
            + " \"io.debezium.time.ZonedTimestamp\"}";
    String uuid =
        "{\"type\": \"string\", \"connect.version\": 1, \"connect.name\":"
            + " \"io.debezium.data.Uuid\"}";
    String json =
        "{\"type\": \"string\", \"connect.version\": 1, \"connect.name\":"
            + " \"io.debezium.data.Json\"}";
    String avroSchemaJson =
        "{\"type\": \"record\", \"name\": \"Value\", \"fields\": ["
            + "{\"name\": \"tenant\", \"type\": \"string\"},"
            + "{\"name\": \"password\", \"type\": \"string\"},"
            + "{\"name\": \"last_login\", \"type\": [\"null\", "
            + zonedTs
            + "]},"
            + "{\"name\": \"is_superuser\", \"type\": \"boolean\"},"
            + "{\"name\": \"date_joined\", \"type\": "
            + zonedTs
            + "},"
            + "{\"name\": \"created\", \"type\": "
            + zonedTs
            + "},"
            + "{\"name\": \"modified\", \"type\": "
            + zonedTs
            + "},"
            + "{\"name\": \"removed\", \"type\": [\"null\", "
            + zonedTs
            + "]},"
            + "{\"name\": \"uuid\", \"type\": "
            + uuid
            + "},"
            + "{\"name\": \"metadata\", \"type\": "
            + json
            + "},"
            + "{\"name\": \"tenant_id\", \"type\": [\"null\", "
            + uuid
            + "]},"
            + "{\"name\": \"small_int\", \"type\": [\"null\", \"int\"]},"
            + "{\"name\": \"big_int\", \"type\": [\"null\", \"long\"]},"
            + "{\"name\": \"ratio\", \"type\": [\"null\", \"double\"]},"
            + "{\"name\": \"score\", \"type\": [\"null\", \"float\"]},"
            + "{\"name\": \"amount\", \"type\": [\"null\", {\"type\": \"bytes\","
            + " \"logicalType\": \"decimal\", \"precision\": 38, \"scale\": 4}]},"
            + "{\"name\": \"born\", \"type\": [\"null\", {\"type\": \"int\","
            + " \"logicalType\": \"date\"}]},"
            + "{\"name\": \"text_date\", \"type\": [\"null\", \"string\"]},"
            + "{\"name\": \"text_time\", \"type\": [\"null\", \"string\"]},"
            + "{\"name\": \"text_micro_time\", \"type\": [\"null\", \"string\"]},"
            + "{\"name\": \"text_timestamp\", \"type\": [\"null\", \"string\"]},"
            + "{\"name\": \"text_micro_timestamp\", \"type\": [\"null\", \"string\"]},"
            + "{\"name\": \"text_interval\", \"type\": [\"null\", \"string\"]}]}";
    when(mockInstance.getSchema("test-topic-value"))
        .thenReturn(new org.apache.avro.Schema.Parser().parse(avroSchemaJson));

    Schema connectSchema =
        SchemaBuilder.struct()
            .name("Value")
            .field("tenant", Schema.STRING_SCHEMA)
            .field("password", Schema.STRING_SCHEMA)
            .field("last_login", Schema.OPTIONAL_STRING_SCHEMA)
            .field("is_superuser", Schema.BOOLEAN_SCHEMA)
            .field("date_joined", Schema.STRING_SCHEMA)
            .field("created", Schema.STRING_SCHEMA)
            .field("modified", Schema.STRING_SCHEMA)
            .field("removed", Schema.OPTIONAL_STRING_SCHEMA)
            .field("uuid", Schema.STRING_SCHEMA)
            .field("metadata", Schema.STRING_SCHEMA)
            .field("tenant_id", Schema.OPTIONAL_STRING_SCHEMA)
            .field("small_int", Schema.OPTIONAL_INT32_SCHEMA)
            .field("big_int", Schema.OPTIONAL_INT64_SCHEMA)
            .field("ratio", Schema.OPTIONAL_FLOAT64_SCHEMA)
            .field("score", Schema.OPTIONAL_FLOAT32_SCHEMA)
            .field("amount", Decimal.builder(4).optional().build())
            .field("born", org.apache.kafka.connect.data.Date.builder().optional().build())
            .field("text_date", Schema.OPTIONAL_STRING_SCHEMA)
            .field("text_time", Schema.OPTIONAL_STRING_SCHEMA)
            .field("text_micro_time", Schema.OPTIONAL_STRING_SCHEMA)
            .field("text_timestamp", Schema.OPTIONAL_STRING_SCHEMA)
            .field("text_micro_timestamp", Schema.OPTIONAL_STRING_SCHEMA)
            .field("text_interval", Schema.OPTIONAL_STRING_SCHEMA)
            .field("not_in_registry", Schema.OPTIONAL_INT64_SCHEMA)
            .build();
    Struct value =
        new Struct(connectSchema)
            .put("tenant", "test-tenant")
            .put("password", "password123")
            .put("last_login", "2023-01-01T10:00:00Z")
            .put("is_superuser", false)
            .put("date_joined", "2023-01-01T08:00:00Z")
            .put("created", "2023-01-01T08:00:00Z")
            .put("modified", "2023-01-01T09:00:00Z")
            .put("removed", null)
            .put("uuid", "123e4567-e89b-12d3-a456-426614174000")
            .put("metadata", "{\"key\": \"value\"}")
            .put("tenant_id", "456e7890-e89b-12d3-a456-426614174001")
            .put("small_int", 7)
            .put("big_int", 8_000_000_000L)
            .put("ratio", 1.5)
            .put("score", 2.5f)
            .put("amount", new BigDecimal("12345.6789"))
            .put("born", new java.util.Date(0L))
            .put("text_date", "2023-01-01")
            .put("text_time", "10:00:00")
            .put("text_micro_time", "10:00:00.123456")
            .put("text_timestamp", "2023-01-01T10:00:00")
            .put("text_micro_timestamp", "2023-01-01T10:00:00.123456")
            .put("text_interval", "P1Y2M3DT4H5M6S")
            .put("not_in_registry", 9L);
    SinkRecord record = record("test-topic", connectSchema, value);

    TableSchema zoned =
        schemaResolver.resolveTableSchemaFromRecord(
            record,
            Arrays.asList(
                "\"LAST_LOGIN\"", "\"DATE_JOINED\"", "\"CREATED\"", "\"MODIFIED\"", "\"REMOVED\""));
    for (String column :
        Arrays.asList(
            "\"LAST_LOGIN\"", "\"DATE_JOINED\"", "\"CREATED\"", "\"MODIFIED\"", "\"REMOVED\"")) {
      assertThat(columnType(zoned, column)).isEqualTo("TIMESTAMP_TZ");
    }

    TableSchema stock =
        schemaResolver.resolveTableSchemaFromRecord(
            record,
            Arrays.asList(
                "\"TENANT\"",
                "\"PASSWORD\"",
                "\"IS_SUPERUSER\"",
                "\"UUID\"",
                "\"METADATA\"",
                "\"TENANT_ID\""));
    assertThat(columnType(stock, "\"TENANT\"")).isEqualTo(stockType(connectSchema, "tenant"));
    assertThat(columnType(stock, "\"PASSWORD\"")).isEqualTo(stockType(connectSchema, "password"));
    assertThat(columnType(stock, "\"IS_SUPERUSER\""))
        .isEqualTo(stockType(connectSchema, "is_superuser"));
    assertThat(columnType(stock, "\"UUID\"")).isEqualTo(stockType(connectSchema, "uuid"));
    assertThat(columnType(stock, "\"METADATA\"")).isEqualTo(stockType(connectSchema, "metadata"));
    assertThat(columnType(stock, "\"TENANT_ID\"")).isEqualTo(stockType(connectSchema, "tenant_id"));

    // Fields without a marker keep the stock mapper's type.
    String[] unmarked = {
      "small_int",
      "big_int",
      "ratio",
      "score",
      "amount",
      "born",
      "text_date",
      "text_time",
      "text_micro_time",
      "text_timestamp",
      "text_micro_timestamp",
      "text_interval",
      "not_in_registry"
    };
    TableSchema others = schemaResolver.resolveTableSchemaFromRecord(record, columns(unmarked));
    for (String name : unmarked) {
      assertThat(columnType(others, name)).as(name).isEqualTo(stockType(connectSchema, name));
    }
    assertThat(columnType(others, "small_int")).isEqualTo("INT");
    assertThat(columnType(others, "big_int")).isEqualTo("BIGINT");
    assertThat(columnType(others, "ratio")).isEqualTo("DOUBLE");
    assertThat(columnType(others, "text_date")).isEqualTo(stockType(connectSchema, "text_date"));
    assertThat(columnType(others, "text_interval"))
        .isEqualTo(stockType(connectSchema, "text_interval"));
  }

  @Test
  public void testLucernaTypesMapping_NullableUnionTypeBugFix() {
    String avroSchemaJson =
        "{\"type\": \"record\", \"name\": \"TestRecord\", \"fields\": ["
            + "{\"name\": \"nullable_timestamp\", \"type\": [\"null\", {\"type\": \"string\","
            + " \"connect.version\": 1, \"connect.name\": \"io.debezium.time.ZonedTimestamp\"}]},"
            + "{\"name\": \"nullable_time\", \"type\": [\"null\", {\"type\": \"string\","
            + " \"connect.version\": 1, \"connect.name\": \"io.debezium.time.ZonedTime\"}]},"
            + "{\"name\": \"nullable_uuid\", \"type\": [\"null\", {\"type\": \"string\","
            + " \"connect.version\": 1, \"connect.name\": \"io.debezium.data.Uuid\"}]},"
            + "{\"name\": \"nullable_regular\", \"type\": [\"null\", \"string\"]},"
            + "{\"name\": \"non_nullable_timestamp\", \"type\": {\"type\": \"string\","
            + " \"connect.version\": 1, \"connect.name\": \"io.debezium.time.ZonedTimestamp\"}}]}";
    when(mockInstance.getSchema("test-topic-value"))
        .thenReturn(new org.apache.avro.Schema.Parser().parse(avroSchemaJson));

    Schema connectSchema =
        SchemaBuilder.struct()
            .name("TestRecord")
            .field("nullable_timestamp", Schema.OPTIONAL_STRING_SCHEMA)
            .field("nullable_time", Schema.OPTIONAL_STRING_SCHEMA)
            .field("nullable_uuid", Schema.OPTIONAL_STRING_SCHEMA)
            .field("nullable_regular", Schema.OPTIONAL_STRING_SCHEMA)
            .field("non_nullable_timestamp", Schema.STRING_SCHEMA)
            .build();
    Struct value =
        new Struct(connectSchema)
            .put("nullable_timestamp", "2023-01-01T10:00:00Z")
            .put("nullable_time", "10:00:00Z")
            .put("nullable_uuid", "123e4567-e89b-12d3-a456-426614174000")
            .put("nullable_regular", "regular_value")
            .put("non_nullable_timestamp", "2023-01-01T11:00:00Z");

    TableSchema tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            record("test-topic", connectSchema, value),
            columns(
                "nullable_timestamp",
                "nullable_time",
                "nullable_uuid",
                "nullable_regular",
                "non_nullable_timestamp"));

    assertThat(columnType(tableSchema, "nullable_timestamp")).isEqualTo("TIMESTAMP_TZ");
    assertThat(columnType(tableSchema, "nullable_time")).isEqualTo("TIME");
    assertThat(columnType(tableSchema, "non_nullable_timestamp")).isEqualTo("TIMESTAMP_TZ");
    assertThat(columnType(tableSchema, "nullable_uuid"))
        .isEqualTo(stockType(connectSchema, "nullable_uuid"));
    assertThat(columnType(tableSchema, "nullable_regular"))
        .isEqualTo(stockType(connectSchema, "nullable_regular"));
  }

  @Test
  public void testLucernaTypesFallbackWhenSchemaUnavailable() {
    when(mockInstance.getSchema("test-topic-value")).thenReturn(null);

    Schema connectSchema =
        SchemaBuilder.struct()
            .name("TestRecord")
            .field("timestamp_field", Schema.STRING_SCHEMA)
            .field("regular_field", Schema.STRING_SCHEMA)
            .field("boolean_field", Schema.BOOLEAN_SCHEMA)
            .build();
    Struct value =
        new Struct(connectSchema)
            .put("timestamp_field", "2023-01-01T10:00:00Z")
            .put("regular_field", "test")
            .put("boolean_field", true);

    TableSchema tableSchema =
        schemaResolver.resolveTableSchemaFromRecord(
            record("test-topic", connectSchema, value),
            columns("timestamp_field", "regular_field", "boolean_field"));

    verify(mockInstance, atLeastOnce()).getSchema("test-topic-value");
    assertThat(columnType(tableSchema, "timestamp_field"))
        .isEqualTo(stockType(connectSchema, "timestamp_field"));
    assertThat(columnType(tableSchema, "regular_field"))
        .isEqualTo(stockType(connectSchema, "regular_field"));
    assertThat(columnType(tableSchema, "boolean_field"))
        .isEqualTo(stockType(connectSchema, "boolean_field"));
  }

  private static SinkRecord record(String topic, Schema schema, Struct value) {
    return new SinkRecord(
        topic,
        0,
        null,
        null,
        schema,
        value,
        0,
        System.currentTimeMillis(),
        TimestampType.CREATE_TIME);
  }

  private static Schema connectType(String avroType) {
    return avroType.equals("int")
        ? Schema.INT32_SCHEMA
        : avroType.equals("long") ? Schema.INT64_SCHEMA : Schema.STRING_SCHEMA;
  }

  private static List<String> columns(String... names) {
    return Arrays.stream(names).map(Utils::quoteNameIfNeeded).collect(Collectors.toList());
  }

  private static String stockType(Schema connectSchema, String name) {
    Schema fieldSchema = connectSchema.field(name).schema();
    return new SnowflakeColumnTypeMapper().mapToColumnType(fieldSchema.type(), fieldSchema.name());
  }

  private static String columnType(TableSchema tableSchema, String column) {
    return tableSchema.getColumnInfos().get(Utils.quoteNameIfNeeded(column)).getColumnType();
  }
}
