package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.IsoFeatureConstant;
import com.nantaaditya.sotres.model.dto.AdditionalData;
import com.nantaaditya.sotres.model.dto.IsoSelector;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoValue;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;

/**
 * A read view of one ISO8583 message: which data element holds what, and what a missing or
 * unreadable one means. It keeps no copy of the fields, so it always reflects the message.
 * A data element that is absent reads as {@code null}.
 */
@Log4j2
public final class IsoFields {

  // credit or debit indicator followed by the fee in minor units
  private static final Pattern TRANSACTION_FEE = Pattern.compile("[CD]\\d{8}");
  private static final char CREDIT = 'C';

  private final IsoMessage message;

  private IsoFields(IsoMessage message) {
    this.message = message;
  }

  public static IsoFields of(IsoMessage message) {
    return new IsoFields(message);
  }

  public String mti() {
    return IsoFieldHelper.getMTI(message.getType());
  }

  public String cardNo() {
    return read(2);
  }

  public String processingCode() {
    return read(3);
  }

  public String amount() {
    return read(4);
  }

  public String transmissionDateTime() {
    return read(7);
  }

  public String stan() {
    return read(11);
  }

  public String localTransactionTime() {
    return read(12);
  }

  public String localTransactionDate() {
    return read(13);
  }

  public String expirationDate() {
    return read(14);
  }

  public String settlementDate() {
    return read(15);
  }

  public String captureDate() {
    return read(17);
  }

  public String merchantCategoryCode() {
    return read(18);
  }

  public String posEntryMode() {
    return read(22);
  }

  public String transactionFee() {
    return read(28);
  }

  public String acquiringInstitutionId() {
    return read(32);
  }

  public String forwardingInstitutionId() {
    return read(33);
  }

  public String rrn() {
    return read(37);
  }

  public String approvalCode() {
    return read(38);
  }

  public String responseCode() {
    return read(39);
  }

  public String cardAcceptorTerminalId() {
    return read(41);
  }

  public String cardAcceptorId() {
    return read(42);
  }

  public String cardAcceptorNameLocation() {
    return read(43);
  }

  public String additionalData() {
    return read(48);
  }

  public String currencyCode() {
    return read(49);
  }

  public String networkManagementCode() {
    return read(70);
  }

  public String originalDataElement() {
    return read(90);
  }

  public boolean hasOriginalDataElement() {
    return message.hasField(90);
  }

  public String issuerId() {
    return read(100);
  }

  public String accountIdentification() {
    return read(102);
  }

  public String invoiceNo() {
    return read(123);
  }

  public String selector() {
    return IsoSelector.of(mti(), processingCode(), additionalData());
  }

  public String isoFeature() {
    return IsoFeatureConstant.getBySelector(selector());
  }

  /** Every transaction carries a product indicator in DE48; network messages do not. */
  public boolean hasProductIndicator() {
    return StringUtils.isNotBlank(AdditionalData.productIndicator(additionalData(), null));
  }

  /**
   * The key a reply shares with its request: {@code PI.DE3[0..2]|STAN-RRN-DE7}.
   *
   * @return {@code null} when the message has no DE48
   */
  public String correlationId() {
    String additionalData = additionalData();
    if (additionalData == null) {
      log.error(AppLogMessage.message("#CorrelationId is null").additionalData(message));
      return null;
    }

    String transactionType = Optional.ofNullable(processingCode())
        .map(code -> IsoFieldHelper.substring(code, 0, 2))
        .orElse("NA");

    return AdditionalData.productIndicator(additionalData, "NA") + "." + transactionType
        + "|" + stan() + "-" + rrn() + "-" + transmissionDateTime();
  }

  public boolean hasNumericAmount() {
    return StringUtils.isNumeric(amount());
  }

  /**
   * DE4 in minor units. Requests without a numeric DE4 are refused at intake; in a reply, anything
   * but digits counts as zero.
   */
  public BigDecimal amountInMinorUnits() {
    if (hasNumericAmount()) {
      return new BigDecimal(amount());
    }
    log.error(AppLogMessage.message("#IsoField - failed to parse {}", amount()));
    return BigDecimal.ZERO;
  }

  /** DE28 is optional; when present it is {@code C} or {@code D} followed by eight digits. */
  public boolean hasReadableFee() {
    String fee = transactionFee();
    return fee == null || TRANSACTION_FEE.matcher(fee).matches();
  }

  /**
   * DE28 in minor units, positive for a credit and negative for a debit. Zero when it is absent or
   * unreadable: requests with an unreadable one are refused at intake, a reply goes on without it.
   */
  public BigDecimal signedFeeInMinorUnits() {
    if (!hasReadableFee()) {
      log.warn(AppLogMessage.message("#IsoField - DE28 is not C or D followed by 8 digits, no fee applied for RRN {}",
          rrn()));
      return BigDecimal.ZERO;
    }
    String fee = transactionFee();
    if (fee == null) {
      return BigDecimal.ZERO;
    }
    BigDecimal value = new BigDecimal(fee.substring(1));
    return fee.charAt(0) == CREDIT ? value : value.negate();
  }

  private String read(int dataElement) {
    return Optional.ofNullable(message)
        .map(m -> m.getField(dataElement))
        .map(IsoValue::toString)
        .orElse(null);
  }
}
