package com.nantaaditya.sotres.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.kpavlov.jreactive8583.iso.MessageFactory;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.constant.ManagerConstant;
import com.nantaaditya.sotres.model.constant.PackagerConstant;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.RequestContext.Transaction;
import com.nantaaditya.sotres.properties.CacheProperties;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.nantaaditya.sotres.properties.embedded.ParticipantPoolConfiguration;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Freezes what the application derives from a message as it arrives on the wire: amounts, selector,
 * correlation id and additional data. It describes current behaviour, including the odd parts, and
 * is meant to stay unchanged while the field reading code is restructured.
 */
@DisplayName("ISO field characterization")
class IsoFieldCharacterizationTest {

  private static final String TRANSMISSION = "1205103045";

  private final MessageFactory<IsoMessage> factory =
      new MessageFactoryHelper(PackagerConstant.DEFAULT).createMessageFactory(PackagerConstant.DEFAULT);
  private final SystemPropertiesService systemProperties = mock(SystemPropertiesService.class);

  @BeforeEach
  void setUp() {
    lenient().when(systemProperties.getProperty(
            ConfigGroup.CURRENCY_FRACTIONS, ConfigGroup.CURRENCY_FRACTIONS.getPropertyId()))
        .thenReturn("360:2,392:0,414:3");
  }

  /** A transaction with the fields routing and correlation read, adjusted, packed and parsed again. */
  private IsoMessage received(int type, Consumer<IsoMessage> adjust) {
    IsoMessage message = factory.newMessage(type);
    message.setValue(3, "970000", IsoType.NUMERIC, 6);
    message.setValue(7, TRANSMISSION, IsoType.NUMERIC, 10);
    message.setValue(11, "100001", IsoType.NUMERIC, 6);
    message.setValue(37, "RRN000000001", IsoType.ALPHA, 12);
    message.setValue(48, "PI04E001", IsoType.LLLVAR, 999);
    adjust.accept(message);
    try {
      return factory.parseMessage(message.writeData(), 0);
    } catch (Exception e) {
      throw new IllegalStateException("test message does not survive the wire", e);
    }
  }

  private RequestContext contextOf(IsoMessage message) {
    return RequestContextHelper.create(message, systemProperties, IsoCategory.EXTERNAL_REQUEST);
  }

  private static Consumer<IsoMessage> amounts(String de4, String de28, String de49) {
    return message -> {
      if (de4 != null) {
        message.setValue(4, de4, IsoType.NUMERIC, 12);
      }
      if (de28 != null) {
        message.setValue(28, de28, IsoType.LLVAR, 9);
      }
      message.setValue(49, de49, IsoType.ALPHA, 3);
    };
  }

  private static Consumer<IsoMessage> additionalData(String de48) {
    return message -> message.setValue(48, de48, IsoType.LLLVAR, 999);
  }

  private static Consumer<IsoMessage> without(int... fields) {
    return message -> message.removeFields(fields);
  }

  @Nested
  @DisplayName("amounts")
  class Amounts {

    @ParameterizedTest(name = "DE4={0} DE28={1} DE49={2}")
    @CsvSource(nullValues = "-", value = {
        "000000150000, C00000250, 360, 1500.00,       2.50,      1502.50",
        "000000150000, D00000250, 360, 1500.00,       2.50,      1497.50",
        "000000150000, -,         360, 1500.00,       0.00,      1500.00",
        "000000000100, D00000250, 360, 1.00,          2.50,      -1.50",
        "000000000250, D00000250, 360, 2.50,          2.50,      0.00",
        "000000000000, C00000000, 360, 0.00,          0.00,      0.00",
        "999999999999, C99999999, 360, 9999999999.99, 999999.99, 10000999999.98",
        "000000001235, C00000005, 414, 1.235,         0.005,     1.240",
        "000000150000, C00000250, 392, 150000,        250,       150250",
        "000000150000, C00000250, 999, 1500.00,       2.50,      1502.50"
    })
    @DisplayName("carry as many decimals as the currency is configured with")
    void amounts_areScaledByCurrency(String de4, String de28, String currency,
        String original, String fee, String total) {
      Transaction transaction = contextOf(received(0x200, amounts(de4, de28, currency))).getTransaction();

      assertThat(transaction.getOriginalAmount()).isEqualTo(new BigDecimal(original));
      assertThat(transaction.getTransactionFeeAmount()).isEqualTo(new BigDecimal(fee));
      assertThat(transaction.getTransactionAmount()).isEqualTo(new BigDecimal(total));
      assertThat(transaction.getOriginalCurrencyCode()).isEqualTo(currency);
    }

    @Test
    @DisplayName("are left empty on a reply without DE4")
    void replyWithoutAmount_hasNoAmounts() {
      Transaction transaction = contextOf(received(0x210, amounts(null, "C00000250", "360"))).getTransaction();

      assertThat(transaction.getOriginalAmount()).isNull();
      assertThat(transaction.getTransactionFeeAmount()).isNull();
      assertThat(transaction.getTransactionAmount()).isNull();
      assertThat(transaction.getOriginalCurrencyCode()).isEqualTo("360");
    }

    @Test
    @DisplayName("are zero on a reply whose DE4 holds letters")
    void replyWithLettersInAmount_hasZeroAmounts() {
      Transaction transaction = contextOf(received(0x210, amounts("ABCDEFGHIJKL", null, "360"))).getTransaction();

      assertThat(transaction.getOriginalAmount()).isEqualTo(new BigDecimal("0.00"));
      assertThat(transaction.getTransactionFeeAmount()).isEqualTo(new BigDecimal("0.00"));
      assertThat(transaction.getTransactionAmount()).isEqualTo(new BigDecimal("0.00"));
    }

    @Test
    @DisplayName("carry no fee on a reply whose DE28 is unreadable")
    void replyWithUnreadableFee_carriesNoFee() {
      Transaction transaction =
          contextOf(received(0x210, amounts("000000150000", "X00000250", "360"))).getTransaction();

      assertThat(transaction.getTransactionFeeAmount()).isEqualTo(new BigDecimal("0.00"));
      assertThat(transaction.getTransactionAmount()).isEqualTo(new BigDecimal("1500.00"));
    }
  }

  @Nested
  @DisplayName("selector")
  class Selector {

    @ParameterizedTest(name = "DE48={0}")
    @CsvSource({
        "PI04E001,     20.97-E001",
        "AB01XPI02QR,  20.97-QR",
        "PI02AAPI02BB, 20.97-BB",
        "AB02XY,       20.97-NA",
        "PI02QRzz,     20.97-NA",
        "PI09QR,       20.97-NA",
        "not-tlv,      20.97-NA"
    })
    @DisplayName("takes the product indicator only from a DE48 that is TLV as a whole")
    void selector_followsAdditionalData(String de48, String selector) {
      assertThat(contextOf(received(0x200, additionalData(de48))).getSelector()).isEqualTo(selector);
    }

    @ParameterizedTest(name = "type={0}")
    @CsvSource({"256, 10.97-E001", "528, 21.97-E001", "1056, 42.97-E001"})
    @DisplayName("starts with the class and function digits of the MTI")
    void selector_followsMessageType(int type, String selector) {
      assertThat(contextOf(received(type, message -> { })).getSelector()).isEqualTo(selector);
    }

    @Test
    @DisplayName("uses NA for a missing DE3 and a missing DE48")
    void selector_withoutFields_usesPlaceholders() {
      assertThat(contextOf(received(0x200, without(3))).getSelector()).isEqualTo("20.NA-E001");
      assertThat(contextOf(received(0x200, without(48))).getSelector()).isEqualTo("20.97-NA");
    }

    @Test
    @DisplayName("follows a processing code or additional data changed afterwards")
    void selector_followsLaterChanges() {
      RequestContext context = contextOf(received(0x200, message -> { }));
      assertThat(context.getSelector()).isEqualTo("20.97-E001");

      context.setProcessingCode("310000");
      context.packAdditionalData(Map.of("PI", "ZZ"));

      assertThat(context.getSelector()).isEqualTo("20.31-ZZ");
    }
  }

  @Nested
  @DisplayName("correlation id")
  class CorrelationId {

    private CorrelationRegistry registry;

    @BeforeEach
    void setUpRegistry() {
      ParticipantConfigurationProperties pools = mock(ParticipantConfigurationProperties.class);
      when(pools.getPool(ManagerConstant.TRANSACTION)).thenReturn(new ParticipantPoolConfiguration(5000, 5000));
      registry = new CorrelationRegistry(pools, new SimpleMeterRegistry(),
          new CaffeineCacheHelper(mock(CacheProperties.class)));
    }

    private void assertCorrelates(IsoMessage reply, String expected) {
      registry.register(expected);

      assertThat(registry.complete(reply)).isEqualTo(IsoCategory.SUCCESS);
    }

    @Test
    @DisplayName("is built from product indicator, processing code, STAN, RRN and transmission time")
    void correlationId_ofReply() {
      assertCorrelates(received(0x210, message -> { }), "E001.97|100001-RRN000000001-" + TRANSMISSION);
    }

    @Test
    @DisplayName("uses NA for a missing DE3")
    void correlationId_withoutProcessingCode() {
      assertCorrelates(received(0x210, without(3)), "E001.NA|100001-RRN000000001-" + TRANSMISSION);
    }

    @Test
    @DisplayName("uses NA for a DE48 that is not TLV")
    void correlationId_withUnreadableAdditionalData() {
      assertCorrelates(received(0x210, additionalData("not-tlv")), "NA.97|100001-RRN000000001-" + TRANSMISSION);
    }

    @Test
    @DisplayName("spells out null for a missing STAN or RRN")
    void correlationId_withoutStanAndRrn() {
      assertCorrelates(received(0x210, without(11, 37)), "E001.97|null-null-" + TRANSMISSION);
    }

    @Test
    @DisplayName("does not exist without DE48, so the reply is an orphan")
    void correlationId_withoutAdditionalData() {
      registry.register("NA.97|100001-RRN000000001-" + TRANSMISSION);

      assertThat(registry.complete(received(0x210, without(48)))).isEqualTo(IsoCategory.ORPHAN);
    }
  }

  @Nested
  @DisplayName("additional data")
  class AdditionalData {

    @Test
    @DisplayName("lists every tag in wire order")
    void additionalDataMap_keepsOrder() {
      RequestContext context = contextOf(received(0x200, additionalData("PI04E001AB03XYZ")));

      assertThat(context.getAdditionalDataMap()).containsExactly(entry("PI", "E001"), entry("AB", "XYZ"));
    }

    @Test
    @DisplayName("throws when DE48 is not TLV")
    void additionalDataMap_notTlv_throws() {
      RequestContext notANumber = contextOf(received(0x200, additionalData("not-tlv")));
      RequestContext tooShort = contextOf(received(0x200, additionalData("PI09QR")));

      assertThatThrownBy(notANumber::getAdditionalDataMap).isInstanceOf(NumberFormatException.class);
      assertThatThrownBy(tooShort::getAdditionalDataMap).isInstanceOf(StringIndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("is empty and writable when DE48 is absent")
    void additionalDataMap_absent_isWritable() {
      RequestContext context = contextOf(received(0x200, without(48)));
      Map<String, String> data = context.getAdditionalDataMap();
      assertThat(data).isEmpty();

      data.put("PI", "QR");
      context.packAdditionalData(data);

      assertThat(context.getAdditionalData()).isEqualTo("PI02QR");
    }

    @Test
    @DisplayName("is packed with a two digit length per tag")
    void packAdditionalData_writesTlv() {
      RequestContext context = contextOf(received(0x200, message -> { }));
      Map<String, String> data = new LinkedHashMap<>(context.getAdditionalDataMap());
      data.put("AB", "XYZ");

      context.packAdditionalData(data);

      assertThat(context.getAdditionalData()).isEqualTo("PI04E001AB03XYZ");
    }
  }

  @Nested
  @DisplayName("composite fields")
  class CompositeFields {

    @Test
    @DisplayName("DE90 is split into the original transaction of a reversal")
    void originalDataElement_isSplit() {
      RequestContext context = contextOf(received(0x420, message -> message.setValue(90,
          "020012345612051030450000000999900000008888", IsoType.ALPHA, 42)));

      assertThat(context.getReversal()).isEqualTo(RequestContext.Reversal.builder()
          .originalMti("0200")
          .originalStan("123456")
          .originalTransmissionDateTime("1205103045")
          .originalAcquiringInstitutionId("00000009999")
          .originalForwardingInstitutionId("00000008888")
          .build());
    }

    @Test
    @DisplayName("a twenty character DE123 is split into two invoice numbers")
    void invoiceNumber_isSplit() {
      RequestContext context = contextOf(received(0x200,
          message -> message.setValue(123, "INV0000001ORG0000001", IsoType.LLLVAR, 20)));

      assertThat(context.getInvoice()).isEqualTo(new RequestContext.Invoice("INV0000001", "ORG0000001"));
    }

    @Test
    @DisplayName("absent DE43, DE90 and DE123 leave their parts empty")
    void absentCompositeFields() {
      RequestContext context = contextOf(received(0x200, message -> { }));

      assertThat(context.getMerchant().getMerchantName()).isNull();
      assertThat(context.getReversal()).isNull();
      assertThat(context.getInvoice()).isNull();
    }
  }
}
