package com.nantaaditya.sotres.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.helper.SignOnManager;
import com.github.kpavlov.jreactive8583.iso.J8583MessageFactory;
import com.nantaaditya.sotres.helper.ConnectionMonitor;
import com.nantaaditya.sotres.helper.CorrelationRegistry;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.TracerHelper;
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
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CoreConfiguration")
class CoreConfigurationTest {

  // reserved for documentation (RFC 5737): never answers, so the connect stays pending
  private static final String UNANSWERED_HOST = "192.0.2.1";
  private static final int RECONNECT_INTERVAL_MS = 200;

  private EnhancedIsoClient client;

  @AfterEach
  void tearDown() {
    Thread.interrupted();
    if (client != null) {
      client.disconnectAsync();
      client.shutdown();
    }
  }

  @Test
  @DisplayName("host down at startup: the client is still created, disconnected")
  void client_hostDown_startsDisconnected() throws Exception {
    client = configurationFor("127.0.0.1", closedPort()).client();

    assertThat(client.isConnected()).isFalse();
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  @DisplayName("host comes up after startup: the client connects by itself")
  void client_hostComesUpLater_connects() throws Exception {
    int port = closedPort();
    client = configurationFor("127.0.0.1", port).client();

    try (ServerSocket host = listenOn(port); Socket _ = host.accept()) {
      await().atMost(Duration.ofSeconds(5)).until(client::isConnected);
    }
  }

  @Test
  @DisplayName("host up at startup, then drops the connection: the client reconnects")
  void client_connectionDropped_reconnects() throws Exception {
    try (ServerSocket host = listenOn(0)) {
      client = configurationFor("127.0.0.1", host.getLocalPort()).client();
      host.accept().close();

      try (Socket _ = host.accept()) {
        await().atMost(Duration.ofSeconds(5)).until(client::isConnected);
      }
    }
  }

  @Test
  @DisplayName("shut down while disconnected: no further connection attempts")
  void client_shutdownWhileDisconnected_stopsRetrying() throws Exception {
    int port = closedPort();
    client = configurationFor("127.0.0.1", port).client();

    client.shutdown();

    try (ServerSocket host = listenOn(port)) {
      host.setSoTimeout(RECONNECT_INTERVAL_MS * 5);
      assertThatThrownBy(host::accept).isInstanceOf(SocketTimeoutException.class);
    }
  }

  @Test
  @DisplayName("interrupted while connecting: fails startup and leaves no event loop running")
  void client_interrupted_failsAndReleasesThreads() {
    Set<String> before = eventLoopGroups();
    CoreConfiguration configuration = configurationFor(UNANSWERED_HOST, 9);
    Thread.currentThread().interrupt();

    Throwable thrown = catchThrowable(configuration::client);

    assertThat(thrown).isInstanceOf(InterruptedException.class);
    assertThat(Thread.interrupted()).isTrue();
    await().atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(before).containsAll(eventLoopGroups()));
  }

  // groups, not threads: cached Spring contexts of other tests in this JVM keep their own clients,
  // whose existing groups may start another thread at any moment
  private static Set<String> eventLoopGroups() {
    return Thread.getAllStackTraces().keySet().stream()
        .map(Thread::getName)
        .filter(name -> name.startsWith("nioEventLoopGroup-"))
        .map(name -> name.substring(0, name.lastIndexOf('-')))
        .collect(Collectors.toSet());
  }

  private static ServerSocket listenOn(int port) throws IOException {
    ServerSocket socket = new ServerSocket();
    socket.setReuseAddress(true);
    socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    socket.setSoTimeout(5000);
    return socket;
  }

  private static int closedPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  @SuppressWarnings("unchecked")
  private static CoreConfiguration configurationFor(String host, int port) {
    IsoMessageProperties properties = new IsoMessageProperties(
        null,
        new IsoMessageLogConfiguration(false, true, false),
        new IsoMessageConnectionConfiguration(host, port, 1, "000000"),
        new IsoMessageNetworkConfiguration(RECONNECT_INTERVAL_MS, 30, false, 60, false, 60_000, 3, 60_000));
    MessageFactoryHelper messageFactoryHelper = mock(MessageFactoryHelper.class);
    J8583MessageFactory<com.solab.iso8583.IsoMessage> messageFactory = mock(J8583MessageFactory.class);
    when(messageFactoryHelper.getDefaultMessageFactory()).thenReturn(messageFactory);

    return new CoreConfiguration(
        properties,
        messageFactoryHelper,
        mock(SystemPropertiesService.class),
        mock(CorrelationRegistry.class),
        mock(TracerHelper.class),
        mock(IsoResponseSender.class),
        mock(IsoMessageLoggerHelper.class),
        mock(ParticipantConfigurationProperties.class),
        mock(ClientProperties.class),
        mock(NetworkProcessorParticipant.class),
        mock(TransactionProcessorParticipant.class),
        mock(TransactionResponseParticipant.class),
        ObservationRegistry.create(),
        new ConnectionMonitor(new SignOnManager(new HealthCheckHelper(), messageFactoryHelper,
            mock(IsoMessageLoggerHelper.class), properties), properties,
            messageFactoryHelper, mock(IsoMessageLoggerHelper.class)),
        new HealthCheckHelper());
  }
}
