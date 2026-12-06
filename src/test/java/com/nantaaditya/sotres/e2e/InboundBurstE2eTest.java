package com.nantaaditya.sotres.e2e;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nantaaditya.sotres.BaseIntegrationTest;
import com.nantaaditya.sotres.e2e.support.E2eTestConfig;
import com.nantaaditya.sotres.e2e.support.FakeIsoHost;
import com.nantaaditya.sotres.e2e.support.IsoMessages;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Classification must belong to the message, not to the connection: a burst of mixed messages on one
 * channel has to come out the same as the same messages sent one at a time.
 */
class InboundBurstE2eTest extends BaseIntegrationTest {

  private static final long IN_FLIGHT_MS = 1000;
  private static final String SET_PROPERTY =
      "UPDATE system_properties SET property_value = ? WHERE group_id = ? AND property_id = ?";
  private static final String GET_PROPERTY =
      "SELECT property_value FROM system_properties WHERE group_id = ? AND property_id = ?";

  static final FakeIsoHost ISO_HOST = new FakeIsoHost();
  static final WireMockServer DOWNSTREAM = new WireMockServer(0);

  private final AtomicInteger stanSeq = new AtomicInteger(700000);
  private String seededPaths;
  private String seededCallbackSelectors;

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
  }

  @AfterEach
  void restore() {
    jdbcTemplate.update(SET_PROPERTY, seededPaths, "endpoint_path", "mapping");
    jdbcTemplate.update(SET_PROPERTY, seededCallbackSelectors, "registry", "callback_selector");
    reloadConfiguration();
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
    IsoMessage answer;
    while (answered.size() < pairs
        && (answer = ISO_HOST.awaitMessage(m -> m.getType() == 0x210, Duration.ofSeconds(5))) != null) {
      answered.add(answer.getField(37).toString());
    }

    assertThat(answered).as("every request, and no reply, is answered")
        .hasSize(pairs)
        .allMatch(rrn -> rrn.startsWith("BSTQ"));
    await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
        DOWNSTREAM.verify(pairs, postRequestedFor(urlEqualTo("/api/reply"))));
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
}
