package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import java.net.SocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Follows the ISO8583 connection: logs every attempt, signs on each time a connection is
 * established and forgets the sign on when it is lost. Reconnecting itself is done by the
 * library.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class ConnectionMonitor {

  private final HealthCheckHelper healthCheckHelper;
  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoMessageProperties isoMessageProperties;

  // consecutive failures, reset once a connection is established
  private final AtomicInteger failedAttempts = new AtomicInteger();

  /** A new handler is needed for each pipeline, and a pipeline is built for each attempt. */
  public ChannelHandler createHandler() {
    return new ChannelDuplexHandler() {
      @Override
      public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress,
          SocketAddress localAddress, ChannelPromise promise) {
        watchAttempt(remoteAddress, promise);
        ctx.connect(remoteAddress, localAddress, promise);
      }

      @Override
      public void channelActive(ChannelHandlerContext ctx) {
        onConnected(ctx.channel());
        ctx.fireChannelActive();
      }

      @Override
      public void channelInactive(ChannelHandlerContext ctx) {
        onDisconnected(ctx.channel());
        ctx.fireChannelInactive();
      }
    };
  }

  private void watchAttempt(SocketAddress remoteAddress, ChannelPromise promise) {
    int attempt = failedAttempts.get() + 1;
    log.info(AppLogMessage.message("#Channel - connection attempt {} to {}", attempt, remoteAddress));
    promise.addListener((ChannelFutureListener) future -> {
      if (!future.isSuccess()) {
        failedAttempts.incrementAndGet();
        log.warn(AppLogMessage.message("#Channel - connection attempt {} to {} failed: {}, retrying in {} ms",
            attempt, remoteAddress, String.valueOf(future.cause()),
            isoMessageProperties.network().reconnectInterval()));
      }
    });
  }

  private void onConnected(Channel channel) {
    failedAttempts.set(0);
    log.info(AppLogMessage.message("#Channel - connected to {}", channel.remoteAddress()));
    if (isoMessageProperties.network().autoSignOnEnabled()) {
      signOn(channel);
    }
  }

  private void onDisconnected(Channel channel) {
    // a sign on belongs to the connection it was made on
    healthCheckHelper.setIsSignedOn(false);
    healthCheckHelper.setIsHealthy(false);
    log.warn(AppLogMessage.message("#Channel - disconnected from {}, signed off locally",
        channel.remoteAddress()));
  }

  // written to this channel directly: the client does not expose it until after channelActive
  private void signOn(Channel channel) {
    try {
      IsoMessage request = NetworkMessageHelper.create(messageFactoryHelper, NetworkInformationCode.LOGON);
      isoMessageLoggerHelper.logIsoMessage(request, IsoMessageLoggerHelper.OUTGOING_ISO);
      log.info(AppLogMessage.message("#Network - sending sign on after connecting"));
      channel.writeAndFlush(request).addListener((ChannelFutureListener) future -> {
        if (!future.isSuccess()) {
          log.error(AppLogMessage.message("#Network - sign on could not be sent").error(future.cause()));
        }
      });
    } catch (Exception e) {
      log.error(AppLogMessage.message("#Network - sign on could not be built").error(e));
    }
  }
}
