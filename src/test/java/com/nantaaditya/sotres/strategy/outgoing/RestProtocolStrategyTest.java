package com.nantaaditya.sotres.strategy.outgoing;

import java.util.Map;
import com.nantaaditya.sotres.model.dto.ReplyDecision;
import com.nantaaditya.sotres.helper.IsoFieldWriter;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.client.TransactionClient;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.HeaderConstant;
import com.nantaaditya.sotres.model.constant.OutgoingProtocol;
import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.dto.TransactionException;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.strategy.transaction.AbstractTransactionHandler;
import com.solab.iso8583.IsoMessage;
import io.micrometer.observation.Observation;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.timeout.ReadTimeoutException;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("RestProtocolStrategy")
@ExtendWith(MockitoExtension.class)
class RestProtocolStrategyTest {

  @Mock
  private SystemPropertiesService systemPropertiesService;
  @Mock
  private TransactionClient transactionClient;
  @Mock
  private IsoResponseSender isoResponseSender;
  @Mock
  private TracerHelper tracerHelper;
  @Mock
  private IsoFieldWriter isoFieldWriter;
  @Mock
  private ParticipantContext participantCtx;
  @Mock
  private AbstractTransactionHandler transactionHandler;
  @Mock
  private ChannelHandlerContext channelHandlerContext;
  @Mock
  private IsoMessage isoMessage;
  @Mock
  private Observation observation;
  @Mock
  private ResponseContext responseContext;

  private RestProtocolStrategy strategy;
  private RequestContext requestContext;

  @BeforeEach
  void setUp() {
    strategy = new RestProtocolStrategy(
        systemPropertiesService, transactionClient, isoResponseSender, tracerHelper, isoFieldWriter);

    requestContext = new RequestContext();
    requestContext.setRrn("rrn-001");

    lenient().when(participantCtx.getChannelHandlerContext()).thenReturn(channelHandlerContext);
    lenient().when(participantCtx.getIsoMessage()).thenReturn(isoMessage);
    lenient().when(participantCtx.getObservation()).thenReturn(observation);
    lenient().when(participantCtx.getTransactionHandler()).thenReturn(transactionHandler);
  }

  @Test
  @DisplayName("getProtocol returns REST")
  void getProtocol_returnsRest() {
    assertThat(strategy.getProtocol()).isEqualTo(OutgoingProtocol.REST);
  }

  @Test
  @DisplayName("send delegates to TransactionClient and returns ResponseContext")
  void send_delegatesToTransactionClient_returnsResponseContext() {
    when(transactionClient.send(requestContext)).thenReturn(responseContext);

    ResponseContext result = strategy.send(channelHandlerContext, isoMessage, requestContext);

    assertThat(result).isSameAs(responseContext);
    verify(tracerHelper).setBaggage(HeaderConstant.REQUEST_ID.getHeader(), "rrn-001");
  }

  @Test
  @DisplayName("send wraps TransactionClient error in TransactionException")
  void send_whenTransactionClientErrors_wrapsInTransactionException() {
    when(transactionClient.send(requestContext))
        .thenThrow(new RuntimeException("network error"));

    assertThatThrownBy(() -> strategy.send(channelHandlerContext, isoMessage, requestContext))
        .isInstanceOf(TransactionException.class);
  }

  @Test
  @DisplayName("handleResponse with null ResponseContext sends system malfunction code")
  void handleResponse_withNullResponseContext_sendsMalfunctionCode() {
    when(participantCtx.getResponseContext()).thenReturn(null);

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(participantCtx, "96", null);
    verify(observation, never()).stop();
  }

  @Test
  @DisplayName("handleResponse with valid ResponseContext calls sendResponse with Consumer")
  void handleResponse_withValidResponseContext_callsSendResponseWithConsumer() {
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(),
        any(Consumer.class));
    verify(observation, never()).stop();
  }

  @Test
  @DisplayName("handleResponse sends nothing for an issuer code configured as silent")
  void handleResponse_withSilentIssuerCode_sendsNothing() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn("68,Q1");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("Q1");

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).execute(participantCtx, new ReplyDecision.Silent("Q1", null));
    verifyNoMoreInteractions(isoResponseSender);
    verify(transactionHandler, never()).populateResponse(any());
  }

  @Test
  @DisplayName("handleResponse still answers an issuer code that is not configured as silent")
  void handleResponse_withOtherIssuerCode_stillAnswers() {
    lenient().when(
            systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn("68");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("00");

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("00"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("handleResponse translates an issuer code that is in the mapping")
  void handleResponse_withMappedIssuerCode_sendsMappedCode() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("55:51");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("55");

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("51"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("handleResponse passes an issuer code that is not in the mapping through")
  void handleResponse_withUnmappedIssuerCode_passesItThrough() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(systemPropertiesService.getProperty(ConfigGroup.RESPONSE_MAPPING, "incoming_outgoing_mapping"))
        .thenReturn("55:51");
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn("05");

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("05"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("handleResponse answers 96 when the issuer sent no code")
  void handleResponse_withoutIssuerCode_answersMalfunction() {
    when(systemPropertiesService.getProperty(ConfigGroup.SILENT_RESPONSE_CODE, "silent_codes"))
        .thenReturn(null);
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    when(responseContext.getResponseCode()).thenReturn(null);

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("96"), isNull(),
        any(Consumer.class));
  }

  @Test
  @DisplayName("handleResponse answers a successful transaction whose approval code is shorter than DE38")
  void handleResponse_withShortApprovalCode_answersMappedCode() {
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

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender, never()).sendResponseWithObservation(eq(participantCtx), eq("96"), any());
    assertThat(IsoFields.of(reply).approvalCode()).isEqualTo("000123");
    assertThat(IsoFields.of(reply).responseCode()).isEqualTo("00");
  }

  @Test
  @DisplayName("handleResponse writes the fields the handler asks for into the reply")
  void handleResponse_writesHandlerFields() {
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

    strategy.handleResponse(participantCtx);

    verify(isoFieldWriter).write(reply, fields);
    verify(isoResponseSender, never()).sendResponseWithObservation(eq(participantCtx), eq("96"), any());
  }

  @Test
  @DisplayName("handleResponse answers 96 when a field the handler asked for cannot be written")
  void handleResponse_whenFieldCannotBeWritten_answersMalfunction() {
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

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("96"), any());
  }

  @Test
  @DisplayName("handleResponse when populateResponse throws sends system malfunction code")
  void handleResponse_whenPopulateResponseThrows_sendsMalfunctionCode() {
    when(participantCtx.getResponseContext()).thenReturn(responseContext);
    doThrow(new RuntimeException("populate failed", new IllegalStateException("cause")))
        .when(transactionHandler).populateResponse(participantCtx);

    strategy.handleResponse(participantCtx);

    verify(isoResponseSender).sendResponseWithObservation(eq(participantCtx), eq("96"), any(RuntimeException.class));
    verify(observation, never()).stop();
  }

  @Test
  @DisplayName("handleError with ReadTimeoutException does not send response")
  void handleError_withReadTimeoutException_doesNotSendResponse() {
    TransactionException ex = new TransactionException(ReadTimeoutException.INSTANCE,
        requestContext);

    strategy.handleError(participantCtx, ex);

    verify(isoResponseSender, never()).sendResponse(any(), any(), anyString());
  }

  @Test
  @DisplayName("handleError with a RestClient read timeout (ResourceAccessException) does not send response")
  void handleError_withRestClientReadTimeout_doesNotSendResponse() {
    org.springframework.web.client.ResourceAccessException timeout =
        new org.springframework.web.client.ResourceAccessException("read timed out",
            new java.net.http.HttpTimeoutException("request timed out"));
    TransactionException ex = new TransactionException(timeout, requestContext);

    strategy.handleError(participantCtx, ex);

    verify(isoResponseSender, never()).sendResponse(any(), any(), anyString());
    verify(isoResponseSender, never()).sendResponseWithObservation(any(), anyString(), any());
  }

  @Test
  @DisplayName("handleError with non-timeout TransactionException sends system malfunction code")
  void handleError_withOtherTransactionException_sendsMalfunctionCode() {
    TransactionException ex = new TransactionException(new RuntimeException("other"),
        requestContext);

    strategy.handleError(participantCtx, ex);

    verify(isoResponseSender).sendResponseWithObservation(participantCtx, "96", ex);
  }

  @Test
  @DisplayName("handleError with unknown exception does not send response")
  void handleError_withUnknownException_doesNotSendResponse() {
    strategy.handleError(participantCtx, new IllegalStateException("unknown"));

    verify(isoResponseSender, never()).sendResponse(any(), any(), anyString());
  }
}
