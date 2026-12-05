package com.nantaaditya.sotres.model.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("AdditionalData")
class AdditionalDataTest {

  @Test
  @DisplayName("pack writes what parse reads, in the same order")
  void packAndParse_roundTrip() {
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("PI", "QR");
    tags.put("AT", "PURCHASE");

    String packed = AdditionalData.pack(tags);

    assertThat(packed).isEqualTo("PI02QRAT08PURCHASE");
    assertThat(AdditionalData.parse(packed)).containsExactly(entry("PI", "QR"), entry("AT", "PURCHASE"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"not-tlv", "PI09QR", "PI02QRzz", "PI-1"})
  @DisplayName("an unparsable value throws from parse and is empty for routing")
  void unparsable_failsInTwoWays(String raw) {
    assertThatThrownBy(() -> AdditionalData.parse(raw))
        .isInstanceOfAny(IllegalArgumentException.class, IndexOutOfBoundsException.class);
    assertThat(AdditionalData.tagsOrEmpty(raw)).isEmpty();
  }

  @Test
  @DisplayName("the product indicator falls back when there is none")
  void productIndicator_fallsBack() {
    assertThat(AdditionalData.productIndicator("PI02QR", "NA")).isEqualTo("QR");
    assertThat(AdditionalData.productIndicator(null, "NA")).isEqualTo("NA");
  }
}
