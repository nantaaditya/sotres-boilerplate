package com.nantaaditya.sotres.service;

import com.nantaaditya.sotres.helper.EnhancedIsoClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.NetworkMessageHelper;
import com.nantaaditya.sotres.helper.SignOnManager;
import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.solab.iso8583.IsoMessage;
import java.util.concurrent.TimeUnit;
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
  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoMessageProperties isoMessageProperties;
  private final ThreadPoolTaskScheduler scheduler;

  public NetworkService(EnhancedIsoClient enhancedIsoClient, MessageFactoryHelper messageFactoryHelper,
      HealthCheckHelper healthCheckHelper, IsoMessageProperties isoMessageProperties,
      IsoMessageLoggerHelper isoMessageLoggerHelper, SignOnManager signOnManager) {

    this.enhancedIsoClient = enhancedIsoClient;
    this.healthCheckHelper = healthCheckHelper;
    this.signOnManager = signOnManager;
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

  public boolean sendEcho() {
    try {
      if (enhancedIsoClient.isConnected() && healthCheckHelper.isSignedOn()) {
        IsoMessage request = constructMessage(NetworkInformationCode.ECHO);
        isoMessageLoggerHelper.logIsoMessage(request, IsoMessageLoggerHelper.OUTGOING_ISO);
        enhancedIsoClient.send(request, isoMessageProperties.network().timeOut(), TimeUnit.MILLISECONDS);
        return true;
      }
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error(AppLogMessage.message("#Network - send echo failed. with message : {}", e.getMessage()).error(e));
      return false;
    }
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
