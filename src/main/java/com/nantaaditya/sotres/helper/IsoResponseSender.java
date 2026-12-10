package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.ReplyDecision;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.model.logger.JsonLogIsoMessage;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import com.solab.iso8583.IsoValue;
import io.micrometer.observation.Observation;
import io.netty.channel.ChannelHandlerContext;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Log4j2
@Component
@RequiredArgsConstructor
public class IsoResponseSender {

  public static final String ISO_REQUEST_EVENT = "iso_request";
  public static final String ISO_RESPONSE_EVENT = "iso_response";

  private final MessageFactoryHelper messageFactoryHelper;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final ObjectMapper objectMapper;

  public void sendResponse(ChannelHandlerContext context, IsoMessage request, String responseCode) {
    IsoMessage response = createResponse(request);
    setResponseCode(response, responseCode);
    isoMessageLoggerHelper.logIsoMessage(response, IsoMessageLoggerHelper.OUTGOING_ISO);
    writeReply(context, response);
  }

  public void sendResponseWithObservation(ParticipantContext context, String responseCode, Throwable throwable,
      Consumer<IsoMessage> responseConsumer) {
    execute(context, new ReplyDecision.Answer(responseCode, throwable, responseConsumer));
  }

  /**
   * The one place a decision about a message becomes a write. At most one reply is written per
   * context: whatever is decided after a write was attempted is only logged.
   */
  public void execute(ParticipantContext context, ReplyDecision decision) {
    if (context.isAnswered()) {
      log.warn(AppLogMessage.message("#Transaction - already answered, nothing more is written")
          .error(decision.cause()));
      if (decision.cause() != null) {
        context.getObservation().error(decision.cause());
      }
      return;
    }

    switch (decision) {
      case ReplyDecision.Silent silent ->
          ObservationHelper.observeResponse(context.getObservation(), silent.observedCode(), silent.cause());
      case ReplyDecision.Answer answer -> write(context, answer);
    }
  }

  private void write(ParticipantContext context, ReplyDecision.Answer answer) {
    RequestContext requestContext = context.getRequestContext();
    // the message type alone decides for a reply: the request context may not have been built
    if (IsoFieldHelper.isMTIResponse(context.getIsoMessage().getType())
        || (requestContext != null && requestContext.isCallbackResponse())) {
      // this inbound message was already a reply to something we sent via EnhancedIsoClient
      // (CALLBACK mode) — there is no one on the switch side waiting for a reply-to-a-reply.
      log.debug(AppLogMessage.message("#Transaction - callback-mode response, skipping ISO reply"));
      ObservationHelper.observeResponse(context.getObservation(), answer.code(), answer.cause());
      return;
    }

    IsoMessage response = createResponse(context.getIsoMessage());
    answer.writer().accept(response);

    publishIsoEvent(context.getObservation(), response, ISO_RESPONSE_EVENT, IsoMessageLoggerHelper.OUTGOING_ISO);
    isoMessageLoggerHelper.logIsoMessage(response, IsoMessageLoggerHelper.OUTGOING_ISO);

    context.markAnswered();
    writeReply(context.getChannelHandlerContext(), response);

    ObservationHelper.observeResponse(context.getObservation(), answer.code(), answer.cause());
  }

  public void sendResponseWithObservation(ParticipantContext context, String responseCode, Throwable throwable) {
    sendResponseWithObservation(context, responseCode, throwable, isoMessage -> {
      setResponseCode(isoMessage, responseCode);
    });
  }

  public IsoMessage createResponse(IsoMessage request) {
    return messageFactoryHelper.getDefaultMessageFactory().createResponse(request);
  }

  public void publishIsoEvent(Observation observation, IsoMessage isoMessage, String event, String direction) {
    try {
      JsonLogIsoMessage jsonLogIsoMessage = isoMessageLoggerHelper.toLogMessage(isoMessage, direction);
      String isoRequest = objectMapper.writeValueAsString(jsonLogIsoMessage);
      ObservationHelper.publishEvent(observation, event, isoRequest);
    } catch (JacksonException e) {
      log.error(AppLogMessage.message("#IsoField - failed to log iso message").error(e));
    }
  }

  // the write completes later on the event loop: without the listener a lost reply leaves no trace
  private void writeReply(ChannelHandlerContext channel, IsoMessage response) {
    channel.writeAndFlush(response).addListener(future -> {
      if (!future.isSuccess()) {
        IsoFields fields = IsoFields.of(response);
        log.error(AppLogMessage.message(
            "#IsoResponse - reply was not written, MTI {}, STAN {}, RRN {}, response code {}",
            Integer.toHexString(response.getType()), fields.stan(), fields.rrn(), fields.responseCode())
            .error(future.cause()));
      }
    });
  }

  private void setResponseCode(IsoMessage isoMessage, String responseCode) {
    isoMessage.setField(39, new IsoValue<>(IsoType.ALPHA, responseCode, 2));
  }
}
