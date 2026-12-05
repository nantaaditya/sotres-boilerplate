package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.RequestContext.Merchant;
import com.nantaaditya.sotres.model.dto.RequestContext.Reversal;
import com.nantaaditya.sotres.model.dto.RequestContext.Transaction;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Map.Entry;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;

/** Builds the {@link RequestContext} sent downstream from the fields of a message. */
public class RequestContextHelper {

  private static final int DEFAULT_FRACTION_DIGIT = 2;

  private RequestContextHelper() { }

  public static RequestContext create(
      IsoMessage isoMessage,
      SystemPropertiesService systemPropertiesService,
      IsoCategory isoCategory) {

    IsoFields fields = IsoFields.of(isoMessage);
    RequestContext context = new RequestContext();
    context.setMti(fields.mti());
    context.setCardNo(fields.cardNo());
    context.setProcessingCode(fields.processingCode());
    context.setTransmissionDateTime(fields.transmissionDateTime());
    context.setStan(fields.stan());
    context.setLocalTransactionTime(fields.localTransactionTime());
    context.setLocalTransactionDate(fields.localTransactionDate());
    context.setExpirationDate(fields.expirationDate());
    context.setSettlementDate(fields.settlementDate());
    context.setCaptureDate(fields.captureDate());
    context.setPosEntryMode(fields.posEntryMode());
    context.setAcquiringInstitutionId(fields.acquiringInstitutionId());
    context.setForwardingInstitutionId(fields.forwardingInstitutionId());
    context.setRrn(fields.rrn());
    context.setCardAcceptorTerminalId(fields.cardAcceptorTerminalId());
    context.setCardAcceptorId(fields.cardAcceptorId());
    context.setAdditionalData(fields.additionalData());
    context.setOriginalDataElement(fields.originalDataElement());
    context.setIssuerId(fields.issuerId());
    context.setAccountIdentification(fields.accountIdentification());
    context.setInvoiceNo(fields.invoiceNo());

    context.setTransaction(createTransaction(fields, systemPropertiesService));
    context.setMerchant(createMerchant(isoMessage));
    context.setReversal(createReversal(isoMessage));
    context.setIsoFeatureConstant(fields.isoFeature());

    if (IsoCategory.LATE_RESPONSE == isoCategory) {
      context.setLateResponse(true);
    }

    if (IsoCategory.ORPHAN == isoCategory) {
      context.setOrphanResponse(true);
    }

    if (IsoCategory.EXTERNAL_REQUEST == isoCategory) {
      context.setExternalRequest(true);
    }

    // any non-null, non-EXTERNAL_REQUEST classification means IsoCallbackResponseHandler already
    // matched this message as a reply to something we sent via EnhancedIsoClient — never a fresh
    // switch-initiated request needing our own ISO reply.
    if (isoCategory != null && isoCategory != IsoCategory.EXTERNAL_REQUEST) {
      context.setCallbackResponse(true);
    }

    return context;
  }

  private static Transaction createTransaction(
      IsoFields fields, SystemPropertiesService systemPropertiesService) {
    Map<String, Integer> currencyFractions = ConfigGroup.getMap(
            systemPropertiesService, ConfigGroup.CURRENCY_FRACTIONS
        )
        .entrySet()
        .stream()
        .collect(Collectors.toMap(Entry::getKey, entry -> Integer.parseInt(entry.getValue())));

    String currencyCode = fields.currencyCode();

    // requests without DE4 are refused at intake; a reply without it carries no amounts
    if (StringUtils.isBlank(fields.amount())) {
      return Transaction.builder().originalCurrencyCode(currencyCode).build();
    }

    int fractionDigit = currencyFractions.getOrDefault(currencyCode, DEFAULT_FRACTION_DIGIT);
    BigDecimal originalAmount = fields.amountInMinorUnits();
    BigDecimal signedFee = fields.signedFeeInMinorUnits();

    return Transaction.builder()
        .originalAmount(convertAmount(originalAmount, fractionDigit))
        .transactionFeeAmount(convertAmount(signedFee.abs(), fractionDigit))
        .transactionAmount(convertAmount(originalAmount.add(signedFee), fractionDigit))
        .originalCurrencyCode(currencyCode)
        .build();
  }

  static Merchant createMerchant(IsoMessage isoMessage) {
    IsoFields fields = IsoFields.of(isoMessage);
    String nameLocation = fields.cardAcceptorNameLocation();

    return Merchant.builder()
        .merchantCategoryCode(fields.merchantCategoryCode())
        .merchantName(IsoFieldHelper.substring(nameLocation, 0, 25))
        .merchantCity(IsoFieldHelper.substring(nameLocation, 25, 38))
        .merchantCountryCode(IsoFieldHelper.substring(nameLocation, 38, 40))
        .build();
  }

  static Reversal createReversal(IsoMessage isoMessage) {
    IsoFields fields = IsoFields.of(isoMessage);
    if (!fields.hasOriginalDataElement()) return null;

    String original = fields.originalDataElement();

    return Reversal.builder()
        .originalMti(IsoFieldHelper.substring(original, 0, 4))
        .originalStan(IsoFieldHelper.substring(original, 4, 10))
        .originalTransmissionDateTime(IsoFieldHelper.substring(original, 10, 20))
        .originalAcquiringInstitutionId(IsoFieldHelper.substring(original, 20, 31))
        .originalForwardingInstitutionId(IsoFieldHelper.substring(original, 31, 42))
        .build();
  }

  /**
   * Places the decimal point where the currency has it, so the result carries exactly
   * {@code fractionDigit} decimals. A negative count is a configuration mistake and gives zero.
   */
  static BigDecimal convertAmount(BigDecimal minorUnits, int fractionDigit) {
    if (fractionDigit < 0) {
      return BigDecimal.ZERO.setScale(DEFAULT_FRACTION_DIGIT);
    }

    return minorUnits.movePointLeft(fractionDigit);
  }
}
