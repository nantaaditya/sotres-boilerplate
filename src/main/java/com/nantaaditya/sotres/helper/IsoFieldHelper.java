package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import java.util.Optional;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;

@Log4j2
public class IsoFieldHelper {

  private static final int APPROVAL_CODE_LENGTH = 6;

  public static final int NETWORK_REQUEST_MTI = 0x800;
  public static final int NETWORK_RESPONSE_MTI = 0x810;

  private IsoFieldHelper() { }

  public static boolean isNetworkMTI(int type) {
    return type == NETWORK_REQUEST_MTI || type == NETWORK_RESPONSE_MTI;
  }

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
            IsoFields.of(isoMessage).rrn()));
      }
      String de38 = StringUtils.right(
          StringUtils.leftPad(StringUtils.defaultIfBlank(code, ""), APPROVAL_CODE_LENGTH, '0'),
          APPROVAL_CODE_LENGTH);
      isoMessage.setField(38, IsoType.ALPHA.value(de38, APPROVAL_CODE_LENGTH));
    });
  }
}
