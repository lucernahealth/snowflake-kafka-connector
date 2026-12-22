package com.snowflake.kafka.connector.internal.streaming.schemaevolution;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import org.junit.jupiter.api.Test;

public class FetchSchemaClientTest {

  @Test
  public void registryUrlComesFromTheWorkerConverterSetting() {
    assertThat(
            FetchSchemaClient.registryUrl(
                Collections.singletonMap(
                    "CONNECT_VALUE_CONVERTER_SCHEMA_REGISTRY_URL", "http://registry:8081")))
        .isEqualTo("http://registry:8081");
  }

  @Test
  public void registryUrlDefaultsToLocalhostWhenNotSet() {
    assertThat(FetchSchemaClient.registryUrl(Collections.emptyMap()))
        .isEqualTo("http://localhost:8081");
    assertThat(
            FetchSchemaClient.registryUrl(
                Collections.singletonMap("CONNECT_VALUE_CONVERTER_SCHEMA_REGISTRY_URL", "")))
        .isEqualTo("http://localhost:8081");
  }
}
