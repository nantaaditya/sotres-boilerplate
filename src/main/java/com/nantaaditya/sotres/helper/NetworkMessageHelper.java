package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import java.time.ZonedDateTime;

/**
 * Builds the 0800 network management requests.
 */
public final class NetworkMessageHelper {

  // DE48 sent with a sign on
  private static final String SIGN_ON_NETWORK_DATA = "6011000112N003602";

  private NetworkMessageHelper() {
  }

  public static IsoMessage create(MessageFactoryHelper messageFactoryHelper, NetworkInformationCode nic) {
    IsoMessage isoMessage = messageFactoryHelper.getDefaultMessageFactory().newMessage(0x800);

    isoMessage.setValue(7, DateTimeHelper.getDateInFormat(
            ZonedDateTime.now(DateTimeHelper.GMT_ZONE), DateTimeHelper.TRANSMISSION_DATE_TIME_FORMAT),
        IsoType.NUMERIC, 10);
    isoMessage.setValue(11, StringHelper.generateNumeric(6), IsoType.NUMERIC, 6);

    if (NetworkInformationCode.LOGON.equals(nic)) {
      isoMessage.setValue(48, SIGN_ON_NETWORK_DATA, IsoType.LLLVAR, 20);
    } else if (NetworkInformationCode.CUTOVER.equals(nic)) {
      isoMessage.setValue(15, DateTimeHelper.getDateInFormat(ZonedDateTime.now(), "MMdd"),
          IsoType.NUMERIC, 4);
    }

    isoMessage.setValue(70, nic.getCode(), IsoType.NUMERIC, 3);

    return isoMessage;
  }
}
