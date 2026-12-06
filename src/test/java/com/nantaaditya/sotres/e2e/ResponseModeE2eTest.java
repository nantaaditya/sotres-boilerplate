package com.nantaaditya.sotres.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.nantaaditya.sotres.BaseIntegrationTest;
import com.nantaaditya.sotres.e2e.support.FakeIsoHost;
import com.nantaaditya.sotres.e2e.support.IsoMessages;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.support.LogCapture;
import com.solab.iso8583.IsoMessage;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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
 * RESPONSE mode: {@link EnhancedIsoClient#send} blocks until the correlated reply arrives. Both
 * selector lists hold the reply's selector, as the shipped {@code dml.sql} seeds them.
 */
class ResponseModeE2eTest extends BaseIntegrationTest {

  private static final String REPLY_SELECTOR = "21.97-E001";
  private static final String SET_RESPONSE_SELECTOR =
      "UPDATE system_properties SET property_value = ? "
          + "WHERE group_id = 'registry' AND property_id = 'response_selector'";

  static final FakeIsoHost ISO_HOST = new FakeIsoHost();

  private String seededSelectors;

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
    ISO_HOST.start();
  }

  @AfterAll
  static void stopInfra() {
    ISO_HOST.stop();
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("iso8583.configuration.connection.host", () -> "127.0.0.1");
    registry.add("iso8583.configuration.connection.port", ISO_HOST::getPort);
    registry.add("iso8583.configuration.network.reconnect-interval", () -> 2000);
    registry.add("iso8583.configuration.network.scheduled-echo-enabled", () -> false);
    registry.add("client.registry-type", () -> "RESPONSE");
  }

  @BeforeEach
  void ready() {
    await().atMost(Duration.ofSeconds(20)).until(ISO_HOST::isClientConnected);
    await().atMost(Duration.ofSeconds(10)).until(healthCheckHelper::isSignedOn);
    // the database is shared by every e2e class, so the row is put back afterwards
    seededSelectors = jdbcTemplate.queryForObject(
        "SELECT property_value FROM system_properties "
            + "WHERE group_id = 'registry' AND property_id = 'response_selector'", String.class);
    jdbcTemplate.update(SET_RESPONSE_SELECTOR, REPLY_SELECTOR);
    for (ConfigGroup group : ConfigGroup.values()) {
      systemPropertiesService.reload(group);
    }
    ISO_HOST.drain();
  }

  @AfterEach
  void restoreSeed() {
    if (seededSelectors != null) {
      jdbcTemplate.update(SET_RESPONSE_SELECTOR, seededSelectors);
    }
  }

  @Test
  @DisplayName("a request whose selector is listed is still answered")
  void listedRequest_isAnswered() throws Exception {
    // no handler is registered for this selector, so the answer comes from routing alone
    jdbcTemplate.update(SET_RESPONSE_SELECTOR, "20.97-E999");
    systemPropertiesService.reload(ConfigGroup.REGISTRY_RESPONSE_SELECTOR);
    String rrn = "RRN000000302";

    ISO_HOST.send(IsoMessages.authRequest(
        "4111111111111111", "970000", 150000, "300002", rrn, "E999"));

    IsoMessage answer = ISO_HOST.awaitMessage(
        m -> m.getType() == 0x210 && rrn.equals(m.getField(37).toString()), Duration.ofSeconds(5));
    assertThat(answer).as("the switch gets an answer to its request").isNotNull();
    assertThat(answer.getField(39).toString()).isEqualTo("92");
  }

  @Test
  @DisplayName("a reply arriving after the caller gave up is an orphan and gets no answer")
  void replyAfterTimeout_isAnOrphan() throws Exception {
    String rrn = "RRN000000303";
    IsoMessage request = IsoMessages.authRequest(
        "4111111111111111", "970000", 150000, "300003", rrn, "E001");

    try (LogCapture logs = LogCapture.start()) {
      assertThat(enhancedIsoClient.send(request, Duration.ofMillis(500)).getField(39).toString())
          .isEqualTo("68");
      assertThat(ISO_HOST.awaitMessage(
          m -> m.getType() == 0x200 && rrn.equals(m.getField(37).toString()), Duration.ofSeconds(5)))
          .isNotNull();
      ISO_HOST.drain();

      ISO_HOST.send(IsoMessages.callbackReply(request, "E001", "00"));

      assertThat(ISO_HOST.noFrameContaining(rrn, Duration.ofSeconds(2))).isTrue();
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(logs.messages())
          .anyMatch(message -> message.contains("completed [ORPHAN]")));
    }
  }

  @Test
  @DisplayName("a reply on a selector in both lists completes its correlation once")
  void reply_completesCorrelationOnce() throws Exception {
    String rrn = "RRN000000301";
    IsoMessage request = IsoMessages.authRequest(
        "4111111111111111", "970000", 150000, "300001", rrn, "E001");

    try (LogCapture logs = LogCapture.start()) {
      CompletableFuture<IsoMessage> answer = CompletableFuture.supplyAsync(
          () -> enhancedIsoClient.send(request, Duration.ofSeconds(10)));
      assertThat(ISO_HOST.awaitMessage(
          m -> m.getType() == 0x200 && rrn.equals(m.getField(37).toString()), Duration.ofSeconds(10)))
          .as("request reached the switch")
          .isNotNull();

      ISO_HOST.send(IsoMessages.callbackReply(request, "E001", "00"));

      assertThat(answer.get(15, TimeUnit.SECONDS).getField(39).toString()).isEqualTo("00");
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(logs.messages())
          .anyMatch(message -> message.contains("response registry") && message.contains("completed [")));
      assertThat(logs.messages())
          .anyMatch(message -> message.contains("completed [SUCCESS]"))
          .noneMatch(message -> message.contains("orphan response"));
    }
  }
}
