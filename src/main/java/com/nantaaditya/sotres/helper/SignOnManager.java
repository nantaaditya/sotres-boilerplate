package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Owns the sign on: repeats it until it is approved, drops it with the connection, and remembers a
 * sign off from either side until somebody signs on again. The sign off is kept in memory only.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class SignOnManager {

  private final HealthCheckHelper healthCheckHelper;
  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoMessageProperties isoMessageProperties;

  private final Object lock = new Object();
  private Channel channel;
  private ScheduledFuture<?> retry;
  private boolean isSignedOff;
  // changes whenever the sign on state is set, so that a late echo result cannot count against it
  private long session;
  private int echoFailures;

  /** The channel is passed in because the client does not expose it until after channelActive. */
  public void onConnected(Channel connected) {
    synchronized (lock) {
      channel = connected;
      if (isSignedOff) {
        log.info(AppLogMessage.message("#Network - signed off, not signing on after connecting"));
      } else if (isoMessageProperties.network().autoSignOnEnabled()) {
        startSigningOn();
      }
    }
  }

  /** A sign on belongs to the connection it was made on. */
  public void onDisconnected() {
    synchronized (lock) {
      stopRetry();
      channel = null;
      markSignedOn(false);
    }
  }

  /** Sign on asked for locally. Without a connection it is sent once there is one. */
  public void requestSignOn() {
    synchronized (lock) {
      isSignedOff = false;
      if (channel == null) {
        log.warn(AppLogMessage.message("#Network - not connected, sign on is not sent now"));
        return;
      }
      startSigningOn();
    }
  }

  /** The host signed on to us. */
  public void onHostSignOn() {
    synchronized (lock) {
      isSignedOff = false;
      stopRetry();
      markSignedOn(true);
    }
  }

  /** Sign off from either side: the connection stays open. */
  public void signOff() {
    synchronized (lock) {
      isSignedOff = true;
      stopRetry();
      session++;
      healthCheckHelper.setIsSignedOn(false);
    }
  }

  /** Reply to a sign on of ours. */
  public void onReply(String responseCode) {
    synchronized (lock) {
      if (isSignedOff) {
        log.warn(AppLogMessage.message("#Network - ignoring sign on response, signed off since"));
        return;
      }
      boolean isApproved = IsoResponseCode.APPROVED.getCode().equals(responseCode);
      markSignedOn(isApproved);
      if (isApproved) {
        stopRetry();
      } else {
        log.warn(AppLogMessage.message("#Network - sign on declined with response code {}",
            String.valueOf(responseCode)));
      }
    }
  }

  /** To be read before an echo is sent, and passed back with its result. */
  public long session() {
    synchronized (lock) {
      return session;
    }
  }

  /**
   * Too many unanswered or declined echoes in a row mean the host no longer considers us signed on,
   * or cannot be reached: sign on again. This is not a sign off.
   */
  public void onEchoResult(long echoSession, boolean isApproved) {
    synchronized (lock) {
      if (echoSession != session || !healthCheckHelper.isSignedOn()) {
        return;
      }
      if (isApproved) {
        echoFailures = 0;
        return;
      }
      int maxFailure = isoMessageProperties.network().echoMaxFailure();
      echoFailures++;
      log.warn(AppLogMessage.message("#Network - echo failure {} of {}", echoFailures, maxFailure));
      if (echoFailures >= maxFailure) {
        log.warn(AppLogMessage.message("#Network - unhealthy after {} failed echoes, signing on again",
            echoFailures));
        markSignedOn(false);
        if (channel != null) {
          startSigningOn();
        }
      }
    }
  }

  private void markSignedOn(boolean isSignedOn) {
    session++;
    echoFailures = 0;
    healthCheckHelper.setIsSignedOn(isSignedOn);
    healthCheckHelper.setIsHealthy(isSignedOn);
  }

  private void startSigningOn() {
    stopRetry();
    Channel target = channel;
    long interval = isoMessageProperties.network().signOnRetryInterval();
    send(target);
    retry = target.eventLoop().scheduleAtFixedRate(
        () -> send(target), interval, interval, TimeUnit.MILLISECONDS);
  }

  private void stopRetry() {
    if (retry != null) {
      retry.cancel(false);
      retry = null;
    }
  }

  // each attempt is a new message, with its own STAN and transmission time
  private void send(Channel target) {
    try {
      IsoMessage request = NetworkMessageHelper.create(messageFactoryHelper, NetworkInformationCode.LOGON);
      isoMessageLoggerHelper.logIsoMessage(request, IsoMessageLoggerHelper.OUTGOING_ISO);
      log.info(AppLogMessage.message("#Network - sending sign on"));
      target.writeAndFlush(request).addListener((ChannelFutureListener) future -> {
        if (!future.isSuccess()) {
          log.error(AppLogMessage.message("#Network - sign on could not be sent").error(future.cause()));
        }
      });
    } catch (Exception e) {
      // swallowed on purpose: an exception would end the scheduled retry
      log.error(AppLogMessage.message("#Network - sign on could not be built").error(e));
    }
  }
}
