package com.nantaaditya.sotres.participant;

import static com.nantaaditya.sotres.participant.ReplyDecisionFixture.message;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * What the gateway answers, or that it stays silent, for each way a transaction message can go.
 * "Silent" means nothing is written back. The cases pin behaviour across the Fase 4 refactor and
 * are not meant to change with it.
 */
@DisplayName("Reply decision table")
class ReplyDecisionTableTest {

  private final ReplyDecisionFixture gateway = new ReplyDecisionFixture();

  @Test
  @DisplayName("B0 an accepted request answered by the host is answered with the host's code")
  void acceptedRequest() {
    gateway.downstreamAnswers("00");

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("00");
  }

  @Test
  @DisplayName("B1 an unlisted reply is silent")
  void unlistedReply() {
    gateway.inbound = InboundMessage.unlistedReply();

    assertThat(gateway.repliesTo(message(0x210))).isEmpty();
  }

  @Test
  @DisplayName("B2 a callback reply is never answered, even when its transaction succeeds")
  void callbackReply() {
    gateway.inbound = InboundMessage.callbackReply(IsoCategory.SUCCESS);
    gateway.downstreamAnswers("00");

    assertThat(gateway.repliesTo(message(0x210))).isEmpty();
  }

  @Test
  @DisplayName("B3 a request while not signed on is answered 91")
  void notSignedOn() {
    gateway.signedOn = false;

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("91");
  }

  @ParameterizedTest(name = "DE{0} = \"{1}\"")
  @CsvSource({"4,ABC", "48,XX", "28,X12345678"})
  @DisplayName("B4 a malformed request is answered 30")
  void malformedRequest(int field, String value) {
    IsoMessage request = message(0x200);
    request.setField(field, IsoType.LLVAR.value(value));

    assertThat(gateway.repliesTo(request)).containsExactly("30");
  }

  @Test
  @DisplayName("B5 a refusal that fails before its answer is written is silent")
  void refusalFailsBeforeAnswer() {
    gateway.signedOn = false;
    doThrow(new IllegalStateException("log failed"))
        .when(gateway.messageLogger).logIsoMessage(any(), eq(IsoMessageLoggerHelper.INCOMING_ISO));

    assertThat(gateway.repliesTo(message(0x200))).isEmpty();
  }

  @Test
  @DisplayName("B6 a refusal that fails after its answer is written is not answered again")
  void refusalFailsAfterAnswer() {
    gateway.signedOn = false;
    gateway.writeFails = true;

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("91");
  }

  @Test
  @DisplayName("B6a a host answer that fails after being written is not answered again")
  void hostAnswerFailsAfterWrite() {
    gateway.writeFails = true;
    gateway.downstreamAnswers("00");

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("00");
  }

  @Test
  @DisplayName("B7 a request the executor rejects is answered 96")
  void executorRejectsRequest() {
    gateway.executor = rejecting();

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("96");
  }

  @Test
  @DisplayName("B7 a reply the executor rejects is silent")
  void executorRejectsReply() {
    gateway.executor = rejecting();
    gateway.inbound = InboundMessage.callbackReply(IsoCategory.SUCCESS);

    assertThat(gateway.repliesTo(message(0x210))).isEmpty();
  }

  @Test
  @DisplayName("B8 a request no handler claims is answered 92")
  void noHandler() {
    gateway.handler.selectors = Set.of("99.99-Z999");

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("92");
  }

  @Test
  @DisplayName("B9 a request that gets no bulkhead permit is answered 96")
  void bulkheadSaturated() {
    gateway.bulkheadPermits = 0;

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("96");
  }

  @Test
  @DisplayName("B10 a handler that throws is silent")
  void handlerThrows() {
    gateway.handler.onProcess = context -> {
      throw new IllegalStateException("boom");
    };

    assertThat(gateway.repliesTo(message(0x200))).isEmpty();
  }

  @Test
  @DisplayName("B11 a host timeout is silent")
  void hostTimeout() {
    when(gateway.downstream.send(any()))
        .thenThrow(new IllegalStateException(new SocketTimeoutException("read timed out")));

    assertThat(gateway.repliesTo(message(0x200))).isEmpty();
  }

  @Test
  @DisplayName("B12 any other host failure is answered 96")
  void hostFailure() {
    when(gateway.downstream.send(any())).thenThrow(new IllegalStateException("refused"));

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("96");
  }

  @Test
  @DisplayName("B13 an empty host response is answered 96")
  void emptyHostResponse() {
    assertThat(gateway.repliesTo(message(0x200))).containsExactly("96");
  }

  @Test
  @DisplayName("B14 a silent issuer code is silent, matched before the mapping")
  void silentCode() {
    gateway.property(ConfigGroup.SILENT_RESPONSE_CODE, "05,68");
    gateway.property(ConfigGroup.RESPONSE_MAPPING, "05:14");
    gateway.downstreamAnswers("05");

    assertThat(gateway.repliesTo(message(0x200))).isEmpty();
  }

  @ParameterizedTest(name = "host code \"{0}\" -> {1}")
  @CsvSource({"'',96", "05,14", "77,77"})
  @DisplayName("B15-B17 blank code 96, mapped code mapped, unmapped code passed through")
  void responseCodes(String hostCode, String answered) {
    gateway.property(ConfigGroup.RESPONSE_MAPPING, "05:14");
    gateway.downstreamAnswers(hostCode);

    assertThat(gateway.repliesTo(message(0x200))).containsExactly(answered);
  }

  @Test
  @DisplayName("B18 a handler that fails on the host response is answered 96")
  void populateResponseThrows() {
    gateway.downstreamAnswers("00");
    gateway.handler.onPopulate = context -> {
      throw new IllegalStateException("boom");
    };

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("96");
  }

  @Test
  @DisplayName("B18 a refused response field is answered 96")
  void refusedResponseField() {
    gateway.downstreamAnswers("00");
    gateway.handler.fields = Map.of(39, "00");

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("96");
  }

  @Test
  @DisplayName("B19 a request the handler has already answered never reaches the host")
  void handlerDeclines() {
    gateway.handler.onProcess =
        context -> gateway.sender.sendResponseWithObservation(context, "61", null);

    assertThat(gateway.repliesTo(message(0x200))).containsExactly("61");
    verify(gateway.downstream, never()).send(any());
  }

  private static Executor rejecting() {
    Executor executor = mock(Executor.class);
    doThrow(new RejectedExecutionException("pool saturated")).when(executor).execute(any());
    return executor;
  }
}
