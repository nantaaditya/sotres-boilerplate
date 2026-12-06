package com.nantaaditya.sotres.participant;

import com.github.kpavlov.jreactive8583.IsoMessageListener;
import com.nantaaditya.sotres.helper.InboundClassifier;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.solab.iso8583.IsoMessage;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.netty.channel.ChannelHandlerContext;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * The only listener on the ISO client: classifies a message and passes it, together with the result,
 * to the participant that handles that kind, all on the same thread.
 */
@Component
@RequiredArgsConstructor
public class InboundDispatcher implements IsoMessageListener<IsoMessage> {

  // the name predates the dispatcher; kept so that existing trace queries still match
  private static final String SPAN_NAME = "iso-callback-message";

  private final InboundClassifier inboundClassifier;
  private final TracerHelper tracerHelper;
  private final NetworkProcessorParticipant networkProcessorParticipant;
  private final TransactionProcessorParticipant transactionProcessorParticipant;
  private final TransactionResponseParticipant transactionResponseParticipant;

  @Override
  public boolean applies(@NotNull IsoMessage isoMessage) {
    return true;
  }

  @Override
  public boolean onMessage(@NotNull ChannelHandlerContext ctx, @NotNull IsoMessage isoMessage) {
    // this thread serves other messages too: whatever is put in its MDC must not outlive this one
    Map<String, String> callerMdc = MDC.getCopyOfContextMap();
    Span span = tracerHelper.getTracer().nextSpan().name(SPAN_NAME).start();
    try (Tracer.SpanInScope _ = tracerHelper.getTracer().withSpan(span)) {
      tracerHelper.createTraceContext(isoMessage);
      InboundMessage inbound = inboundClassifier.classify(isoMessage);
      switch (inbound.kind()) {
        case NETWORK -> networkProcessorParticipant.onMessage(ctx, isoMessage);
        case REGISTRY_REPLY -> transactionResponseParticipant.complete(isoMessage, inbound);
        case NEW_REQUEST, CALLBACK_REPLY, UNLISTED_REPLY ->
            transactionProcessorParticipant.process(ctx, isoMessage, inbound);
      }
    } finally {
      span.end();
      TracerHelper.restoreMdc(callerMdc);
    }
    return false;
  }
}
