package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import java.util.LinkedHashSet;
import java.util.Set;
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

  // how many unanswered attempts are remembered; with the default interval that is five minutes
  private static final int MAX_PENDING_SIGN_ON = 20;

  private final HealthCheckHelper healthCheckHelper;
  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoMessageProperties isoMessageProperties;

  private final Object lock = new Object();
  // STANs of the sign ons that can still be answered, oldest first
  private final Set<String> pendingSignOns = new LinkedHashSet<>();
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
      abandonSignOn();
      channel = null;
      markSignedOn(false);
    }
  }

  /**
   * Sign on asked for locally. Without a connection it is sent once there is one. While signed on
   * it is sent a single time: there is nothing to retry for.
   */
  public void requestSignOn() {
    synchronized (lock) {
      isSignedOff = false;
      if (channel == null) {
        log.warn(AppLogMessage.message("#Network - not connected, sign on is not sent now"));
        return;
      }
      if (healthCheckHelper.isSignedOn()) {
        send(channel);
        return;
      }
      startSigningOn();
    }
  }

  /** The host signed on to us. */
  public void onHostSignOn() {
    synchronized (lock) {
      isSignedOff = false;
      abandonSignOn();
      markSignedOn(true);
    }
  }

  /** Sign off from either side: the connection stays open. */
  public void signOff() {
    synchronized (lock) {
      isSignedOff = true;
      abandonSignOn();
      session++;
      healthCheckHelper.setIsSignedOn(false);
    }
  }

  /**
   * Reply to a sign on of ours, matched on the STAN (DE11). An approval of any unanswered attempt
   * signs us on; whatever arrives for the other attempts after that is ignored. A decline never
   * takes away a session that is already approved: a dead one is left to the echo to find.
   */
  public void onReply(String stan, String responseCode) {
    synchronized (lock) {
      if (!pendingSignOns.remove(stan)) {
        log.warn(AppLogMessage.message("#Network - ignoring sign on response, nothing pending for STAN {}",
            String.valueOf(stan)));
        return;
      }
      boolean isApproved = IsoResponseCode.APPROVED.getCode().equals(responseCode);
      if (isApproved) {
        markSignedOn(true);
        abandonSignOn();
        return;
      }
      log.warn(AppLogMessage.message("#Network - sign on declined with response code {}",
          String.valueOf(responseCode)));
      if (!healthCheckHelper.isSignedOn()) {
        markSignedOn(false);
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
        log.warn(AppLogMessage.message("#Network - not signed on after {} failed echoes, signing on again",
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
  }

  private void startSigningOn() {
    stopRetry();
    Channel target = channel;
    long interval = isoMessageProperties.network().signOnRetryInterval();
    send(target);
    retry = target.eventLoop().scheduleAtFixedRate(
        () -> send(target), interval, interval, TimeUnit.MILLISECONDS);
  }

  // stops retrying and forgets the attempts: their replies no longer matter
  private void abandonSignOn() {
    stopRetry();
    pendingSignOns.clear();
  }

  private void remember(String stan) {
    pendingSignOns.add(stan);
    if (pendingSignOns.size() > MAX_PENDING_SIGN_ON) {
      pendingSignOns.remove(pendingSignOns.iterator().next());
    }
  }

  private void stopRetry() {
    if (retry != null) {
      retry.cancel(false);
      retry = null;
    }
  }

  // each attempt is a new message, with its own STAN and transmission time. Under the lock, so a
  // retry that is already running cannot slip a sign on out after a sign off from another thread.
  private void send(Channel target) {
    synchronized (lock) {
      if (isSignedOff) {
        return;
      }
      try {
        IsoMessage request = NetworkMessageHelper.create(messageFactoryHelper, NetworkInformationCode.LOGON);
        // before the write: the reply can arrive before this method returns
        remember(IsoFieldHelper.getField(request, 11));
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
}
