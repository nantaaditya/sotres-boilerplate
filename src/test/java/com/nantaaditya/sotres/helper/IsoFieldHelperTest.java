package com.nantaaditya.sotres.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.support.LogCapture;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import com.solab.iso8583.IsoValue;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("IsoFieldHelper")
@ExtendWith(MockitoExtension.class)
class IsoFieldHelperTest {

  @Mock
  private IsoMessage isoMessage;

  @SuppressWarnings("unchecked")
  private IsoValue<Object> mockIsoValue(String value) {
    return new IsoValue<>(IsoType.ALPHA, value, value.length());
  }

  @Nested
  @DisplayName("getMTI(int)")
  class GetMTI {

    @Test
    @DisplayName("converts 0x0200 to '0200'")
    void getMTI_purchaseRequest_returns0200() {
      assertThat(IsoFieldHelper.getMTI(0x0200)).isEqualTo("0200");
    }

    @Test
    @DisplayName("converts 0x0210 to '0210'")
    void getMTI_purchaseResponse_returns0210() {
      assertThat(IsoFieldHelper.getMTI(0x0210)).isEqualTo("0210");
    }

    @Test
    @DisplayName("converts 0x0800 to '0800'")
    void getMTI_networkRequest_returns0800() {
      assertThat(IsoFieldHelper.getMTI(0x0800)).isEqualTo("0800");
    }

    @Test
    @DisplayName("converts 0x0810 to '0810'")
    void getMTI_networkResponse_returns0810() {
      assertThat(IsoFieldHelper.getMTI(0x0810)).isEqualTo("0810");
    }

    @Test
    @DisplayName("converts 0x0220 to '0220'")
    void getMTI_adviceRequest_returns0220() {
      assertThat(IsoFieldHelper.getMTI(0x0220)).isEqualTo("0220");
    }
  }

  @Nested
  @DisplayName("isMTIRequest(int)")
  class IsMTIRequest {

    @ParameterizedTest(name = "MTI {0} is request: {1}")
    @CsvSource({
        "512, true",    // 0x0200 - function digit '0' = request
        "528, false",   // 0x0210 - function digit '1' = response
        "544, true",    // 0x0220 - function digit '2' = advice
        "560, false",   // 0x0230 - function digit '3' = advice response
        "2048, true",   // 0x0800 - function digit '0' = network request
        "2064, false",  // 0x0810 - function digit '1' = network response
    })
    @DisplayName("correctly identifies request MTI by function digit")
    void isMTIRequest_variousMTIs_returnsCorrectResult(int mti, boolean expected) {
      assertThat(IsoFieldHelper.isMTIRequest(mti)).isEqualTo(expected);
    }
  }

  @Nested
  @DisplayName("isMTIResponse(int)")
  class IsMTIResponse {

    @ParameterizedTest(name = "MTI {0} is response: {1}")
    @CsvSource({
        "512, false",   // 0x0200 - function digit '0' = request
        "528, true",    // 0x0210 - function digit '1' = response
        "544, false",   // 0x0220 - function digit '2' = advice
        "560, true",    // 0x0230 - function digit '3' = advice response
        "2048, false",  // 0x0800 - network request
        "2064, true",   // 0x0810 - network response
    })
    @DisplayName("correctly identifies response MTI by function digit")
    void isMTIResponse_variousMTIs_returnsCorrectResult(int mti, boolean expected) {
      assertThat(IsoFieldHelper.isMTIResponse(mti)).isEqualTo(expected);
    }
  }

  @Nested
  @DisplayName("substring(String, int, int)")
  class Substring {

    @Test
    @DisplayName("returns substring for valid start and end indices")
    void substring_validRange_returnsSubstring() {
      assertThat(IsoFieldHelper.substring("abcdefgh", 2, 5)).isEqualTo("cde");
    }

    @Test
    @DisplayName("returns null for null input")
    void substring_nullInput_returnsNull() {
      assertThat(IsoFieldHelper.substring(null, 0, 3)).isNull();
    }

    @Test
    @DisplayName("returns blank string unchanged when input is blank")
    void substring_blankInput_returnsBlank() {
      assertThat(IsoFieldHelper.substring("   ", 0, 2)).isEqualTo("   ");
    }

    @Test
    @DisplayName("returns original string when start equals end")
    void substring_startEqualsEnd_returnsOriginal() {
      assertThat(IsoFieldHelper.substring("abcde", 3, 3)).isEqualTo("abcde");
    }

    @Test
    @DisplayName("returns original string when start is greater than end")
    void substring_startGreaterThanEnd_returnsOriginal() {
      assertThat(IsoFieldHelper.substring("abcde", 4, 2)).isEqualTo("abcde");
    }
  }

  @Nested
  @DisplayName("substring(String, int)")
  class SubstringFromStart {

    @Test
    @DisplayName("returns from start index to end of string")
    void substring_zeroEnd_returnsFromStartToEnd() {
      assertThat(IsoFieldHelper.substring("abcde", 2)).isEqualTo("cde");
    }
  }

  @Nested
  @DisplayName("setApprovalCode")
  class ApprovalCode {

    private final IsoMessage reply = new IsoMessage();

    @ParameterizedTest
    @CsvSource({
        "1,          000001",
        "123,        000123",
        "12345,      012345",
        "123456,     123456",
        "1234567890, 567890"
    })
    @DisplayName("fills DE38 with six characters, padding a short code and keeping the end of a long one")
    void setApprovalCode_anyLength_fillsSixCharacters(String approvalCode, String expected) {
      IsoFieldHelper.setApprovalCode(reply, approvalCode);

      assertThat(IsoFields.of(reply).approvalCode()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "        "})
    @DisplayName("fills DE38 with zeros and warns with the RRN when the code is blank")
    void setApprovalCode_blank_fillsZerosAndWarns(String approvalCode) {
      reply.setField(37, IsoType.ALPHA.value("rrn000000038", 12));

      try (LogCapture logs = LogCapture.start()) {
        IsoFieldHelper.setApprovalCode(reply, approvalCode);

        assertThat(IsoFields.of(reply).approvalCode()).isEqualTo("000000");
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
            assertThat(logs.warnings()).anyMatch(warning -> warning.contains("rrn000000038")));
      }
    }

    @Test
    @DisplayName("leaves DE38 untouched when there is no approval code")
    void setApprovalCode_null_leavesFieldUnset() {
      IsoFieldHelper.setApprovalCode(reply, null);

      assertThat(reply.hasField(38)).isFalse();
    }
  }
}
