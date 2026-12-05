package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.IsoFeatureConstant;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import com.solab.iso8583.IsoValue;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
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
    Map<String, String> tlv = new LinkedHashMap<>();
    if (raw == null) {
      return tlv;
    }
    int i = 0;
    while (i < raw.length()) {
      String tag = raw.substring(i, i + tagLength);
      i += tagLength;
      int valueLength = Integer.parseInt(raw.substring(i, i + lengthSize));
      i += lengthSize;
      String value = raw.substring(i, i + valueLength);
      i += valueLength;

      tlv.put(tag, value);
    }
    return tlv;
  }

  public static String packTLV(Map<String, String> tlv, int tagLength, int lengthSize) {
    StringBuilder sb = new StringBuilder();
    for (Entry<String, String> entry : tlv.entrySet()) {
      sb.append(entry.getKey());
      sb.append(StringHelper.prepend(String.valueOf(entry.getValue().length()), '0', lengthSize));
      sb.append(entry.getValue());
    }
    return sb.toString();
  }

  public static String getField(IsoMessage msg, int field) {
    return Optional.ofNullable(msg)
        .map(m -> m.getField(field))
        .map(IsoValue::toString)
        .orElse(null);
  }

  public static String getCorrelationId(IsoMessage request) {
    String de48 = getField(request,48);
    if (de48 == null) {
      log.error(AppLogMessage.message("#CorrelationId is null").additionalData(request));
      return null;
    }

    String productIndicator = selectorData(de48)
        .getOrDefault("PI", "NA"); // product indicator
    String processingCode = Optional.ofNullable(getField(request, 3)) // processing code
        .map(result -> substring(result, 0, 2))
        .orElseGet(() -> "NA");

    return new StringBuilder()
        .append(productIndicator)
        .append(".")
        .append(processingCode)
        .append("|")
        .append(getField(request, 11)) // STAN
        .append("-")
        .append(getField(request, 37)) // RRN
        .append("-")
        .append(getField(request, 7)) // Date
        .toString();
  }

  /** Every transaction carries a product indicator in DE48; network messages do not. */
  public static boolean hasProductIndicator(IsoMessage isoMessage) {
    String de48 = getField(isoMessage, 48);
    return de48 != null && StringUtils.isNotBlank(selectorData(de48).get("PI"));
  }

  public static String createSelector(IsoMessage isoMessage) {
    return createSelector(
        getMTI(isoMessage.getType()),
        getField(isoMessage, 3),
        selectorData(getField(isoMessage, 48))
    );
  }

  /**
   * DE48 as far as routing needs it. It is optional, and network messages carry data there that is
   * not TLV, so an unreadable value means "no product indicator" and must not drop the message.
   */
  public static Map<String, String> selectorData(String de48) {
    try {
      return unpackTLV(de48, 2, 2);
    } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
      log.debug(AppLogMessage.message("#Selector - DE48 is not TLV, ignored").error(e));
      return Map.of();
    }
  }

  public static String createSelector(String mti, String processingCode, Map<String, String> tlv) {
    StringBuilder sb = new StringBuilder();
    // mti
    sb.append(substring(mti, 1, 3));
    sb.append(".");

    // processing code
    if (StringUtils.isNotBlank(processingCode)) {
      sb.append(substring(processingCode, 0, 2));
    } else {
      sb.append("NA");
    }

    // product indicator
    sb.append("-");
    sb.append(tlv.getOrDefault("PI", "NA"));
    return sb.toString();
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

  public static double parse(String str) {
    try {
      return Double.parseDouble(str);
    } catch (NumberFormatException e) {
      log.error(AppLogMessage.message("#IsoField - failed to parse {}", str).error(e));
      return Double.MIN_VALUE;
    }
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
    String selector = createSelector(isoMessage);
    return IsoFeatureConstant.getBySelector(selector);
  }
}
