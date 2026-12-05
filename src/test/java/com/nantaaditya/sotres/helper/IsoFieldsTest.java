package com.nantaaditya.sotres.helper;

import static org.assertj.core.api.Assertions.assertThat;

import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("IsoFields")
class IsoFieldsTest {

  private final IsoMessage message = new IsoMessage();

  private IsoFields with(int dataElement, String value) {
    message.setField(dataElement, IsoType.LLVAR.value(value));
    return IsoFields.of(message);
  }

  @Test
  @DisplayName("an absent data element, and an absent message, read as null")
  void absentElement_readsNull() {
    assertThat(IsoFields.of(message).rrn()).isNull();
    assertThat(IsoFields.of(null).rrn()).isNull();
  }

  @Test
  @DisplayName("reflects a field set after the view was created")
  void view_followsTheMessage() {
    IsoFields fields = IsoFields.of(message);

    message.setField(37, IsoType.LLVAR.value("rrn-1"));

    assertThat(fields.rrn()).isEqualTo("rrn-1");
  }

  @ParameterizedTest
  @CsvSource({"000000150000, 150000", "00000001500D, 0", "1500.5, 0", "' 1500', 0", "1e3, 0"})
  @DisplayName("only digits count as an amount")
  void amount_onlyDigits(String de4, String expected) {
    assertThat(with(4, de4).amountInMinorUnits()).isEqualByComparingTo(new BigDecimal(expected));
  }

  @ParameterizedTest
  @CsvSource({"C00000250, 250", "D00000250, -250", "D00000000, 0", "X00000250, 0", "c00000250, 0"})
  @DisplayName("the fee is positive for a credit, negative for a debit and zero when unreadable")
  void fee_isSigned(String de28, String expected) {
    assertThat(with(28, de28).signedFeeInMinorUnits()).isEqualByComparingTo(new BigDecimal(expected));
  }

  @Test
  @DisplayName("no DE28 means no fee, and it counts as readable")
  void fee_absent_isZero() {
    IsoFields fields = IsoFields.of(message);

    assertThat(fields.hasReadableFee()).isTrue();
    assertThat(fields.signedFeeInMinorUnits()).isEqualByComparingTo(BigDecimal.ZERO);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PI00", "AB02XY", "not-tlv"})
  @DisplayName("an empty, missing or unparsable PI is no product indicator")
  void productIndicator_missing(String de48) {
    assertThat(with(48, de48).hasProductIndicator()).isFalse();
  }

  @Test
  @DisplayName("an empty PI stays empty in the selector and the correlation id")
  void emptyProductIndicator_isKeptEmpty() {
    IsoFields fields = with(48, "PI00");

    assertThat(fields.selector()).endsWith("-");
    assertThat(fields.correlationId()).startsWith(".NA|");
  }
}
