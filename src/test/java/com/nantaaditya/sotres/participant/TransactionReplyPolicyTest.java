package com.nantaaditya.sotres.participant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoFieldWriter;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.ReplyDecision;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.dto.TransactionException;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.strategy.transaction.AbstractTransactionHandler;
import com.solab.iso8583.IsoMessage;
import io.micrometer.observation.Observation;
import io.netty.handler.timeout.ReadTimeoutException;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("TransactionReplyPolicy")
@ExtendWith(MockitoExtension.class)
class TransactionReplyPolicyTest {

  @Mock
  private SystemPropertiesService systemPropertiesService;
  @Mock
  private IsoResponseSender isoResponseSender;
  @Mock
  private IsoFieldWriter isoFieldWriter;
  @Mock
  private HealthCheckHelper healthCheckHelper;
  @Mock
  private ParticipantContext participantCtx;
  @Mock
  private AbstractTransactionHandler transactionHandler;
  @Mock
  private IsoMessage isoMessage;
  @Mock
  private Observation observation;
  @Mock
  private ResponseContext responseContext;

  private TransactionReplyPolicy policy;
  private RequestContext requestContext;

  @BeforeEach
  void setUp() {
    policy = new TransactionReplyPolicy(
        systemPropertiesService, isoResponseSender, isoFieldWriter, healthCheckHelper);

    requestContext = new RequestContext();
    requestContext.setRrn("rrn-001");

    lenient().when(participantCtx.getIsoMessage()).thenReturn(isoMessage);
    lenient().when(participantCtx.getObservation()).thenReturn(observation);
    lenient().when(participantCtx.getTransactionHandler()).thenReturn(transactionHandler);
  }

  @Test
  @DisplayName("answer with null ResponseContext sends system malfunction code")
  void answer_withNullResponseContext_sendsMalfunctionCode() {
    when(participantCtx.getResponseContext()).thenReturn(null);

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(participantCtx, "96", null);
    verify(observation, never()).stop();
  }

  @Test
  @DisplayName("answer with valid ResponseContext calls sendResponse with Consumer")
  void answer_withValidResponseContext_callsSendResponseWithConsumer() {
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(),
        any(Consumer.class));
    verify(observation, never()).stop();
  }

  @Test
  @DisplayName("answer sends nothing for an issuer code configured as silent")
  void answer_withSilentIssuerCode_sendsNothing() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn("68,Q1");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("Q1");

    policy.answer(participantCtx);

    verify(isoResponseSender).execute(participantCtx, new ReplyDecision.Silent("Q1", null));
    verifyNoMoreInteractions(isoResponseSender);
    verify(transactionHandler, never()).populateResponse(any());
  }

  @Test
  @DisplayName("answer still answers an issuer code that is not configured as silent")
  void answer_withOtherIssuerCode_stillAnswers() {
    lenient().when(
            systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn("68");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("answer translates an issuer code that is in the mapping")
  void answer_withMappedIssuerCode_sendsMappedCode() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("55:51");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("55");

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("51"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("answer passes an issuer code that is not in the mapping through")
  void answer_withUnmappedIssuerCode_passesItThrough() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("55:51");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("05");

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("05"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("answer answers 96 when the issuer sent no code")
  void answer_withoutIssuerCode_answersMalfunction() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn(null);

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("96"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("answer answers a successful transaction whose approval code is shorter than DE38")
  void answer_withShortApprovalCode_answersMappedCode() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("00:00");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");
    when(responseContext.getApprovalCode()).thenReturn("123");
    IsoMessage reply = new IsoMessage();
    doAnswer(invocation -> {
      Consumer<IsoMessage> populate = invocation.getArgument(3);
      populate.accept(reply);
      return null;
    }).when(isoResponseSender)
        .sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(), any());

    policy.answer(participantCtx);

    verify(isoResponseSender, never()).sendResponseWithObservation(eq(participantCtx), eq("96"), any());
    assertThat(IsoFields.of(reply).approvalCode()).isEqualTo("000123");
    assertThat(IsoFields.of(reply).responseCode()).isEqualTo("00");
  }

  @Test
  @DisplayName("answer writes the fields the handler asks for into the reply")
  void answer_writesHandlerFields() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("00:00");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");
    Map<Integer, String> fields = Map.of(102, "REF123456");
    when(transactionHandler.responseFields(participantCtx)).thenReturn(fields);
    IsoMessage reply = new IsoMessage();
    doAnswer(invocation -> {
      Consumer<IsoMessage> populate = invocation.getArgument(3);
      populate.accept(reply);
      return null;
    }).when(isoResponseSender)
        .sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(), any());

    policy.answer(participantCtx);

    verify(isoFieldWriter).write(reply, fields);
    verify(isoResponseSender, never()).sendResponseWithObservation(eq(participantCtx), eq("96"), any());
  }

  @Test
  @DisplayName("answer answers 96 when a field the handler asked for cannot be written")
  void answer_whenFieldCannotBeWritten_answersMalfunction() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("00:00");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");
    when(transactionHandler.responseFields(participantCtx)).thenReturn(Map.of(54, "1"));
    doThrow(new IllegalArgumentException("DE54 is not defined")).when(isoFieldWriter).write(any(), any());
    doAnswer(invocation -> {
      Consumer<IsoMessage> populate = invocation.getArgument(3);
      populate.accept(new IsoMessage());
      return null;
    }).when(isoResponseSender)
        .sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(), any());

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("96"), any());
  }

  @Test
  @DisplayName("answer when populateResponse throws sends system malfunction code")
  void answer_whenPopulateResponseThrows_sendsMalfunctionCode() {
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    doThrow(new RuntimeException("populate failed", new IllegalStateException("cause")))
        .when(transactionHandler).populateResponse(participantCtx);

    policy.answer(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("96"), any(RuntimeException.class));
    verify(observation, never()).stop();
  }

  @Test
  @DisplayName("fail with ReadTimeoutException does not send response")
  void fail_withReadTimeoutException_doesNotSendResponse() {
    TransactionException ex = new TransactionException(ReadTimeoutException.INSTANCE,
        requestContext);

    policy.fail(participantCtx, ex);

    verify(isoResponseSender, never()).sendResponse(any(), any(), anyString());
  }

  @Test
  @DisplayName("fail with a RestClient read timeout (ResourceAccessException) does not send response")
  void fail_withRestClientReadTimeout_doesNotSendResponse() {
    org.springframework.web.client.ResourceAccessException timeout =
        new org.springframework.web.client.ResourceAccessException("read timed out",
            new java.net.http.HttpTimeoutException("request timed out"));
    TransactionException ex = new TransactionException(timeout, requestContext);

    policy.fail(participantCtx, ex);

    verify(isoResponseSender, never()).sendResponse(any(), any(), anyString());
    verify(isoResponseSender, never()).sendResponseWithObservation(any(), anyString(), any());
  }

  @Test
  @DisplayName("fail with non-timeout TransactionException sends system malfunction code")
  void fail_withOtherTransactionException_sendsMalfunctionCode() {
    TransactionException ex = new TransactionException(new RuntimeException("other"),
        requestContext);

    policy.fail(participantCtx, ex);

    verify(isoResponseSender).sendResponseWithObservation(participantCtx, "96", ex);
  }

  @Test
  @DisplayName("fail with unknown exception does not send response")
  void fail_withUnknownException_doesNotSendResponse() {
    policy.fail(participantCtx, new IllegalStateException("unknown"));

    verify(isoResponseSender, never()).sendResponse(any(), any(), anyString());
  }
}
