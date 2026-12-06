package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoCallbackConstant;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.constant.RegistryType;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.AttributeKey;
import java.util.List;
import java.util.Map;
import lombok.extern.log4j.Log4j2;
import org.slf4j.MDC;

@Log4j2
public class IsoCallbackResponseHandler
    extends SimpleChannelInboundHandler<IsoMessage>
    implements IsoCallbackConstant {

  private final TracerHelper tracerHelper;
  private final CorrelationRegistry correlationRegistry;
  private final SystemPropertiesService systemPropertiesService;
  private final RegistryType registryType;

  private static final AttributeKey<IsoCategory> CALLBACK_KEY = AttributeKey.valueOf(CALLBACK_ATTRIBUTE);

  public IsoCallbackResponseHandler(CorrelationRegistry correlationRegistry,
      SystemPropertiesService systemPropertiesService,
      TracerHelper tracerHelper,
      RegistryType registryType) {

    this.correlationRegistry = correlationRegistry;
    this.tracerHelper = tracerHelper;
    this.systemPropertiesService = systemPropertiesService;
    this.registryType = registryType;
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, IsoMessage msg) {
    // this thread is the event loop: whatever is put in its MDC outlives the message
    Map<String, String> callerMdc = MDC.getCopyOfContextMap();
    String selector = IsoFields.of(msg).selector();
    Span span = tracerHelper.getTracer().nextSpan().name(CALLBACK_NAME).start();
    try (Tracer.SpanInScope _ = tracerHelper.getTracer().withSpan(span)) {
      tracerHelper.createTraceContext(msg);

      // match is response callback — deliver to the waiting future and classify
      // the selector list is read per message, not snapshotted: this handler is built on connect,
      // before the config cache is warm, and a snapshot would also ignore later reloads
      IsoCategory isoCategory = isCallbackReply(msg, selector)
          ? correlationRegistry.complete(msg)
          : IsoCategory.EXTERNAL_REQUEST;

      // attach the classification to the context so the Participant can read it
      ctx.channel().attr(CALLBACK_KEY).set(isoCategory);
      // pass everything to the TransactionProcessorParticipant
      ctx.fireChannelRead(msg);
    } finally {
      span.end();
      TracerHelper.restoreMdc(callerMdc);
    }
  }

  // only a response MTI can be a reply. In response mode the callback list is not read:
  // TransactionResponseParticipant completes the correlation there, and completing it here as well
  // would report the second attempt as an orphan
  private boolean isCallbackReply(IsoMessage msg, String selector) {
    if (RegistryType.CALLBACK != registryType || !IsoFieldHelper.isMTIResponse(msg.getType())) {
      return false;
    }
    List<String> selectors = ConfigGroup.getList(systemPropertiesService, ConfigGroup.REGISTRY_CALLBACK_SELECTOR);
    return selectors != null && selectors.contains(selector);
  }
}
