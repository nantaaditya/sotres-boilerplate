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
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import java.net.SocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Follows the ISO8583 connection: logs every attempt and tells {@link SignOnManager} when a
 * connection is established or lost. Reconnecting itself is done by the library.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class ConnectionMonitor {

  private final SignOnManager signOnManager;
  private final IsoMessageProperties isoMessageProperties;
  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;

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

  /** Reports a connection on which nothing was read or written for the idle timeout. */
  public ChannelHandler createIdleTimer() {
    return new IdleStateHandler(0, 0, isoMessageProperties.network().idleTimeout(), TimeUnit.MILLISECONDS);
  }

  /** Keeps a silent connection alive with an echo; its reply is not tracked. */
  public ChannelHandler createIdleHandler() {
    return new ChannelInboundHandlerAdapter() {
      @Override
      public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
        if (!(event instanceof IdleStateEvent)) {
          ctx.fireUserEventTriggered(event);
          return;
        }
        IsoMessage echo = NetworkMessageHelper.create(messageFactoryHelper, NetworkInformationCode.ECHO);
        isoMessageLoggerHelper.logIsoMessage(echo, IsoMessageLoggerHelper.OUTGOING_ISO);
        ctx.writeAndFlush(echo);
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
    signOnManager.onConnected(channel);
  }

  private void onDisconnected(Channel channel) {
    signOnManager.onDisconnected();
    log.warn(AppLogMessage.message("#Channel - disconnected from {}, signed off locally",
        channel.remoteAddress()));
  }
}
