package com.nantaaditya.sotres.e2e;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.nantaaditya.sotres.BaseIntegrationTest;
import com.nantaaditya.sotres.e2e.support.E2eTestConfig;
import com.nantaaditya.sotres.e2e.support.FakeIsoHost;
import com.nantaaditya.sotres.e2e.support.IsoMessages;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.listener.JsonLogLayout;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * What happens to each kind of inbound message in CALLBACK mode, seen from outside: what the switch
 * gets back, what downstream receives, and what the log lines carry.
 */
class InboundClassificationE2eTest extends BaseIntegrationTest {

  private static final long IN_FLIGHT_MS = 3000;
  private static final String SET_PROPERTY =
      "UPDATE system_properties SET property_value = ? WHERE group_id = ? AND property_id = ?";
  private static final String GET_PROPERTY =
      "SELECT property_value FROM system_properties WHERE group_id = ? AND property_id = ?";

  static final FakeIsoHost ISO_HOST = new FakeIsoHost();
  static final WireMockServer DOWNSTREAM = new WireMockServer(0);

  private final AtomicInteger stanSeq = new AtomicInteger(600000);
  private String seededPaths;
  private String seededCallbackSelectors;
  private LoggerContext loggerContext;
  private Level previousLevel;
  private JsonCapture logs;

  @Autowired
  SystemPropertiesService systemPropertiesService;
  @Autowired
  HealthCheckHelper healthCheckHelper;
  @Autowired
  EnhancedIsoClient enhancedIsoClient;
  @Autowired
  JdbcTemplate jdbcTemplate;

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
    registry.add("participant.configuration.pool.transaction.flight-queue-time-out", () -> IN_FLIGHT_MS);
    registry.add("participant.configuration.pool.transaction.message-queue-time-out", () -> 30000);
    // the burst is about classification, so nothing in it may be shed for lack of capacity
    registry.add("apps.async.configurations.isoTransaction.queue-capacity", () -> 500);
  }

  @BeforeEach
  void ready() {
    await().atMost(Duration.ofSeconds(20)).until(ISO_HOST::isClientConnected);
    await().atMost(Duration.ofSeconds(10)).until(healthCheckHelper::isSignedOn);
    // the database is shared by every e2e class, so both rows are put back afterwards
    seededPaths = jdbcTemplate.queryForObject(GET_PROPERTY, String.class, "endpoint_path", "mapping");
    seededCallbackSelectors =
        jdbcTemplate.queryForObject(GET_PROPERTY, String.class, "registry", "callback_selector");
    jdbcTemplate.update(SET_PROPERTY, seededPaths + "," + E2eTestConfig.SELECTOR_REPLY + ":/api/reply",
        "endpoint_path", "mapping");
    jdbcTemplate.update(SET_PROPERTY, E2eTestConfig.SELECTOR_REPLY, "registry", "callback_selector");
    reloadConfiguration();

    DOWNSTREAM.resetAll();
    DOWNSTREAM.stubFor(post(urlEqualTo("/api/reply")).willReturn(aResponse()
        .withHeader("Content-Type", "application/json").withBody("{}")));
    ISO_HOST.drain();

    loggerContext = (LoggerContext) LogManager.getContext(false);
    previousLevel = loggerContext.getConfiguration().getRootLogger().getLevel();
    logs = new JsonCapture();
    logs.start();
    loggerContext.getConfiguration().getRootLogger().addAppender(logs, null, null);
    loggerContext.getConfiguration().getRootLogger().setLevel(Level.INFO);
    loggerContext.updateLoggers();
  }

  @AfterEach
  void restore() {
    // nothing was captured or changed when ready() failed before reaching that point
    if (logs == null) {
      return;
    }
    loggerContext.getConfiguration().getRootLogger().removeAppender(logs.getName());
    loggerContext.getConfiguration().getRootLogger().setLevel(previousLevel);
    loggerContext.updateLoggers();
    logs.stop();
    jdbcTemplate.update(SET_PROPERTY, seededPaths, "endpoint_path", "mapping");
    jdbcTemplate.update(SET_PROPERTY, seededCallbackSelectors, "registry", "callback_selector");
    reloadConfiguration();
  }

  @Test
  @DisplayName("a request without a handler is answered 92")
  void requestWithoutHandler_isUnroutable() throws InterruptedException {
    String rrn = "RRN000000601";

    ISO_HOST.send(request("990000", rrn, "E999"));

    assertThat(awaitAnswer(rrn).getField(39).toString()).isEqualTo("92");
    assertThat(DOWNSTREAM.getAllServeEvents()).isEmpty();
  }

  @Test
  @DisplayName("a callback reply in time reaches downstream as one, and nothing is written back")
  void callbackReply_inTime() throws InterruptedException {
    String rrn = "RRN000000602";
    IsoMessage sent = sendOut(rrn);

    ISO_HOST.send(IsoMessages.callbackReply(sent, "E777", "00"));

    assertForwardedAs(rrn, false, false);
    assertThat(ISO_HOST.noFrameContaining(rrn, Duration.ofSeconds(2))).isTrue();
  }

  @Test
  @DisplayName("a callback reply after the in-flight window reaches downstream marked late")
  void callbackReply_late() throws InterruptedException {
    String rrn = "RRN000000603";
    IsoMessage sent = sendOut(rrn);
    await().pollDelay(Duration.ofMillis(IN_FLIGHT_MS * 2)).until(() -> true);

    ISO_HOST.send(IsoMessages.callbackReply(sent, "E777", "00"));

    assertForwardedAs(rrn, true, false);
    assertThat(ISO_HOST.noFrameContaining(rrn, Duration.ofSeconds(2))).isTrue();
  }

  @Test
  @DisplayName("a callback reply to nothing we sent reaches downstream marked orphan")
  void callbackReply_orphan() throws InterruptedException {
    String rrn = "RRN000000604";

    ISO_HOST.send(IsoMessages.callbackReply(request("980000", rrn, "E777"), "E777", "00"));

    assertForwardedAs(rrn, false, true);
    assertThat(ISO_HOST.noFrameContaining(rrn, Duration.ofSeconds(2))).isTrue();
  }

  @Test
  @DisplayName("an echo from the switch is answered 00")
  void echoRequest_isAnswered() throws InterruptedException {
    String stan = "600099";

    ISO_HOST.send(IsoMessages.echoRequest(stan));

    IsoMessage answer = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x810 && stan.equals(m.getField(11).toString()), Duration.ofSeconds(10));
    assertThat(answer).isNotNull();
    assertThat(answer.getField(39).toString()).isEqualTo("00");
  }

  @Test
  @DisplayName("completing a correlation and handling the reply share one trace and request id")
  void callbackReply_isOneTrace() throws InterruptedException {
    String rrn = "RRN000000605";
    IsoMessage sent = sendOut(rrn);

    ISO_HOST.send(IsoMessages.callbackReply(sent, "E777", "00"));

    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
      JsonNode completed = logs.line("#ISO - completed correlation key", rrn);
      JsonNode received = logs.line("#Transaction - message with RRN " + rrn);
      assertThat(completed.path("trace_id").asText("")).isNotBlank()
          .isEqualTo(received.path("trace_id").asText(""));
      assertThat(completed.path("request_id").asText("")).isEqualTo(rrn);
      assertThat(received.path("request_id").asText("")).isEqualTo(rrn);
    });
  }

  @Test
  @DisplayName("messages arriving back to back each keep their own classification")
  void backToBackMessages_keepTheirOwnClassification() throws InterruptedException {
    int pairs = 100;
    for (int i = 0; i < pairs; i++) {
      ISO_HOST.send(IsoMessages.callbackReply(
          request("980000", String.format("BSTR%08d", i), "E777"), "E777", "00"));
      ISO_HOST.send(request("990000", String.format("BSTQ%08d", i), "E999"));
    }

    Set<String> answered = new HashSet<>();
    Set<String> codes = new HashSet<>();
    IsoMessage answer;
    while (answered.size() < pairs
        && (answer = ISO_HOST.awaitMessage(m -> m.getType() == 0x210, Duration.ofSeconds(5))) != null) {
      answered.add(answer.getField(37).toString());
      codes.add(answer.getField(39).toString());
    }

    assertThat(answered).as("every request, and no reply, is answered")
        .hasSize(pairs)
        .allMatch(rrn -> rrn.startsWith("BSTQ"));
    assertThat(codes).as("answered by routing, not shed").containsExactly("92");
    // an answer to a reply has a type the host cannot decode, so it is looked for in the raw bytes
    assertThat(ISO_HOST.noFrameContaining("BSTR", Duration.ofSeconds(2))).as("no reply is answered").isTrue();
    await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
        DOWNSTREAM.verify(pairs, postRequestedFor(urlEqualTo("/api/reply"))
            .withRequestBody(matchingJsonPath("$.callbackResponse", equalTo("true")))
            .withRequestBody(matchingJsonPath("$.orphanResponse", equalTo("true")))));
  }

  private void reloadConfiguration() {
    for (ConfigGroup group : ConfigGroup.values()) {
      systemPropertiesService.reload(group);
    }
  }

  private IsoMessage request(String processingCode, String rrn, String productIndicator) {
    return IsoMessages.authRequest("4111111111111111", processingCode, 150000,
        String.valueOf(stanSeq.incrementAndGet()), rrn, productIndicator);
  }

  private IsoMessage sendOut(String rrn) throws InterruptedException {
    IsoMessage request = request("980000", rrn, "E777");
    enhancedIsoClient.sendWithCallback(request);
    assertThat(ISO_HOST.awaitMessage(
        m -> m.getType() == 0x200 && rrn.equals(m.getField(37).toString()), Duration.ofSeconds(10)))
        .as("request reached the switch")
        .isNotNull();
    ISO_HOST.drain();
    return request;
  }

  private IsoMessage awaitAnswer(String rrn) throws InterruptedException {
    IsoMessage answer = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(m.getField(37).toString()), Duration.ofSeconds(10));
    assertThat(answer).isNotNull();
    return answer;
  }

  private void assertForwardedAs(String rrn, boolean late, boolean orphan) {
    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> DOWNSTREAM.verify(1,
        postRequestedFor(urlEqualTo("/api/reply"))
            .withRequestBody(matchingJsonPath("$.rrn", equalTo(rrn)))
            .withRequestBody(matchingJsonPath("$.callbackResponse", equalTo("true")))
            .withRequestBody(matchingJsonPath("$.externalRequest", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.lateResponse", equalTo(String.valueOf(late))))
            .withRequestBody(matchingJsonPath("$.orphanResponse", equalTo(String.valueOf(orphan))))));
  }

  private static final class JsonCapture extends AbstractAppender {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JsonLogLayout layout = JsonLogLayout.createLayout("inbound-e2e");
    private final List<String> lines = new CopyOnWriteArrayList<>();

    JsonCapture() {
      super("inbound-classification-capture", null, null, true, Property.EMPTY_ARRAY);
    }

    @Override
    public void append(LogEvent event) {
      lines.add(layout.toSerializable(event.toImmutable()));
    }

    /** The first line whose message starts with {@code prefix} and holds every other fragment. */
    JsonNode line(String prefix, String... fragments) {
      return lines.stream()
          .map(JsonCapture::parse)
          .filter(node -> {
            String message = node.path("context").path("message").asText("");
            return message.startsWith(prefix) && List.of(fragments).stream().allMatch(message::contains);
          })
          .findFirst()
          .orElseThrow(() -> new AssertionError("no log line starting with " + prefix));
    }

    private static JsonNode parse(String json) {
      try {
        return MAPPER.readTree(json);
      } catch (Exception e) {
        throw new IllegalStateException("captured log line is not valid JSON: " + json, e);
      }
    }
  }
}
