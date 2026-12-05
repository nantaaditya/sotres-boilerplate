package com.nantaaditya.sotres.model.dto;

import org.apache.commons.lang3.StringUtils;

/**
 * The routing key of a transaction: the class and function digits of the MTI, the first two digits
 * of the processing code and the product indicator, as in {@code 20.97-E001}. A part that is
 * missing reads {@code NA}.
 */
public final class IsoSelector {

  static final String MISSING = "NA";

  private IsoSelector() { }

  public static String of(String mti, String processingCode, String additionalData) {
    String messageClass = StringUtils.isBlank(mti) ? mti : mti.substring(1, 3);
    String transactionType = StringUtils.isBlank(processingCode) ? MISSING : processingCode.substring(0, 2);
    return messageClass + "." + transactionType + "-" + AdditionalData.productIndicator(additionalData, MISSING);
  }
}
