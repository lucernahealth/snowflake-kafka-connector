package com.snowflake.kafka.connector.internal.streaming.schemaevolution;

import com.snowflake.kafka.connector.internal.KCLogger;
import io.confluent.kafka.schemaregistry.client.CachedSchemaRegistryClient;
import java.util.Map;
import org.apache.avro.Schema;

public class FetchSchemaClient {
  private static final KCLogger LOGGER = new KCLogger(FetchSchemaClient.class.getName());
  private static CachedSchemaRegistryClient srClient;
  private static FetchSchemaClient instance;

  private FetchSchemaClient() {
    srClient = new CachedSchemaRegistryClient(registryUrl(System.getenv()), 1_000);
  }

  // The connector config does not carry the registry URL, so read the worker's converter setting.
  static String registryUrl(Map<String, String> env) {
    String url = env.get("CONNECT_VALUE_CONVERTER_SCHEMA_REGISTRY_URL");
    if (url == null || url.isEmpty()) {
      url = "http://localhost:8081";
    }
    return url;
  }

  public static FetchSchemaClient getInstance() {
    if (instance == null) {
      instance = new FetchSchemaClient();
    }
    return instance;
  }

  public Schema getSchema(String subject) {
    try {
      String schemaStr = srClient.getLatestSchemaMetadata(subject).getSchema();
      return new Schema.Parser().parse(schemaStr);
    } catch (Exception e) {
      LOGGER.warn(
          "Could not read schema for subject {} from Schema Registry, using stock column types: {}",
          subject,
          e.toString());
      return null;
    }
  }
}
