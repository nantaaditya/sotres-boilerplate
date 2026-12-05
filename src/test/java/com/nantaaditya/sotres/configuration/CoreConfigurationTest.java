package com.nantaaditya.sotres.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.kpavlov.jreactive8583.iso.J8583MessageFactory;
import com.nantaaditya.sotres.helper.CorrelationRegistry;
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
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CoreConfiguration")
class CoreConfigurationTest {

  // reserved for documentation (RFC 5737): never answers, so the connect stays pending
  private static final String UNANSWERED_HOST = "192.0.2.1";

  @AfterEach
  void clearInterruptFlag() {
    Thread.interrupted();
  }

  @Test
  @DisplayName("connect failure keeps its cause, names the server and does not interrupt the thread")
  void client_connectionRefused_keepsCause() throws IOException {
    int closedPort = closedPort();
    CoreConfiguration configuration = configurationFor("127.0.0.1", closedPort);

    Throwable thrown = catchThrowable(configuration::client);

    assertThat(thrown)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("127.0.0.1:" + closedPort)
        .hasRootCauseInstanceOf(ConnectException.class);
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  @DisplayName("interrupted while connecting: stays an InterruptedException and keeps the flag")
  void client_interrupted_keepsInterruptFlag() {
    CoreConfiguration configuration = configurationFor(UNANSWERED_HOST, 9);
    Thread.currentThread().interrupt();

    Throwable thrown = catchThrowable(configuration::client);

    assertThat(thrown).isInstanceOf(InterruptedException.class);
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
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
        new IsoMessageNetworkConfiguration(1000, 30, false, 60));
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
        ObservationRegistry.create());
  }
}
