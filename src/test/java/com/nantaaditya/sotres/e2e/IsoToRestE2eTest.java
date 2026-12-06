package com.nantaaditya.sotres.e2e;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.BaseIntegrationTest;
import com.nantaaditya.sotres.e2e.support.FakeIsoHost;
import com.nantaaditya.sotres.e2e.support.IsoMessages;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Phase 0 regression oracle for the reactive -> servlet/blocking refactor.
 *
 * <p>Boots the full application against Testcontainers Postgres + a WireMock
 * downstream, drives real ISO8583 traffic through an embedded upstream host
 * ({@link FakeIsoHost}), and freezes the current end-to-end behaviour of the
 * transaction-forwarding pipeline.
 *
 * <p>Declares its own {@code ISO_HOST}/{@code DOWNSTREAM} rather than reusing
 * {@code SharedInfraE2eTestBase}'s: merging this class into a shared Spring context with other
 * e2e classes (even lightweight ones with no ISO/REST traffic of their own) was found to leave
 * the shared HikariCP connection pool broken by the time this class's tests ran (observed:
 * {@code HikariPool total=0, active=0, idle=0, waiting=0} -- the pool fails to establish any
 * connection at all, not a classic held-too-long leak; leak-detection-threshold never fires),
 * cascading into multi-minute {@code systemPropertiesService.reload()} stalls and downstream
 * calls failing with DE39=96. Root cause not fully isolated -- suspected interaction between
 * {@code @ServiceConnection}'s Postgres binding and 3+ merged Spring contexts sharing one
 * Testcontainers instance. Keeping its own context avoids the problem entirely.
 */
class IsoToRestE2eTest extends BaseIntegrationTest {

  static final FakeIsoHost ISO_HOST = new FakeIsoHost();
  static final WireMockServer DOWNSTREAM = new WireMockServer(0);

  private final AtomicInteger stanSeq = new AtomicInteger(100000);

  @Autowired
  SystemPropertiesService systemPropertiesService;
  @Autowired
  HealthCheckHelper healthCheckHelper;

  @BeforeAll
  static void startInfra() throws InterruptedException {
    DOWNSTREAM.start();
    ISO_HOST.start();
  }

  @AfterAll
  static void stopInfra() {
    ISO_HOST.stop();
    DOWNSTREAM.stop();
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("iso8583.configuration.connection.host", () -> "127.0.0.1");
    registry.add("iso8583.configuration.connection.port", ISO_HOST::getPort);
    registry.add("iso8583.configuration.network.reconnect-interval", () -> 2000);
    registry.add("iso8583.configuration.network.scheduled-echo-enabled", () -> false);

    registry.add("client.configurations.transaction.hostname", DOWNSTREAM::baseUrl);
    registry.add("client.configurations.transaction.client-read-time-out", () -> 1500);
  }

  @BeforeEach
  void ready() {
    await().atMost(Duration.ofSeconds(20)).until(ISO_HOST::isClientConnected);
    await().atMost(Duration.ofSeconds(10)).until(healthCheckHelper::isSignedOn);
    for (ConfigGroup group : ConfigGroup.values()) {
      systemPropertiesService.reload(group);
    }
    await().atMost(Duration.ofSeconds(10))
        .until(() -> !systemPropertiesService.getProperty(ConfigGroup.PATH_MAPPING).isEmpty());
    DOWNSTREAM.resetAll();
    ISO_HOST.drain();
  }

  private String nextStan() {
    return String.valueOf(stanSeq.incrementAndGet());
  }

  @Test
  @DisplayName("0200 approved: JSLT shapes the REST body, 0210 carries DE39=00 and the approval code")
  void approved() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/transaction"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"rc\":\"00\",\"auth\":\"654321\"}")));

    String rrn = "RRN000000001";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "970000", 150000, nextStan(), rrn, "E001"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    assertThat(str(reply, 39)).as("DE39 response code").isEqualTo("00");
    assertThat(str(reply, 38)).as("DE38 approval code").contains("654321");

    DOWNSTREAM.verify(postRequestedFor(urlEqualTo("/api/transaction"))
        .withRequestBody(matchingJsonPath("$.pan", equalTo("4111111111111111")))
        .withRequestBody(matchingJsonPath("$.rrn", equalTo(rrn))));
  }

  @Test
  @DisplayName("0200 declined: downstream rc=05 maps to DE39=05 on the 0210")
  void declined() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/transaction"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"rc\":\"05\"}")));

    String rrn = "RRN000000002";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "970000", 150000, nextStan(), rrn, "E001"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    assertThat(str(reply, 39)).as("DE39 response code").isEqualTo("05");
  }

  @Test
  @DisplayName("0200 downstream timeout: no 0210 is sent — the acquirer/switch drives the reversal")
  void downstreamTimeout() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/transaction"))
        .willReturn(aResponse()
            .withFixedDelay(4000)
            .withHeader("Content-Type", "application/json")
            .withBody("{\"rc\":\"00\"}")));

    String rrn = "RRN000000003";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "970000", 150000, nextStan(), rrn, "E001"));

    // The RestClient read timeout (1500ms client vs 4000ms delay) surfaces as
    // ResourceAccessException -> HttpTimeoutException; RestProtocolStrategy.handleError
    // recognises it as a timeout and stays silent. The downstream may have processed the
    // auth, so the acquirer must reverse rather than the gateway guessing a decline.
    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(4));

    assertThat(reply).as("no 0210 on downstream timeout").isNull();
  }

  @Test
  @DisplayName("0200 with a path mapping but no JSLT template: RequestContext passes through unshaped")
  void passThroughWhenNoTemplate() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/passthrough"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"response\":{\"code\":\"00\"}}")));

    String rrn = "RRN000000006";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "980000", 2500, nextStan(), rrn, "E002"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    // pass-through: RequestContext serialised as-is, so DE37/rrn is present in the body
    DOWNSTREAM.verify(postRequestedFor(urlEqualTo("/api/passthrough"))
        .withRequestBody(matchingJsonPath("$.rrn", equalTo(rrn))));
  }

  @Test
  @DisplayName("0200 with a path mapping but no JSLT template: a non-identity RESPONSE_MAPPING entry"
      + " translates the host's response code onto a different ISO DE39")
  void passThroughWithNonIdentityResponseMapping() throws InterruptedException {
    // e2e/init.sql seeds response.incoming_outgoing_mapping with 59:05 specifically for this case
    // -- 00:00/05:05/51:51 (used by the other scenarios) happen to be identity and would not catch
    // a translation bug in RestProtocolStrategy.mappingResponseCode.
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/passthrough"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"response\":{\"code\":\"59\"}}")));

    String rrn = "RRN000000008";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "980000", 2500, nextStan(), rrn, "E002"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    assertThat(str(reply, 39)).as("DE39 mapped from host code 59 to ISO 05").isEqualTo("05");
  }

  @Test
  @DisplayName("0200 on a handler that returns response fields: the 0210 carries them in the reply")
  void handlerFields_arePartOfTheReply() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/fields"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"response\":{\"code\":\"00\"},\"data\":{\"transaction\":{\"referenceId\":\"REF123456\"}}}")));

    String rrn = "RRN000000091";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "950000", 2500, nextStan(), rrn, "E004"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    assertThat(str(reply, 39)).isEqualTo("00");
    assertThat(str(reply, 102)).isEqualTo("REF123456");
  }

  @Test
  @DisplayName("0200 on a handler whose field cannot be written: the 0210 carries DE39=96 and no field")
  void handlerFieldThatDoesNotFit_isAnswered96() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/fields"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"response\":{\"code\":\"00\"},\"data\":{\"transaction\":{\"referenceId\":\"" + "R".repeat(100) + "\"}}}")));

    String rrn = "RRN000000092";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "950000", 2500, nextStan(), rrn, "E004"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    assertThat(str(reply, 39)).isEqualTo("96");
    assertThat(reply.hasField(102)).isFalse();
  }

  @Test
  @DisplayName("0200 with an unmapped selector (no handler): 0210 carries DE39=92 (unable to route)")
  void unableToRoute() throws InterruptedException {
    // Phase 2C-3 populates the ParticipantContext before the no-handler branch,
    // so createResponse() no longer NPEs and the intended DE39=92 is written back.
    String rrn = "RRN000000007";
    ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "990000", 1000, nextStan(), rrn, "E999"));

    IsoMessage reply = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10));

    assertThat(reply).as("0210 reply").isNotNull();
    assertThat(str(reply, 39)).as("DE39 response code").isEqualTo("92");
  }

  @Test
  @DisplayName("0200 passed through: the downstream body is exactly the RequestContext read from the wire")
  void downstreamBodyCarriesEveryField() throws InterruptedException {
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/passthrough"))
        .willReturn(aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("{\"response\":{\"code\":\"00\"}}")));

    String rrn = "RRN000000009";
    String stan = nextStan();
    IsoMessage request = IsoMessages.authRequest("4111111111111111", "980000", 2500, stan, rrn, "E002");
    request.setValue(7, "1205103045", IsoType.NUMERIC, 10);
    request.setValue(14, "2812", IsoType.NUMERIC, 4);
    request.setValue(15, "0616", IsoType.NUMERIC, 4);
    request.setValue(17, "0617", IsoType.NUMERIC, 4);
    request.setValue(18, "5411", IsoType.NUMERIC, 4);
    request.setValue(22, "051", IsoType.NUMERIC, 3);
    request.setValue(28, "C00000250", IsoType.LLVAR, 9);
    request.setValue(32, "9999", IsoType.LLVAR, 11);
    request.setValue(33, "8888", IsoType.LLVAR, 11);
    request.setValue(43, String.format("%-25s%-13s%s", "TOKO SEJAHTERA", "JAKARTA", "ID"), IsoType.ALPHA, 40);
    request.setValue(48, "PI04E002AB03XYZ", IsoType.LLLVAR, 999);
    request.setValue(100, "7777", IsoType.LLVAR, 11);
    request.setValue(102, "1234567890", IsoType.LLVAR, 28);
    request.setValue(123, "INV0000001ORG0000001", IsoType.LLLVAR, 20);

    ISO_HOST.send(request);

    assertThat(ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(str(m, 37)), Duration.ofSeconds(10))).as("0210 reply").isNotNull();

    String expected = """
        {
          "mti": "0200",
          "cardNo": "4111111111111111",
          "processingCode": "980000",
          "transmissionDateTime": "1205103045",
          "stan": "%s",
          "localTransactionTime": "103045",
          "localTransactionDate": "0615",
          "expirationDate": "2812",
          "settlementDate": "0616",
          "captureDate": "0617",
          "posEntryMode": "051",
          "acquiringInstitutionId": "9999",
          "forwardingInstitutionId": "8888",
          "rrn": "RRN000000009",
          "cardAcceptorTerminalId": "TERM0001        ",
          "cardAcceptorId": "MERCHANT0000001",
          "additionalData": "PI04E002AB03XYZ",
          "issuerId": "7777",
          "accountIdentification": "1234567890",
          "invoiceNo": "INV0000001ORG0000001",
          "lateResponse": false,
          "orphanResponse": false,
          "externalRequest": true,
          "callbackResponse": false,
          "transaction": {
            "originalAmount": 25.00,
            "originalCurrencyCode": "360",
            "transactionFeeAmount": 2.50,
            "transactionAmount": 27.50
          },
          "merchant": {
            "merchantCategoryCode": "5411",
            "merchantName": "TOKO SEJAHTERA           ",
            "merchantCity": "JAKARTA      ",
            "merchantCountryCode": "ID"
          }
        }
        """.formatted(stan);
    DOWNSTREAM.verify(postRequestedFor(urlEqualTo("/api/passthrough"))
        .withRequestBody(equalToJson(expected, false, false)));
    // equalToJson compares numbers by value; the two decimals on the wire are part of the contract
    assertThat(DOWNSTREAM.findAll(postRequestedFor(urlEqualTo("/api/passthrough"))).getFirst().getBodyAsString())
        .contains("\"originalAmount\":25.00", "\"transactionFeeAmount\":2.50", "\"transactionAmount\":27.50");
  }

  private static String str(IsoMessage message, int field) {
    return message.getField(field) == null ? null : message.getField(field).toString();
  }
}
