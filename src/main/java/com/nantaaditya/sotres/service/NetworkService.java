package com.nantaaditya.sotres.service;

import com.nantaaditya.sotres.helper.EchoTracker;
import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoFieldHelper;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.NetworkMessageHelper;
import com.nantaaditya.sotres.helper.SignOnManager;
import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.solab.iso8583.IsoMessage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.log4j.Log4j2;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Log4j2
@Component
public class NetworkService {

  private final EnhancedIsoClient enhancedIsoClient;
  private final HealthCheckHelper healthCheckHelper;
  private final SignOnManager signOnManager;
  private final EchoTracker echoTracker;
  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoMessageProperties isoMessageProperties;
  private final ThreadPoolTaskScheduler scheduler;

  public NetworkService(EnhancedIsoClient enhancedIsoClient, MessageFactoryHelper messageFactoryHelper,
      HealthCheckHelper healthCheckHelper, IsoMessageProperties isoMessageProperties,
      IsoMessageLoggerHelper isoMessageLoggerHelper, SignOnManager signOnManager,
      EchoTracker echoTracker) {

    this.enhancedIsoClient = enhancedIsoClient;
    this.healthCheckHelper = healthCheckHelper;
    this.signOnManager = signOnManager;
    this.echoTracker = echoTracker;
    this.isoMessageProperties = isoMessageProperties;
    this.messageFactoryHelper = messageFactoryHelper;
    this.isoMessageLoggerHelper = isoMessageLoggerHelper;

    this.scheduler = new ThreadPoolTaskScheduler();
    this.scheduler.setThreadNamePrefix("Network-");
    this.scheduler.setPoolSize(3);
    this.scheduler.initialize();
  }

  @EventListener(ApplicationReadyEvent.class)
  public void onStart() {
    Runnable task = () -> {
      if (isoMessageProperties.network().scheduledEchoEnabled()) {
        sendEcho();
      }
    };
    this.scheduler.scheduleAtFixedRate(task, isoMessageProperties.network().echoInterval());

  }

  @Async
  public void sendSignOn() {
    signOnManager.requestSignOn();
  }

  @Async
  public void sendSignOff() {
    // first: the sign off holds even if the host never answers, or cannot be reached
    signOnManager.signOff();
    sendMessage(NetworkInformationCode.LOGOFF, "log off");
  }

  /**
   * Sends an echo and waits for its reply.
   *
   * <p>Must run on a worker thread — never the Netty event loop, which delivers the reply.
   *
   * @return true only if the host approved it
   */
  public boolean sendEcho() {
    if (!enhancedIsoClient.isConnected() || !healthCheckHelper.isSignedOn()) {
      return false;
    }
    long session = signOnManager.session();
    IsoMessage request = constructMessage(NetworkInformationCode.ECHO);
    String stan = IsoFieldHelper.getField(request, 11);
    CompletableFuture<String> reply = echoTracker.expect(stan);
    try {
      boolean isApproved = awaitApproval(request, reply);
      signOnManager.onEchoResult(session, isApproved);
      return isApproved;
    } catch (InterruptedException e) {
      // shutting down, says nothing about the host
      Thread.currentThread().interrupt();
      log.error(AppLogMessage.message("#Network - send echo failed. with message : {}", e.getMessage()).error(e));
      return false;
    } finally {
      echoTracker.forget(stan);
    }
  }

  private boolean awaitApproval(IsoMessage request, CompletableFuture<String> reply)
      throws InterruptedException {
    long timeOut = isoMessageProperties.network().timeOut();
    try {
      isoMessageLoggerHelper.logIsoMessage(request, IsoMessageLoggerHelper.OUTGOING_ISO);
      enhancedIsoClient.send(request, timeOut, TimeUnit.MILLISECONDS);
      String responseCode = reply.get(timeOut, TimeUnit.MILLISECONDS);
      if (IsoResponseCode.APPROVED.getCode().equals(responseCode)) {
        return true;
      }
      log.warn(AppLogMessage.message("#Network - echo declined with response code {}",
          String.valueOf(responseCode)));
    } catch (TimeoutException e) {
      log.warn(AppLogMessage.message("#Network - no echo response within {} ms", timeOut).error(e));
    } catch (ExecutionException | RuntimeException e) {
      log.error(AppLogMessage.message("#Network - echo could not be sent").error(e));
    }
    return false;
  }

  private void sendMessage(NetworkInformationCode nic, String message) {
    try {
      if (enhancedIsoClient.isConnected()) {
        IsoMessage request = constructMessage(nic);
        isoMessageLoggerHelper.logIsoMessage(request, IsoMessageLoggerHelper.OUTGOING_ISO);
        enhancedIsoClient.send(request, isoMessageProperties.network().timeOut(), TimeUnit.MILLISECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error(AppLogMessage.message("#Network - send {} failed. with message : {}", message, e.getMessage()).error(e));
    }
  }

  private IsoMessage constructMessage(NetworkInformationCode nic) {
    return NetworkMessageHelper.create(messageFactoryHelper, nic);
  }
}
