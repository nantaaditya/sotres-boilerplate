package com.nantaaditya.sotres.model.dto;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@DisplayName("RequestContext")
class RequestContextTest {

  @Test
  @DisplayName("getInvoice: null invoiceNo returns null")
  void getInvoice_nullInvoiceNo_returnsNull() {
    RequestContext context = RequestContext.builder().invoiceNo(null).build();

    assertThat(context.getInvoice()).isNull();
  }

  @Test
  @DisplayName("getInvoice: empty invoiceNo returns null")
  void getInvoice_emptyInvoiceNo_returnsNull() {
    RequestContext context = RequestContext.builder().invoiceNo("").build();

    assertThat(context.getInvoice()).isNull();
  }

  @Test
  @DisplayName("getInvoice: non-empty invoiceNo splits into invoiceNo/originalInvoiceNo")
  void getInvoice_nonEmptyInvoiceNo_splitsIntoInvoiceFields() {
    RequestContext context = RequestContext.builder().invoiceNo("1234567890ABCDEFGHIJ").build();

    RequestContext.Invoice invoice = context.getInvoice();

    assertThat(invoice).isNotNull();
    assertThat(invoice.invoiceNo()).isEqualTo("1234567890");
    assertThat(invoice.originalInvoiceNo()).isEqualTo("ABCDEFGHIJ");
  }

  @ParameterizedTest(name = "DE123={0}")
  @CsvSource(nullValues = "-", value = {
      "ABC,             ABC,        -",
      "1234567890,      1234567890, -",
      "1234567890A,     1234567890, A",
      "1234567890ABCDE, 1234567890, ABCDE"
  })
  @DisplayName("getInvoice: a short invoiceNo fills what it has and leaves the rest empty")
  void getInvoice_shortInvoiceNo_splitsWhatThereIs(String invoiceNo, String first, String original) {
    RequestContext context = RequestContext.builder().invoiceNo(invoiceNo).build();

    assertThat(context.getInvoice()).isEqualTo(new RequestContext.Invoice(first, original));
  }

  @Test
  @DisplayName("getInvoice: a blank invoiceNo is split like any other value")
  void getInvoice_blankInvoiceNo_isSplit() {
    RequestContext shortBlank = RequestContext.builder().invoiceNo(" ".repeat(5)).build();
    RequestContext longBlank = RequestContext.builder().invoiceNo(" ".repeat(12)).build();

    assertThat(shortBlank.getInvoice()).isEqualTo(new RequestContext.Invoice(" ".repeat(5), null));
    assertThat(longBlank.getInvoice()).isEqualTo(new RequestContext.Invoice(" ".repeat(10), "  "));
  }
}
