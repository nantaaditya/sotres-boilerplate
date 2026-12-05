package com.nantaaditya.sotres.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import com.nantaaditya.sotres.helper.SignOnManager;
import com.nantaaditya.sotres.e2e.support.FakeIsoHost;
import com.nantaaditya.sotres.helper.ConnectionMonitor;
import com.nantaaditya.sotres.helper.CorrelationRegistry;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.PackagerConstant;
import com.nantaaditya.sotres.participant.NetworkProcessorParticipant;
import com.nantaaditya.sotres.participant.TransactionProcessorParticipant;
import com.nantaaditya.sotres.participant.TransactionResponseParticipant;
import com.nantaaditya.sotres.properties.ClientProperties;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.nantaaditya.sotres.properties.embedded.IsoMessageConnectionConfiguration;
import com.nantaaditya.sotres.properties.embedded.IsoMessageLogConfiguration;
import com.nantaaditya.sotres.properties.embedded.IsoMessageNetworkConfiguration;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.support.LogCapture;
import com.solab.iso8583.IsoMessage;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ISO8583 connection lifecycle")
class ConnectionLifecycleTest {

  private static final int RECONNECT_INTERVAL_MS = 200;
  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final Predicate<IsoMessage> SIGN_ON = message ->
      message.getType() == 0x800 && "001".equals(message.getField(70).toString());

  private final FakeIsoHost host = new FakeIsoHost();
  private final HealthCheckHelper healthCheckHelper = new HealthCheckHelper();

  private EnhancedIsoClient client;
  private LogCapture logs;

  @BeforeEach
  void captureLogs() {
    logs = LogCapture.start();
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.disconnectAsync();
      client.shutdown();
    }
    host.stop();
    logs.close();
  }

  @Test
  @DisplayName("sends sign on as soon as the connection is established")
  void connected_sendsSignOn() throws InterruptedException {
    host.start();

    client = connect(true);

    assertThat(host.awaitMessage(SIGN_ON, TIMEOUT)).isNotNull();
  }

  @Test
  @DisplayName("dropped connection: signs off locally, then reconnects and sends sign on again")
  void connectionDropped_signsOffAndSignsOnAgain() throws InterruptedException {
    host.start();
    client = connect(true);
    assertThat(host.awaitMessage(SIGN_ON, TIMEOUT)).isNotNull();
    healthCheckHelper.setIsSignedOn(true);
    healthCheckHelper.setIsHealthy(true);

    host.disconnectClient();

    await().atMost(TIMEOUT).until(() ->
        !healthCheckHelper.isSignedOn() && !healthCheckHelper.isHealthy());
    assertThat(host.awaitMessage(SIGN_ON, TIMEOUT)).isNotNull();
    await().atMost(TIMEOUT).untilAsserted(() ->
        assertThat(logs.messages()).anyMatch(m -> m.contains("#Channel - disconnected from")));
  }

  @Test
  @DisplayName("host down at startup: every attempt is logged, sign on follows once it is up")
  void hostDownAtStartup_logsAttemptsAndSignsOnLater() throws InterruptedException {
    client = connect(true);

    await().atMost(TIMEOUT).untilAsserted(() -> assertThat(logs.messages())
        .anyMatch(m -> m.contains("#Channel - connection attempt 1 to") && m.contains("failed"))
        .anyMatch(m -> m.contains("#Channel - connection attempt 3 to") && m.contains("failed")));

    host.start();

    assertThat(host.awaitMessage(SIGN_ON, TIMEOUT)).isNotNull();
    await().atMost(TIMEOUT).untilAsserted(() ->
        assertThat(logs.messages()).anyMatch(m -> m.contains("#Channel - connected to")));
  }

  @Test
  @DisplayName("auto sign on disabled: connects without sending anything")
  void autoSignOnDisabled_sendsNothing() throws InterruptedException {
    host.start();

    client = connect(false);

    await().atMost(TIMEOUT).until(host::isClientConnected);
    assertThat(host.noMessage(SIGN_ON, Duration.ofSeconds(1))).isTrue();
  }

  @Test
  @DisplayName("silent connection: sends our own echo after the idle timeout, given in milliseconds")
  void idleConnection_sendsEcho() throws InterruptedException {
    host.start();
    client = connect(false, 1_000);

    IsoMessage first = host.awaitMessage(message -> true, TIMEOUT);

    assertThat(first).isNotNull();
    assertThat(Integer.toHexString(first.getType())).isEqualTo("800");
    assertThat(String.valueOf((Object) first.getField(70))).isEqualTo("301");
  }

  private EnhancedIsoClient connect(boolean autoSignOn) throws InterruptedException {
    return connect(autoSignOn, 60_000);
  }

  private EnhancedIsoClient connect(boolean autoSignOn, int idleTimeout)
      throws InterruptedException {
    IsoMessageProperties properties = new IsoMessageProperties(
        null,
        new IsoMessageLogConfiguration(false, true, false),
        new IsoMessageConnectionConfiguration("127.0.0.1", host.getPort(), 1, "000000"),
        new IsoMessageNetworkConfiguration(RECONNECT_INTERVAL_MS, 30, false, 60, autoSignOn, 60_000, 3, idleTimeout));
    MessageFactoryHelper messageFactoryHelper = new MessageFactoryHelper(PackagerConstant.DEFAULT);
    IsoMessageLoggerHelper loggerHelper = mock(IsoMessageLoggerHelper.class);

    return new CoreConfiguration(
        properties,
        messageFactoryHelper,
        mock(SystemPropertiesService.class),
        mock(CorrelationRegistry.class),
        mock(TracerHelper.class),
        mock(IsoResponseSender.class),
        loggerHelper,
        mock(ParticipantConfigurationProperties.class),
        mock(ClientProperties.class),
        mock(NetworkProcessorParticipant.class),
        mock(TransactionProcessorParticipant.class),
        mock(TransactionResponseParticipant.class),
        ObservationRegistry.create(),
        new ConnectionMonitor(
            new SignOnManager(healthCheckHelper, messageFactoryHelper, loggerHelper, properties),
            properties, messageFactoryHelper, loggerHelper),
        healthCheckHelper)
        .client();
  }
}
