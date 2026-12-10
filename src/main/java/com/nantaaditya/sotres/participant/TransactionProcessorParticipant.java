package com.nantaaditya.sotres.participant;

import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoFieldHelper;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoObservationContext;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.ObservationHelper;
import com.nantaaditya.sotres.helper.RequestContextHelper;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.InboundKind;
import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.constant.ManagerConstant;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.ReplyDecision;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.strategy.outgoing.SenderProtocolStrategy;
import com.nantaaditya.sotres.strategy.transaction.AbstractTransactionHandler;
import com.solab.iso8583.IsoMessage;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.Tracer.SpanInScope;
import io.netty.channel.ChannelHandlerContext;
import jakarta.validation.constraints.NotNull;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import lombok.extern.log4j.Log4j2;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * {@code process} runs on the ISO client's message thread and must never block: it hands the
 * transaction to {@link #ISO_TRANSACTION_EXECUTOR}. That executor's rejection policy MUST stay
 * {@code ABORT} (see {@link com.nantaaditya.sotres.properties.embedded.AsyncConfiguration}); with
 * {@code CALLER_RUNS} a saturated pool would run a whole transaction on the message thread and stall
 * every connection. A rejection is a normal shed: a request is answered DE39=96, a reply is dropped.
 */
@Log4j2
@Component
public class TransactionProcessorParticipant {

  static final String ISO_TRANSACTION_EXECUTOR = "isoTransactionAsyncTaskExecutor";
  static final String ISO_TRANSACTION_BULKHEAD = "isoTransactionBulkhead";

  private final SystemPropertiesService systemPropertiesService;
  private final SenderProtocolStrategy senderProtocolStrategy;
  private final List<AbstractTransactionHandler> transactionHandlers;
  private final ObservationRegistry observationRegistry;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoResponseSender isoResponseSender;
  private final TracerHelper tracerHelper;
  private final Tracer tracer;
  private final Executor isoTransactionExecutor;
  private final Semaphore inFlightBulkhead;
  // wait for a bulkhead permit, up to the transaction's whole life budget (flightQueueTimeOut)
  private final long inFlightAcquireTimeoutMs;
  private final IsoMessageProperties isoMessageProperties;
  private final HealthCheckHelper healthCheckHelper;
  private final TransactionReplyPolicy replyPolicy;

  public TransactionProcessorParticipant(SystemPropertiesService systemPropertiesService,
      List<AbstractTransactionHandler> transactionHandlers,
      IsoMessageLoggerHelper isoMessageLoggerHelper, IsoResponseSender isoResponseSender,
      ObservationRegistry observationRegistry, TracerHelper tracerHelper, Tracer tracer,
      List<SenderProtocolStrategy> senderProtocolStrategies,
      ParticipantConfigurationProperties participantConfigurationProperties,
      IsoMessageProperties isoMessageProperties,
      @Lazy @Qualifier(ISO_TRANSACTION_EXECUTOR) Executor isoTransactionExecutor,
      @Qualifier(ISO_TRANSACTION_BULKHEAD) Semaphore inFlightBulkhead,
      HealthCheckHelper healthCheckHelper, TransactionReplyPolicy replyPolicy) {

    rejectDuplicateSelectors(transactionHandlers);

    this.replyPolicy = replyPolicy;

    this.systemPropertiesService = systemPropertiesService;
    this.transactionHandlers = transactionHandlers;
    this.isoMessageLoggerHelper = isoMessageLoggerHelper;
    this.observationRegistry = observationRegistry;
    this.isoResponseSender = isoResponseSender;
    this.tracerHelper = tracerHelper;
    this.tracer = tracer;
    this.isoMessageProperties = isoMessageProperties;
    this.isoTransactionExecutor = isoTransactionExecutor;
    this.inFlightBulkhead = inFlightBulkhead;
    this.healthCheckHelper = healthCheckHelper;

    this.inFlightAcquireTimeoutMs = participantConfigurationProperties.getPool(ManagerConstant.TRANSACTION)
        .flightQueueTimeOut();


    this.senderProtocolStrategy = senderProtocolStrategies.stream()
        .filter(sender -> sender.getProtocol() == isoMessageProperties.outgoingProtocol())
        .findAny()
        .orElseThrow(() -> new IllegalStateException("no sender protocol strategy found: "+isoMessageProperties.outgoingProtocol()));
  }

  // two handlers on one selector would leave the choice between them to bean ordering
  private static void rejectDuplicateSelectors(List<AbstractTransactionHandler> handlers) {
    Map<String, AbstractTransactionHandler> owners = new HashMap<>();
    for (AbstractTransactionHandler handler : handlers) {
      for (String selector : handler.getSelectors()) {
        AbstractTransactionHandler owner = owners.putIfAbsent(selector, handler);
        if (owner != null) {
          throw new IllegalStateException("selector " + selector + " is claimed by both "
              + owner.getClass().getName() + " and " + handler.getClass().getName());
        }
      }
    }
  }

  public void process(@NotNull ChannelHandlerContext ctx, @NotNull IsoMessage isoMessage,
      @NotNull InboundMessage inbound) {
    // start observation + manual span on the ISO client's message thread; do NOT block here
    IsoObservationContext isoContext = tracerHelper.startIsoObservation(isoMessage, observationRegistry);
    Observation observation = isoContext.observation();
    Span span = isoContext.span();
    Map<String, String> mdc = isoContext.mdc();
    // once true, someone else ends the observation and the span and may already have answered
    boolean handedOver = false;

    try (SpanInScope _ = tracer.withSpan(span)) {
      if (InboundKind.UNLISTED_REPLY == inbound.kind()) {
        handedOver = true;
        dropUnlistedReply(isoMessage, observation, span);
        return;
      }

      Optional<IsoResponseCode> refusal = findRefusal(isoMessage);
      if (refusal.isPresent()) {
        handedOver = true;
        refuse(ctx, isoMessage, observation, span, refusal.get());
        return;
      }

      IsoFields fields = IsoFields.of(isoMessage);
      ObservationHelper.createTransactionContext(observation, fields.rrn(), fields.isoFeature());
      isoResponseSender.publishIsoEvent(observation, isoMessage, IsoResponseSender.ISO_REQUEST_EVENT, IsoMessageLoggerHelper.INCOMING_ISO);

      isoTransactionExecutor.execute(() -> handleTransaction(ctx, isoMessage, inbound, observation, span, mdc));
      handedOver = true;

      // logged inside the span scope: after the finally block the trace ids are gone from MDC
      log.info(AppLogMessage.message("#Transaction - message with RRN {} received", fields.rrn()));
    } catch (RejectedExecutionException rejected) {
      shed(ctx, isoMessage, rejected, "executor saturated", observation, span);
    } catch (RuntimeException failure) {
      if (handedOver) {
        log.error(AppLogMessage.message("#Transaction - failed after the message was handed over").error(failure));
      } else {
        shed(ctx, isoMessage, failure, "unexpected failure before hand-off", observation, span);
      }
    } finally {
      tracerHelper.restoreCallerMdc(isoContext);
    }
  }

  // a response is never answered: the code only marks the log and the observation
  private void dropUnlistedReply(IsoMessage isoMessage, Observation observation, Span span) {

    try {
      IsoFields fields = IsoFields.of(isoMessage);
      String code = IsoResponseCode.UNABLE_TO_ROUTE_TRANSACTION.getCode();
      log.error(AppLogMessage.message("#Transaction - unregistered reply {} with RRN {} dropped [{}]",
          fields.selector(), fields.rrn(), code));
      isoMessageLoggerHelper.logIsoMessage(isoMessage, IsoMessageLoggerHelper.INCOMING_ISO);
      ObservationHelper.createTransactionContext(observation, fields.rrn(), fields.isoFeature());
      ParticipantContext participantContext = new ParticipantContext();
      participantContext.onUpdate(null, isoMessage, null, null, observation);
      isoResponseSender.execute(participantContext, new ReplyDecision.Silent(code, null));
    } finally {
      observation.stop();
      span.end();
    }
  }

  // only requests are refused: replies still pass, what we sent may already have been processed
  private Optional<IsoResponseCode> findRefusal(IsoMessage isoMessage) {
    if (!IsoFieldHelper.isMTIRequest(isoMessage.getType())) {
      return Optional.empty();
    }
    if (!healthCheckHelper.isSignedOn()) {
      return Optional.of(IsoResponseCode.LINK_DOWN);
    }
    IsoFields fields = IsoFields.of(isoMessage);
    boolean wellFormed = fields.hasNumericAmount()
        && fields.hasProductIndicator()
        && fields.hasReadableFee();
    return wellFormed ? Optional.empty() : Optional.of(IsoResponseCode.FORMAT_ERROR);
  }

  private void refuse(ChannelHandlerContext ctx, IsoMessage isoMessage,
      Observation observation, Span span, IsoResponseCode code) {

    try {
      log.warn(AppLogMessage.message("#Transaction - refusing RRN {} with {}",
          IsoFields.of(isoMessage).rrn(), code));
      isoMessageLoggerHelper.logIsoMessage(isoMessage, IsoMessageLoggerHelper.INCOMING_ISO);
      ParticipantContext participantContext = new ParticipantContext();
      participantContext.onUpdate(ctx, isoMessage, null, null, observation);
      isoResponseSender.sendResponseWithObservation(participantContext, code.getCode(), null);
    } finally {
      observation.stop();
      span.end();
    }
  }

  private void handleTransaction(ChannelHandlerContext ctx, IsoMessage isoMessage,
      InboundMessage inbound, Observation observation, Span span, Map<String, String> mdc) {

    ParticipantContext participantContext = new ParticipantContext();
    boolean acquired = false;

    // must come before the scopes open: setContextMap replaces the map and would drop the
    // traceId/spanId that opening them puts into MDC
    MDC.setContextMap(mdc);
    try (SpanInScope _ = tracer.withSpan(span);
        Observation.Scope _ = observation.openScope()) {

      isoMessageLoggerHelper.logIsoMessage(isoMessage, IsoMessageLoggerHelper.INCOMING_ISO);

      // built here, not on the message thread: it reads configuration that can be unreadable, and
      // from here on a failure reaches the reply policy like any other
      participantContext.onUpdate(ctx, isoMessage, null, null, observation);
      RequestContext requestContext =
          RequestContextHelper.create(isoMessage, systemPropertiesService, inbound.category());

      Optional<AbstractTransactionHandler> maybeHandler = findTransactionHandler(requestContext);

      if (maybeHandler.isEmpty()) {
        log.warn(AppLogMessage.message("#Transaction - skipping unknown transaction handler {}", requestContext.getSelector()));
        participantContext.onUpdate(ctx, isoMessage, null, requestContext, observation);
        isoResponseSender.sendResponseWithObservation(participantContext, IsoResponseCode.UNABLE_TO_ROUTE_TRANSACTION.getCode(), null);
        return;
      }

      AbstractTransactionHandler handler = maybeHandler.get();
      participantContext.onUpdate(ctx, isoMessage, handler, requestContext, observation);

      acquired = inFlightBulkhead.tryAcquire(inFlightAcquireTimeoutMs, TimeUnit.MILLISECONDS);
      if (!acquired) {
        log.error(AppLogMessage.message("#Transaction - in-flight bulkhead saturated, shedding RRN {}", requestContext.getRrn()));
        isoResponseSender.sendResponseWithObservation(participantContext, IsoResponseCode.SYSTEM_MALFUNCTION.getCode(), null);
        return;
      }

      participantContext.getTransactionHandler().execute(participantContext);            // blocking validate + process
      ResponseContext responseContext = senderProtocolStrategy.send(                     // blocking downstream call
          participantContext.getChannelHandlerContext(),
          participantContext.getIsoMessage(),
          participantContext.getRequestContext()
      );
      participantContext.onResponse(responseContext);
      replyPolicy.answer(participantContext);                                            // writes ISO response

    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      replyPolicy.fail(participantContext, exception);
    } catch (Exception exception) {
      // a failure before there is a request context is not something a strategy records
      if (participantContext.getRequestContext() == null) {
        ObservationHelper.observeResponse(observation, null, exception);
      }
      replyPolicy.fail(participantContext, exception);
    } finally {
      if (acquired) {
        inFlightBulkhead.release();
      }

      observation.stop();
      span.end();
      MDC.clear();
    }
  }

  // the transaction never started: answer on the message thread instead of running it there.
  // Never throws: the message may be the very reason it never started, and the observation and
  // the span must end either way.
  private void shed(ChannelHandlerContext ctx, IsoMessage isoMessage, RuntimeException cause,
      String reason, Observation observation, Span span) {

    try {
      log.error(AppLogMessage.message("#Transaction - {}, shedding RRN {}", reason,
          readableRrn(isoMessage)).error(cause));
      ParticipantContext participantContext = new ParticipantContext();
      participantContext.onUpdate(ctx, isoMessage, null, null, observation);
      // only a request has someone waiting for an answer; a reply is dropped
      if (IsoFieldHelper.isMTIRequest(isoMessage.getType())) {
        isoResponseSender.sendResponseWithObservation(
            participantContext, IsoResponseCode.SYSTEM_MALFUNCTION.getCode(), cause);
      } else {
        isoResponseSender.execute(participantContext, new ReplyDecision.Silent(null, cause));
      }
    } catch (RuntimeException failure) {
      log.error(AppLogMessage.message("#Transaction - shedding failed").error(failure));
    } finally {
      observation.stop();
      span.end();
    }
  }

  private static String readableRrn(IsoMessage isoMessage) {
    try {
      return IsoFields.of(isoMessage).rrn();
    } catch (RuntimeException unreadable) {
      return "unreadable";
    }
  }

  private Optional<AbstractTransactionHandler> findTransactionHandler(RequestContext requestContext) {
    return transactionHandlers.stream()
        .filter(handler -> handler.getSelectors().contains(requestContext.getSelector()))
        .findFirst();
  }

}
