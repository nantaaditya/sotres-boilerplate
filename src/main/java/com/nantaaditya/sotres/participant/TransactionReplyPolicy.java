package com.nantaaditya.sotres.participant;

import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoFieldHelper;
import com.nantaaditya.sotres.helper.IsoFieldWriter;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.dto.HostResult;
import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.ReplyDecision;
import com.nantaaditya.sotres.model.dto.TransactionException;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import io.netty.handler.timeout.ReadTimeoutException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Decides what the acquirer is told about a transaction message, from intake to the host's answer,
 * whatever protocol carries it.
 *
 * <p>When sending fails ({@link #fail}):
 * <ul>
 *   <li><b>timeout</b> (connect/read) — <b>no ISO reply is sent.</b> The host may have processed
 *       the request, so the acquirer/switch must drive the reversal rather than the gateway
 *       guessing a decline.</li>
 *   <li><b>other {@link TransactionException}</b> — reply with DE39 = {@code 96}
 *       ({@link IsoResponseCode#SYSTEM_MALFUNCTION}).</li>
 *   <li><b>anything else</b> — logged, no ISO reply.</li>
 * </ul>
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class TransactionReplyPolicy {

  private final SystemPropertiesService systemPropertiesService;
  private final IsoResponseSender isoResponseSender;
  private final IsoFieldWriter isoFieldWriter;
  private final HealthCheckHelper healthCheckHelper;

  /**
   * Why a message must be refused before any work, if it must. Only requests are refused: replies
   * still pass, what we sent may already have been processed.
   */
  public Optional<IsoResponseCode> refusalFor(IsoMessage isoMessage) {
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

  public void refuse(ParticipantContext ctx, IsoResponseCode code) {
    isoResponseSender.sendResponseWithObservation(ctx, code.getCode(), null);
  }

  /** Nothing is registered for this message. A response is never answered. */
  public void unroutable(ParticipantContext ctx) {
    String code = IsoResponseCode.UNABLE_TO_ROUTE_TRANSACTION.getCode();
    if (IsoFieldHelper.isMTIResponse(ctx.getIsoMessage().getType())) {
      isoResponseSender.execute(ctx, new ReplyDecision.Silent(code, null));
      return;
    }
    isoResponseSender.sendResponseWithObservation(ctx, code, null);
  }

  /** No capacity to run the transaction. */
  public void saturated(ParticipantContext ctx) {
    isoResponseSender.sendResponseWithObservation(ctx, IsoResponseCode.SYSTEM_MALFUNCTION.getCode(), null);
  }

  /** The transaction never started. Only a request has someone waiting for an answer. */
  public void notStarted(ParticipantContext ctx, Throwable cause) {
    if (IsoFieldHelper.isMTIRequest(ctx.getIsoMessage().getType())) {
      isoResponseSender.sendResponseWithObservation(ctx, IsoResponseCode.SYSTEM_MALFUNCTION.getCode(), cause);
      return;
    }
    isoResponseSender.execute(ctx, new ReplyDecision.Silent(null, cause));
  }

  /** The host answered: map its result onto the 0210, or stay silent. */
  public void answer(ParticipantContext ctx) {
    HostResult result = ctx.getResponseContext();
    log.debug(AppLogMessage.message("#Transaction - response from external, code {}",
        result == null ? null : result.getResponseCode()));

    try {
      if (result == null) {
        log.error(AppLogMessage.message("#Transaction - no response from host"));
        isoResponseSender.sendResponseWithObservation(ctx, IsoResponseCode.SYSTEM_MALFUNCTION.getCode(), null);
      } else if (isSilentResponseCode(result.getResponseCode())) {
        // decided on the issuer's own code, before mapping: the acquirer is left to reverse
        log.warn(AppLogMessage.message("#Transaction - response code {} is configured as silent, no ISO response sent for RRN {}",
            result.getResponseCode(), IsoFields.of(ctx.getIsoMessage()).rrn()));
        isoResponseSender.execute(ctx, new ReplyDecision.Silent(result.getResponseCode(), null));
      } else {
        // override response before sending ISO message when necessary
        ctx.getTransactionHandler().populateResponse(ctx);
        String responseCode = result.getResponseCode();
        String mappedResponseCode = mappingResponseCode(responseCode);
        log.info(AppLogMessage.message("#Transaction - response code from host: {} to internal response code: {}", responseCode, mappedResponseCode));

        Map<Integer, String> fields = ctx.getTransactionHandler().responseFields(ctx);

        isoResponseSender.sendResponseWithObservation(ctx, mappedResponseCode, null, msg -> {
          IsoFieldHelper.setApprovalCode(msg, result.getApprovalCode());
          msg.setField(39, IsoType.ALPHA.value(mappedResponseCode, 2));
          isoFieldWriter.write(msg, fields);
        });
      }

    } catch (Exception e) {
      log.error(AppLogMessage.message("#Transaction - failed write and flush transaction").error(e));
      String responseCode = IsoResponseCode.SYSTEM_MALFUNCTION.getCode();
      isoResponseSender.sendResponseWithObservation(ctx, responseCode, e);
    }
  }

  /** The transaction failed before there was a host result. */
  public void fail(ParticipantContext ctx, Throwable throwable) {
    log.error(AppLogMessage.message("#Transaction - got exception").error(throwable));

    if (!(throwable instanceof TransactionException e)) {
      // unknown error: no ISO response, the acquirer/switch drives the reversal
      log.error(AppLogMessage.message("#Transaction - skipping unknown exception").error(throwable));
      isoResponseSender.execute(ctx, new ReplyDecision.Silent(null, null));
      return;
    }

    if (isTimeout(e.getOriginalError())) {
      // no ISO response on timeout: the downstream may have processed the request, so the acquirer must reverse rather than us guessing a decline
      log.error(AppLogMessage.message(
          "#Transaction - timeout for RRN {}, no ISO response sent (acquirer reverses)",
          IsoFields.of(ctx.getIsoMessage()).rrn()).error(throwable));
      isoResponseSender.execute(ctx, new ReplyDecision.Silent(null, null));
      return;
    }

    isoResponseSender.sendResponseWithObservation(ctx, IsoResponseCode.SYSTEM_MALFUNCTION.getCode(), e);
  }

  /**
   * Walks the cause chain: a {@code RestClient} timeout surfaces as {@code ResourceAccessException}
   * wrapping {@link HttpTimeoutException} / {@link SocketTimeoutException}, not the bare Netty
   * {@link ReadTimeoutException} the reactive stack used to raise.
   */
  private static boolean isTimeout(Throwable throwable) {
    for (Throwable t = throwable; t != null && t != t.getCause(); t = t.getCause()) {
      if (t instanceof ReadTimeoutException
          || t instanceof TimeoutException
          || t instanceof HttpTimeoutException
          || t instanceof SocketTimeoutException) {
        return true;
      }
    }
    return false;
  }

  private boolean isSilentResponseCode(String responseCode) {
    return ConfigGroup.getList(systemPropertiesService, ConfigGroup.SILENT_RESPONSE_CODE)
        .contains(responseCode);
  }

  private String mappingResponseCode(String responseCode) {
    if (responseCode == null || responseCode.isBlank()) {
      return IsoResponseCode.SYSTEM_MALFUNCTION.getCode();
    }
    Map<String, String> responseCodeMapping = ConfigGroup.getMap(systemPropertiesService, ConfigGroup.RESPONSE_MAPPING);
    return responseCodeMapping == null ? responseCode : responseCodeMapping.getOrDefault(responseCode, responseCode);
  }
}
