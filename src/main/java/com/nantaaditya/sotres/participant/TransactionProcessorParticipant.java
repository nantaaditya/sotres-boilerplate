package com.nantaaditya.sotres.participant;

import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.ObservationHelper;
import com.nantaaditya.sotres.helper.RequestContextHelper;
import com.nantaaditya.sotres.model.constant.InboundKind;
import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.strategy.outgoing.SenderProtocolStrategy;
import com.nantaaditya.sotres.strategy.transaction.AbstractTransactionHandler;
import com.solab.iso8583.IsoMessage;
import io.micrometer.observation.Observation;
import io.netty.channel.ChannelHandlerContext;
import jakarta.validation.constraints.NotNull;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * What happens to one inbound transaction message: refused or dropped at intake, or routed to its
 * handler and sent to the host. {@link TransactionLifecycle} decides when and on which thread each
 * step runs; {@link TransactionReplyPolicy} decides what the acquirer is told.
 */
@Log4j2
@Component
public class TransactionProcessorParticipant {

  private final SystemPropertiesService systemPropertiesService;
  private final SenderProtocolStrategy senderProtocolStrategy;
  private final List<AbstractTransactionHandler> transactionHandlers;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoResponseSender isoResponseSender;
  private final TransactionReplyPolicy replyPolicy;
  private final TransactionLifecycle lifecycle;

  public TransactionProcessorParticipant(SystemPropertiesService systemPropertiesService,
      List<AbstractTransactionHandler> transactionHandlers,
      IsoMessageLoggerHelper isoMessageLoggerHelper, IsoResponseSender isoResponseSender,
      List<SenderProtocolStrategy> senderProtocolStrategies,
      IsoMessageProperties isoMessageProperties,
      TransactionReplyPolicy replyPolicy, TransactionLifecycle lifecycle) {

    rejectDuplicateSelectors(transactionHandlers);

    this.systemPropertiesService = systemPropertiesService;
    this.transactionHandlers = transactionHandlers;
    this.isoMessageLoggerHelper = isoMessageLoggerHelper;
    this.isoResponseSender = isoResponseSender;
    this.replyPolicy = replyPolicy;
    this.lifecycle = lifecycle;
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

  /** Runs on the ISO client's message thread and never blocks it. */
  public void process(@NotNull ChannelHandlerContext ctx, @NotNull IsoMessage isoMessage,
      @NotNull InboundMessage inbound) {
    lifecycle.run(isoMessage,
        observation -> new IsoTransaction(ctx, isoMessage, inbound, observation));
  }

  private final class IsoTransaction implements TransactionLifecycle.Transaction {

    private final ChannelHandlerContext ctx;
    private final IsoMessage isoMessage;
    private final InboundMessage inbound;
    private final Observation observation;
    private final ParticipantContext participantContext = new ParticipantContext();

    private IsoTransaction(ChannelHandlerContext ctx, IsoMessage isoMessage,
        InboundMessage inbound, Observation observation) {
      this.ctx = ctx;
      this.isoMessage = isoMessage;
      this.inbound = inbound;
      this.observation = observation;
    }

    @Override
    public Optional<Runnable> intake() {
      if (InboundKind.UNLISTED_REPLY == inbound.kind()) {
        return Optional.of(this::dropUnlistedReply);
      }

      Optional<IsoResponseCode> refusal = replyPolicy.refusalFor(isoMessage);
      if (refusal.isPresent()) {
        return Optional.of(() -> refuse(refusal.get()));
      }

      IsoFields fields = IsoFields.of(isoMessage);
      ObservationHelper.createTransactionContext(observation, fields.rrn(), fields.isoFeature());
      isoResponseSender.publishIsoEvent(observation, isoMessage, IsoResponseSender.ISO_REQUEST_EVENT, IsoMessageLoggerHelper.INCOMING_ISO);
      return Optional.empty();
    }

    @Override
    public void accepted() {
      log.info(AppLogMessage.message("#Transaction - message with RRN {} received",
          IsoFields.of(isoMessage).rrn()));
    }

    // a response is never answered: the code only marks the log and the observation
    private void dropUnlistedReply() {
      IsoFields fields = IsoFields.of(isoMessage);
      log.error(AppLogMessage.message("#Transaction - unregistered reply {} with RRN {} dropped [{}]",
          fields.selector(), fields.rrn(), IsoResponseCode.UNABLE_TO_ROUTE_TRANSACTION.getCode()));
      isoMessageLoggerHelper.logIsoMessage(isoMessage, IsoMessageLoggerHelper.INCOMING_ISO);
      ObservationHelper.createTransactionContext(observation, fields.rrn(), fields.isoFeature());
      participantContext.onUpdate(ctx, isoMessage, null, null, observation);
      replyPolicy.unroutable(participantContext);
    }

    private void refuse(IsoResponseCode code) {
      log.warn(AppLogMessage.message("#Transaction - refusing RRN {} with {}",
          IsoFields.of(isoMessage).rrn(), code));
      isoMessageLoggerHelper.logIsoMessage(isoMessage, IsoMessageLoggerHelper.INCOMING_ISO);
      participantContext.onUpdate(ctx, isoMessage, null, null, observation);
      replyPolicy.refuse(participantContext, code);
    }

    @Override
    public void execute(TransactionLifecycle.Permit permit) throws InterruptedException {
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
        replyPolicy.unroutable(participantContext);
        return;
      }

      AbstractTransactionHandler handler = maybeHandler.get();
      participantContext.onUpdate(ctx, isoMessage, handler, requestContext, observation);

      if (!permit.tryAcquire()) {
        log.error(AppLogMessage.message("#Transaction - in-flight bulkhead saturated, shedding RRN {}", requestContext.getRrn()));
        replyPolicy.saturated(participantContext);
        return;
      }

      handler.execute(participantContext);                                      // blocking validate + process
      if (participantContext.isAnswered()) {
        // the handler declined: sending it on would let the host process a refused transaction
        log.warn(AppLogMessage.message("#Transaction - answered by the handler, RRN {} is not sent to the host", requestContext.getRrn()));
        return;
      }
      ResponseContext responseContext = senderProtocolStrategy.send(            // blocking downstream call
          participantContext.getChannelHandlerContext(),
          participantContext.getIsoMessage(),
          participantContext.getRequestContext()
      );
      participantContext.onResponse(responseContext);
      replyPolicy.answer(participantContext);                                   // writes ISO response
    }

    @Override
    public void failed(Exception failure) {
      // a failure before there is a request context is not something the reply policy records
      if (participantContext.getRequestContext() == null) {
        ObservationHelper.observeResponse(observation, null, failure);
      }
      replyPolicy.fail(participantContext, failure);
    }

    @Override
    public void notStarted(RuntimeException cause, String reason) {
      log.error(AppLogMessage.message("#Transaction - {}, shedding RRN {}", reason,
          readableRrn()).error(cause));
      participantContext.onUpdate(ctx, isoMessage, null, null, observation);
      replyPolicy.notStarted(participantContext, cause);
    }

    // the message may be the very reason the transaction never started
    private String readableRrn() {
      try {
        return IsoFields.of(isoMessage).rrn();
      } catch (RuntimeException unreadable) {
        return "unreadable";
      }
    }

    private Optional<AbstractTransactionHandler> findTransactionHandler(RequestContext requestContext) {
      return transactionHandlers.stream()
          .filter(candidate -> candidate.getSelectors().contains(requestContext.getSelector()))
          .findFirst();
    }
  }
}
