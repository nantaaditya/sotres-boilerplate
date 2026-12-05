package com.nantaaditya.sotres.properties.embedded;

import org.springframework.boot.context.properties.bind.DefaultValue;

public record IsoMessageNetworkConfiguration(
    int reconnectInterval,
    int timeOut,
    boolean scheduledEchoEnabled,
    int echoInterval,
    boolean autoSignOnEnabled,
    @DefaultValue("15000") int signOnRetryInterval,
    @DefaultValue("3") int echoMaxFailure
) {

  public IsoMessageNetworkConfiguration {
    // fail at startup: otherwise this only surfaces once a connection is established
    requirePositive("sign-on-retry-interval", signOnRetryInterval);
    requirePositive("echo-max-failure", echoMaxFailure);
  }

  private static void requirePositive(String property, int value) {
    if (value <= 0) {
      throw new IllegalArgumentException(
          "iso8583.configuration.network." + property + " must be above 0, was " + value);
    }
  }
}
