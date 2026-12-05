package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.dto.AdditionalData;
import com.nantaaditya.sotres.model.dto.IsoSelector;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import com.solab.iso8583.IsoValue;
import java.util.Map;
import java.util.Optional;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;

@Log4j2
public class IsoFieldHelper {

  private static final int APPROVAL_CODE_LENGTH = 6;

  private IsoFieldHelper() { }

  public static String getMTI(int type) {
    try {
      String mti = Integer.toHexString(type);
      return StringUtils.leftPad(mti, 4, '0');
    } catch (Exception e) {
      log.error(AppLogMessage.message("#Network - cannot convert ISO8583 MTI. with message : {}", e.getMessage()).error(e));
    }
    return "";
  }

  public static boolean isMTIRequest(int type) {
    String mti = getMTI(type);
    if (mti == null || mti.length() < 4) {
      return false;
    }

    char functionDigit = mti.charAt(2);

    return switch (functionDigit) {
      case '0', '2', '4' -> true; // 0=Req, 2=Advice, 4=Notif
      case '1', '3', '5' -> false; // 1=ReqRes, 3=AdvRes, 5=NotifRes
      default -> false;
    };
  }

  public static boolean isMTIResponse(int type) {
    String mti = getMTI(type);
    if (mti == null || mti.length() < 4) {
      return false;
    }

    char functionDigit = mti.charAt(2);

    return switch (functionDigit) {
      case '0', '2', '4' -> false; // 0=Req, 2=Advice, 4=Notif
      case '1', '3', '5' -> true; // 1=ReqRes, 3=AdvRes, 5=NotifRes
      default -> false;
    };
  }

  public static Map<String, String> unpackTLV(String raw, int tagLength, int lengthSize) {
    return AdditionalData.parse(raw);
  }

  public static String packTLV(Map<String, String> tlv, int tagLength, int lengthSize) {
    return AdditionalData.pack(tlv);
  }

  public static String getField(IsoMessage msg, int field) {
    return Optional.ofNullable(msg)
        .map(m -> m.getField(field))
        .map(IsoValue::toString)
        .orElse(null);
  }

  public static String getCorrelationId(IsoMessage request) {
    return IsoFields.of(request).correlationId();
  }

  public static boolean hasProductIndicator(IsoMessage isoMessage) {
    return IsoFields.of(isoMessage).hasProductIndicator();
  }

  public static String createSelector(IsoMessage isoMessage) {
    return IsoFields.of(isoMessage).selector();
  }

  public static Map<String, String> selectorData(String de48) {
    return AdditionalData.tagsOrEmpty(de48);
  }

  public static String createSelector(String mti, String processingCode, Map<String, String> tlv) {
    return IsoSelector.of(mti, processingCode, AdditionalData.pack(tlv));
  }

  public static String substring(String str, int start) {
    return substring(str, start, str.length());
  }

  public static String substring(String str, int start, int end) {
    if (str == null || str.isBlank() || start >= end) return str;

    if (end > 0) {
      return str.substring(start, end);
    }

    return str.substring(start);
  }

  /**
   * DE38 is exactly six characters: a shorter code is padded with zeros on the left, a longer one
   * keeps its last six, and a blank one becomes all zeros. No approval code leaves DE38 untouched.
   */
  public static void setApprovalCode(IsoMessage isoMessage, String approvalCode) {
    Optional.ofNullable(approvalCode).ifPresent(code -> {
      if (code.isBlank()) {
        log.warn(AppLogMessage.message("#IsoField - blank approval code, DE38 filled with zeros for RRN {}",
            getField(isoMessage, 37)));
      }
      String de38 = StringUtils.right(
          StringUtils.leftPad(StringUtils.defaultIfBlank(code, ""), APPROVAL_CODE_LENGTH, '0'),
          APPROVAL_CODE_LENGTH);
      isoMessage.setField(38, IsoType.ALPHA.value(de38, APPROVAL_CODE_LENGTH));
    });
  }

  public static String getIsoFeature(IsoMessage isoMessage) {
    return IsoFields.of(isoMessage).isoFeature();
  }
}
