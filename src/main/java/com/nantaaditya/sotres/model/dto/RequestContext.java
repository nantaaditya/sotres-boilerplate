package com.nantaaditya.sotres.model.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.nantaaditya.sotres.helper.DateTimeHelper;
import java.beans.Transient;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;

/**
 * Internal view of an ISO8583 request. Plain fields are DE2 cardNo, DE3 processingCode, DE7
 * transmissionDateTime, DE11 stan, DE12/13 local time/date, DE14 expirationDate, DE15 settlementDate,
 * DE17 captureDate, DE22 posEntryMode, DE32/33 acquiring/forwarding institution, DE37 rrn, DE41/42
 * card acceptor terminal/id, DE48 additionalData, DE90 originalDataElement, DE100 issuerId, DE102
 * accountIdentification, DE123 invoiceNo. Grouped: transaction (DE4, DE28, DE49), merchant (DE18,
 * DE43), reversal (DE90), invoice (DE123).
 */
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@SuppressWarnings("squid:S1068")
public class RequestContext {

  private static final int INVOICE_PART_LENGTH = 10;

  private String mti;
  private String cardNo;
  private String processingCode;
  private String transmissionDateTime;
  private String stan;
  private String localTransactionTime;
  private String localTransactionDate;
  private String expirationDate;
  private String settlementDate;
  private String captureDate;
  private String posEntryMode;
  private String acquiringInstitutionId;
  private String forwardingInstitutionId;
  private String rrn;
  private String cardAcceptorTerminalId;
  private String cardAcceptorId;
  private String additionalData;
  private String originalDataElement;
  private String issuerId;
  private String accountIdentification;
  private String invoiceNo;
  private boolean lateResponse;
  private boolean orphanResponse;
  private boolean externalRequest;
  // reply to our own callback-mode request; no ISO reply is ever written for it
  private boolean callbackResponse;

  private Transaction transaction;
  private Merchant merchant;
  private Reversal reversal;
  @JsonIgnore
  private String isoFeatureConstant;

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Transaction {
    private BigDecimal originalAmount;
    private String originalCurrencyCode;
    private BigDecimal transactionFeeAmount;
    private BigDecimal transactionAmount;
  }

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Merchant {
    private String merchantCategoryCode;
    private String merchantName;
    private String merchantCity;
    private String merchantCountryCode;
  }

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Reversal {
    private String originalMti;
    private String originalStan;
    private String originalTransmissionDateTime;
    private String originalAcquiringInstitutionId;
    private String originalForwardingInstitutionId;
  }

  /**
   * @param invoiceNo
   *  - for payment credit / debit => invoice no from acquirer
   *  - for refund => invoice no of payment credit / debit
   * @param originalInvoiceNo
   *  - for payment credit / debit => invoice no
   *  - for refund => last 10 digit of payment credit / debit RRN
   */
  public record Invoice (
      String invoiceNo,
      String originalInvoiceNo
  ){ };

  @Transient
  public ZonedDateTime convertTransmissionDateTime() {
    return DateTimeHelper.convertTransmissionDateTime(transmissionDateTime);
  }

  @Transient
  public LocalDate convertLocalTransactionDate() {
    return DateTimeHelper.convertLocalTransactionDate(localTransactionDate);
  }

  @Transient
  public LocalTime convertLocalTransactionTime() {
    return DateTimeHelper.convertLocalTransactionTime(localTransactionTime);
  }

  @Transient
  public LocalDate convertSettlementDate() {
    return DateTimeHelper.convertLocalTransactionDate(settlementDate);
  }

  @Transient
  public LocalDate convertCaptureDate() {
    return DateTimeHelper.convertLocalTransactionDate(captureDate);
  }

  @Transient
  public LocalDate convertExpiryDate() {
    return DateTimeHelper.convertExpiryDate(expirationDate);
  }

  @Transient
  public Map<String, String> getAdditionalDataMap() {
    return AdditionalData.parse(additionalData);
  }

  @Transient
  public void packAdditionalData(Map<String, String> additionalData) {
    this.additionalData = AdditionalData.pack(additionalData);
  }

  @Transient
  public Invoice getInvoice() {
    if (invoiceNo == null || invoiceNo.isEmpty()) return null;

    // DE123 is variable length: what lies beyond its end is absent
    return new Invoice(
        StringUtils.left(invoiceNo, INVOICE_PART_LENGTH),
        invoiceNo.length() > INVOICE_PART_LENGTH
            ? StringUtils.substring(invoiceNo, INVOICE_PART_LENGTH, 2 * INVOICE_PART_LENGTH)
            : null
    );
  }

  @Transient
  public String getSelector() {
    return IsoSelector.of(mti, processingCode, additionalData);
  }
}
