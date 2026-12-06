package com.nantaaditya.sotres.participant;

import com.nantaaditya.sotres.model.dto.InboundMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoObservationContext;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import com.solab.iso8583.IsoValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistryAssert;
import com.nantaaditya.sotres.model.constant.ObservationConstant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;

@DisplayName("TransactionResponseParticipant")
@ExtendWith(MockitoExtension.class)
class TransactionResponseParticipantTest {

  private static final InboundMessage REPLY = InboundMessage.registryReply(IsoCategory.SUCCESS);

  @Mock
  private ObservationRegistry observationRegistry;
  @Mock
  private IsoMessageLoggerHelper isoMessageLoggerHelper;
  @Mock
  private IsoResponseSender isoResponseSender;
  @Mock
  private TracerHelper tracerHelper;
  @Mock
  private Tracer tracer;
  @Mock
  private Span span;
  @Mock
  private Tracer.SpanInScope spanInScope;
  @Mock
  private IsoMessage msg;

  private TransactionResponseParticipant participant;

  @BeforeEach
  void setUp() {
    lenient().when(tracerHelper.startSpan(any(), any())).thenReturn(span);
    lenient().when(tracer.withSpan(span)).thenReturn(spanInScope);
    lenient().when(observationRegistry.isNoop()).thenReturn(true);
    lenient().when(tracerHelper.startIsoObservation(any(), any())).thenAnswer(invocation -> {
      ObservationRegistry registry = invocation.getArgument(1);
      Observation observation = Observation.start(ObservationConstant.ISO_MESSAGE.getName(), registry);
      return new IsoObservationContext(observation, span, new HashMap<>(), MDC.getCopyOfContextMap());
    });
    lenient().doAnswer(invocation -> {
      IsoObservationContext ctx = invocation.getArgument(0);
      if (ctx.callerMdc() == null) {
        MDC.clear();
      } else {
        MDC.setContextMap(ctx.callerMdc());
      }
      return null;
    }).when(tracerHelper).restoreCallerMdc(any(IsoObservationContext.class));

    lenient().when(msg.getField(48)).thenReturn(isoValue("PI02QR"));
    lenient().when(msg.getField(3)).thenReturn(isoValue("000000"));
    lenient().when(msg.getField(7)).thenReturn(isoValue("0615103045"));
    lenient().when(msg.getField(11)).thenReturn(isoValue("123456"));
    lenient().when(msg.getField(37)).thenReturn(isoValue("000000000001"));

    // executor runs the completion inline
    participant = new TransactionResponseParticipant(
          observationRegistry, isoMessageLoggerHelper, isoResponseSender, tracerHelper, tracer, Runnable::run);
  }

  @AfterEach
  void tearDown() {
    MDC.clear();
  }

  @SuppressWarnings("unchecked")
  private IsoValue<Object> isoValue(String value) {
    return new IsoValue<>(IsoType.ALPHA, value, value.length());
  }

  @Nested
  @DisplayName("onMessage — MDC hygiene on the calling (event-loop) thread")
  class MdcHygiene {

    @Test
    @DisplayName("restores the calling thread's MDC after a successful completion (happy path)")
    void onMessage_happyPath_restoresCallingThreadMdc() {
      doAnswer(invocation -> {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        MDC.put("requestId", "leaked-request-id");
        return new IsoObservationContext(Observation.NOOP, span, new HashMap<>(), callerMdc);
      }).when(tracerHelper).startIsoObservation(any(), any());

      Map<String, String> mdcBefore = MDC.getCopyOfContextMap();

      participant.complete(msg, REPLY);

      assertThat(MDC.getCopyOfContextMap()).isEqualTo(mdcBefore);
    }

    @Test
    @DisplayName("restores the calling thread's MDC to its pre-call state on rejection")
    void onMessage_executorRejects_restoresCallingThreadMdc() {
      Executor rejectingExecutor = mock(Executor.class);
      doThrow(new RejectedExecutionException("pool saturated"))
          .when(rejectingExecutor).execute(any());
      doAnswer(invocation -> {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        MDC.put("requestId", "leaked-request-id");
        return new IsoObservationContext(Observation.NOOP, span, new HashMap<>(), callerMdc);
      }).when(tracerHelper).startIsoObservation(any(), any());
      TransactionResponseParticipant p = new TransactionResponseParticipant(
          observationRegistry, isoMessageLoggerHelper, isoResponseSender, tracerHelper, tracer, rejectingExecutor);

      Map<String, String> mdcBefore = MDC.getCopyOfContextMap();

      p.complete(msg, REPLY);

      assertThat(MDC.getCopyOfContextMap()).isEqualTo(mdcBefore);
    }
  }

  @Nested
  @DisplayName("onMessage — executor saturated (RejectedExecutionException)")
  class ExecutorSaturated {

    @Test
    @DisplayName("still records the reply it has to drop")
    void onMessage_executorRejects_stillRecordsTheReply() {
      Executor rejectingExecutor = mock(Executor.class);
      doThrow(new RejectedExecutionException("pool saturated"))
          .when(rejectingExecutor).execute(any());
      TransactionResponseParticipant p = new TransactionResponseParticipant(
          observationRegistry, isoMessageLoggerHelper, isoResponseSender, tracerHelper, tracer, rejectingExecutor);

      p.complete(msg, REPLY);

      verify(isoResponseSender).publishIsoEvent(any(), any(), any(), anyString());
    }

    @Test
    @DisplayName("stops the observation, marked as errored, instead of leaving it open")
    void onMessage_executorRejects_stopsObservationAsErrored() {
      TestObservationRegistry testRegistry = TestObservationRegistry.create();
      Executor rejectingExecutor = mock(Executor.class);
      doThrow(new RejectedExecutionException("pool saturated"))
          .when(rejectingExecutor).execute(any());
      TransactionResponseParticipant p = new TransactionResponseParticipant(
          testRegistry, isoMessageLoggerHelper, isoResponseSender, tracerHelper, tracer, rejectingExecutor);

      p.complete(msg, REPLY);

      TestObservationRegistryAssert.assertThat(testRegistry)
          .hasObservationWithNameEqualTo(ObservationConstant.ISO_MESSAGE.getName())
          .that()
          .hasBeenStopped()
          .hasError();
    }
  }

  @Nested
  @DisplayName("onMessage — iso.message observation lifecycle (matches EnhancedIsoClient.send())")
  class ObservationLifecycle {

    @Test
    @DisplayName("a normal completion starts AND stops one iso.message observation")
    void onMessage_completes_stopsIsoMessageObservation() {
      TestObservationRegistry testRegistry = TestObservationRegistry.create();
      TransactionResponseParticipant p = new TransactionResponseParticipant(
          testRegistry, isoMessageLoggerHelper, isoResponseSender, tracerHelper, tracer, Runnable::run);

      p.complete(msg, REPLY);

      // this is the same assertion EnhancedIsoClientTest makes for its own iso.message
      // observation — proves the two classes' observations are wired the same way.
      TestObservationRegistryAssert.assertThat(testRegistry)
          .hasObservationWithNameEqualTo(ObservationConstant.ISO_MESSAGE.getName())
          .that()
          .hasBeenStopped();
    }

    @Test
    @DisplayName("negative: a completion failure still stops the iso.message observation, marked as errored")
    void onMessage_completionThrows_stopsIsoMessageObservationAsErrored() {
      TestObservationRegistry testRegistry = TestObservationRegistry.create();
      TransactionResponseParticipant p = new TransactionResponseParticipant(
          testRegistry, isoMessageLoggerHelper, isoResponseSender, tracerHelper, tracer, Runnable::run);
      doThrow(new RuntimeException("boom")).when(isoResponseSender).publishIsoEvent(any(), any(), any(), anyString());

      p.complete(msg, REPLY);

      // completeResponse's catch(Throwable) tags the observation via ObservationHelper
      // .observeResponse(..., throwable) before stopping it — same error-tagging shape
      // EnhancedIsoClient.send()'s catch branches use after the fix.
      TestObservationRegistryAssert.assertThat(testRegistry)
          .hasObservationWithNameEqualTo(ObservationConstant.ISO_MESSAGE.getName())
          .that()
          .hasBeenStopped()
          .hasError();
    }
  }
}
