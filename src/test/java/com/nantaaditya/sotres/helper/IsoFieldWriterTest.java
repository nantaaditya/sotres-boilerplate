package com.nantaaditya.sotres.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nantaaditya.sotres.model.constant.PackagerConstant;
import com.solab.iso8583.IsoMessage;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("IsoFieldWriter")
class IsoFieldWriterTest {

  private final MessageFactoryHelper factoryHelper = new MessageFactoryHelper(PackagerConstant.DEFAULT);
  private final IsoFieldWriter writer = new IsoFieldWriter(factoryHelper);
  private IsoMessage reply;

  @BeforeEach
  void newReply() {
    reply = (IsoMessage) factoryHelper.getDefaultMessageFactory().newMessage(0x210);
  }

  @Test
  @DisplayName("writes each value with the type and length the packager defines for the reply")
  void writesValues() {
    // 102 is LLVAR(28), 41 is ALPHA(16), 18 is NUMERIC(4) in the default packager
    writer.write(reply, Map.of(102, "REF123456", 41, "TERM1", 18, "5411"));

    assertThat(reply.getField(102).toString()).isEqualTo("REF123456");
    assertThat(reply.getField(41).toString()).startsWith("TERM1");
    assertThat(reply.getField(18).toString()).isEqualTo("5411");
  }

  @Test
  @DisplayName("an empty or absent map changes nothing")
  void nothingToWrite() {
    assertThatCode(() -> writer.write(reply, Map.of())).doesNotThrowAnyException();
    assertThatCode(() -> writer.write(reply, null)).doesNotThrowAnyException();
    assertThat(reply.hasField(102)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(ints = {38, 39})
  @DisplayName("refuses the fields that belong to the approval code and the response code")
  void refusesReservedFields(int field) {
    assertThatThrownBy(() -> writer.write(reply, Map.of(field, "00")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DE" + field);
  }

  @Test
  @DisplayName("refuses a field the packager does not define for the reply")
  void refusesUndefinedField() {
    assertThatThrownBy(() -> writer.write(reply, Map.of(54, "0000000100")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DE54")
        .hasMessageContaining("0210");
  }

  @Test
  @DisplayName("refuses a value longer than the packager allows for a fixed length field")
  void refusesTooLongValue() {
    assertThatThrownBy(() -> writer.write(reply, Map.of(41, "X".repeat(17))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DE41");
  }

  @Test
  @DisplayName("limits a variable length field to what its length prefix can hold")
  void limitsVariableLengthFieldToItsPrefix() {
    assertThatCode(() -> writer.write(reply, Map.of(102, "X".repeat(99)))).doesNotThrowAnyException();
    assertThatThrownBy(() -> writer.write(reply, Map.of(102, "X".repeat(100))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DE102");
  }

  @ParameterizedTest
  @ValueSource(strings = {"54A1", "٥٤١١"})
  @DisplayName("refuses anything but ASCII digits in a numeric field")
  void refusesNonDigitsInNumericField(String value) {
    assertThatThrownBy(() -> writer.write(reply, Map.of(18, value)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DE18");
  }

  @Test
  @DisplayName("refuses a missing value")
  void refusesNullValue() {
    Map<Integer, String> fields = new HashMap<>();
    fields.put(102, null);

    assertThatThrownBy(() -> writer.write(reply, fields))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("DE102");
  }

  @Test
  @DisplayName("writes nothing when one of the fields is refused")
  void allOrNothing() {
    Map<Integer, String> fields = new HashMap<>();
    fields.put(102, "REF1");
    fields.put(54, "1");

    assertThatThrownBy(() -> writer.write(reply, fields)).isInstanceOf(IllegalArgumentException.class);
    assertThat(reply.hasField(102)).isFalse();
  }
}
