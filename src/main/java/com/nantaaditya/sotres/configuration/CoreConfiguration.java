package com.nantaaditya.sotres.configuration;

import com.github.kpavlov.jreactive8583.client.ClientConfiguration;
import com.nantaaditya.sotres.helper.ConnectionMonitor;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.CorrelationRegistry;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.dto.IsoClientConfigurationRequest;
import com.nantaaditya.sotres.participant.NetworkProcessorParticipant;
import com.nantaaditya.sotres.participant.TransactionProcessorParticipant;
import com.nantaaditya.sotres.participant.TransactionResponseParticipant;
import com.nantaaditya.sotres.properties.ClientProperties;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.nantaaditya.sotres.properties.embedded.IsoMessageConnectionConfiguration;
import com.nantaaditya.sotres.properties.embedded.IsoMessageNetworkConfiguration;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import io.micrometer.observation.ObservationRegistry;
import java.net.InetSocketAddress;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Main process to connect to TCP and process the message
 */
@Configuration
@RequiredArgsConstructor
public class CoreConfiguration {

  private final IsoMessageProperties isoMessageProperties;
  private final MessageFactoryHelper messageFactoryHelper;
  private final SystemPropertiesService systemPropertiesService;
  private final CorrelationRegistry correlationRegistry;
  private final TracerHelper tracerHelper;
  private final IsoResponseSender isoResponseSender;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final ParticipantConfigurationProperties participantConfigurationProperties;
  private final ClientProperties clientProperties;
  private final NetworkProcessorParticipant networkProcessorParticipant;
  private final TransactionProcessorParticipant transactionProcessorParticipant;
  private final TransactionResponseParticipant transactionResponseParticipant;
  private final ObservationRegistry observationRegistry;
  private final ConnectionMonitor connectionMonitor;
  private final HealthCheckHelper healthCheckHelper;

  @Bean
  public EnhancedIsoClient client() throws InterruptedException {

    IsoMessageNetworkConfiguration networkConfiguration = isoMessageProperties.network();
    IsoMessageConnectionConfiguration connectionConfiguration = isoMessageProperties.connection();
    String host = connectionConfiguration.host();
    int port = connectionConfiguration.port();

    IsoClientConfigurationRequest clientConfiguration = createConfiguration(host, port,
        networkConfiguration, connectionConfiguration);
    EnhancedIsoClient client = new EnhancedIsoClient(clientConfiguration);

    client.addMessageListener(networkProcessorParticipant); // for network handling
    client.addMessageListener(transactionProcessorParticipant); // for transaction request handling
    client.addMessageListener(transactionResponseParticipant); // for transaction response handling when using registry = response

    client.init();
    awaitFirstConnection(client);
    return client;
  }

  // The first attempt is awaited, so a reachable server is normally connected when startup ends,
  // but it does not have to succeed: the library retries every reconnect interval, both after a
  // failed attempt and after a dropped connection. Failing startup here would not stop it.
  // The outcome of each attempt is logged by ConnectionMonitor.
  private void awaitFirstConnection(EnhancedIsoClient client) throws InterruptedException {
    try {
      client.connectAsync().await();
    } catch (InterruptedException e) {
      // startup is being aborted: stop retrying and release the event loops
      client.disconnectAsync();
      client.shutdown();
      Thread.currentThread().interrupt();
      throw e;
    }
  }

  private IsoClientConfigurationRequest createConfiguration(String host,
      int port, IsoMessageNetworkConfiguration networkConfiguration,
      IsoMessageConnectionConfiguration connectionConfiguration) {
    return new IsoClientConfigurationRequest(
        new InetSocketAddress(host, port),
        ClientConfiguration.newBuilder()
            .reconnectInterval(networkConfiguration.reconnectInterval())
            .addEchoMessageListener(false)
            .idleTimeout(networkConfiguration.timeOut())
            .workerThreadsCount(connectionConfiguration.workerThreadCount())
            .logSensitiveData(!isoMessageProperties.log().maskingEnabled())
            .describeFieldsInLog(isoMessageProperties.log().fieldDescriptionEnabled())
            .addLoggingHandler(isoMessageProperties.log().defaultLogHandlerEnabled())
            .build(),
        messageFactoryHelper.getDefaultMessageFactory(),
        correlationRegistry,
        isoResponseSender,
        isoMessageLoggerHelper,
        systemPropertiesService,
        tracerHelper,
        participantConfigurationProperties,
        clientProperties,
        observationRegistry,
        connectionMonitor,
        healthCheckHelper
    );
  }

}
