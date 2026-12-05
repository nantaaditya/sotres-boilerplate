package com.nantaaditya.sotres.model.dto;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@DisplayName("IsoSelector")
class IsoSelectorTest {

  @ParameterizedTest(name = "DE3={0} DE48={1}")
  @CsvSource(nullValues = "-", value = {
      "000000, PI02QR,   20.00-QR",
      "'',     PI02QR,   20.NA-QR",
      "-,      PI02QR,   20.NA-QR",
      "000000, AT04PURC, 20.00-NA",
      "000000, -,        20.00-NA"
  })
  @DisplayName("is made of the MTI digits, the processing code and the product indicator")
  void of_buildsTheSelector(String processingCode, String additionalData, String selector) {
    assertThat(IsoSelector.of("0200", processingCode, additionalData)).isEqualTo(selector);
  }
}
