package com.nantaaditya.sotres.properties.embedded;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

@DisplayName("IsoMessageNetworkConfiguration")
class IsoMessageNetworkConfigurationTest {

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("rejects a sign on retry interval that is not above zero")
  void signOnRetryInterval_mustBePositive(int value) {
    assertThatThrownBy(() -> new IsoMessageNetworkConfiguration(1, 1, false, 1, true, value, 3, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sign-on-retry-interval")
        .hasMessageContaining(String.valueOf(value));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("rejects an echo failure limit that is not above zero")
  void echoMaxFailure_mustBePositive(int value) {
    assertThatThrownBy(() -> new IsoMessageNetworkConfiguration(1, 1, false, 1, true, 1, value, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("echo-max-failure");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("rejects an idle timeout that is not above zero")
  void idleTimeout_mustBePositive(int value) {
    assertThatThrownBy(() -> new IsoMessageNetworkConfiguration(1, 1, false, 1, true, 1, 1, value))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("idle-timeout");
  }

  @Test
  @DisplayName("a configuration that does not mention them gets the defaults")
  void missingValues_getDefaults() {
    IsoMessageNetworkConfiguration network = new Binder(new MapConfigurationPropertySource(
        Map.of("network.reconnect-interval", "60000")))
        .bind("network", IsoMessageNetworkConfiguration.class)
        .get();

    assertThat(network.signOnRetryInterval()).isEqualTo(15_000);
    assertThat(network.echoMaxFailure()).isEqualTo(3);
    assertThat(network.idleTimeout()).isEqualTo(60_000);
  }
}
