package com.nantaaditya.sotres.participant;

import com.nantaaditya.sotres.helper.IsoObservationContext;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.ManagerConstant;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.solab.iso8583.IsoMessage;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.Tracer.SpanInScope;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lombok.extern.log4j.Log4j2;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Runs one inbound message from the ISO client's message thread to its end: tracing, the hand-off
 * to {@link #ISO_TRANSACTION_EXECUTOR}, the in-flight bulkhead and the cleanup. Whatever path the
 * message takes, its observation and span end exactly once.
 *
 * <p>{@link #run} is called on the message thread and must never block. The executor's rejection
 * policy MUST stay {@code ABORT} (see
 * {@link com.nantaaditya.sotres.properties.embedded.AsyncConfiguration}); with {@code CALLER_RUNS} a
 * saturated pool would run a whole transaction on the message thread and stall every connection.
 */
@Log4j2
@Component
public class TransactionLifecycle {

  static final String ISO_TRANSACTION_EXECUTOR = "isoTransactionAsyncTaskExecutor";
  static final String ISO_TRANSACTION_BULKHEAD = "isoTransactionBulkhead";

  /** What one message needs done. The lifecycle decides when and on which thread. */
  interface Transaction {

    /**
     * On the message thread. Returns the reply to give right there, or empty to hand the message
     * off. A failure here ends in {@link #notStarted}.
     */
    Optional<Runnable> intake();

    /** On the message thread, once the hand-off succeeded. */
    void accepted();

    /** On the transaction executor, inside the trace scope. */
    void execute(Permit permit) throws InterruptedException;

    /** On the transaction executor, when {@link #execute} threw. */
    void failed(Exception failure);

    /** On the message thread, when the message never got handed off. */
    void notStarted(RuntimeException cause, String reason);
  }

  /** A slot in the in-flight bulkhead; the lifecycle gives it back. */
  @FunctionalInterface
  interface Permit {

    boolean tryAcquire() throws InterruptedException;
  }

  private final ObservationRegistry observationRegistry;
  private final TracerHelper tracerHelper;
  private final Tracer tracer;
  private final Executor isoTransactionExecutor;
  private final Semaphore inFlightBulkhead;
  // wait for a bulkhead permit, up to the transaction's whole life budget (flightQueueTimeOut)
  private final long inFlightAcquireTimeoutMs;

  public TransactionLifecycle(ObservationRegistry observationRegistry, TracerHelper tracerHelper,
      Tracer tracer, @Lazy @Qualifier(ISO_TRANSACTION_EXECUTOR) Executor isoTransactionExecutor,
      @Qualifier(ISO_TRANSACTION_BULKHEAD) Semaphore inFlightBulkhead,
      ParticipantConfigurationProperties participantConfigurationProperties) {
    this.observationRegistry = observationRegistry;
    this.tracerHelper = tracerHelper;
    this.tracer = tracer;
    this.isoTransactionExecutor = isoTransactionExecutor;
    this.inFlightBulkhead = inFlightBulkhead;
    this.inFlightAcquireTimeoutMs = participantConfigurationProperties.getPool(ManagerConstant.TRANSACTION)
        .flightQueueTimeOut();
  }

  /**
   * @param start builds the transaction around the message's observation; it must only store what
   *     it is given, so that every failure is raised by a step the lifecycle guards
   */
  void run(IsoMessage isoMessage, Function<Observation, Transaction> start) {
    // start observation + manual span on the ISO client's message thread
    IsoObservationContext isoContext = tracerHelper.startIsoObservation(isoMessage, observationRegistry);
    Observation observation = isoContext.observation();
    Span span = isoContext.span();
    Map<String, String> mdc = isoContext.mdc();
    Transaction transaction = start.apply(observation);
    // once true, someone else ends the observation and the span and may already have answered
    boolean handedOver = false;

    try (SpanInScope _ = tracer.withSpan(span)) {
      Optional<Runnable> immediateReply = transaction.intake();
      if (immediateReply.isPresent()) {
        handedOver = true;
        replyNow(immediateReply.get(), observation, span);
        return;
      }

      isoTransactionExecutor.execute(() -> work(transaction, observation, span, mdc));
      handedOver = true;

      // inside the span scope: after the finally block the trace ids are gone from MDC
      transaction.accepted();
    } catch (RejectedExecutionException rejected) {
      shed(transaction, rejected, "executor saturated", observation, span);
    } catch (RuntimeException failure) {
      if (handedOver) {
        log.error(AppLogMessage.message("#Transaction - failed after the message was handed over").error(failure));
      } else {
        shed(transaction, failure, "unexpected failure before hand-off", observation, span);
      }
    } finally {
      tracerHelper.restoreCallerMdc(isoContext);
    }
  }

  private void replyNow(Runnable reply, Observation observation, Span span) {
    try {
      reply.run();
    } finally {
      end(observation, span);
    }
  }

  private void work(Transaction transaction, Observation observation, Span span,
      Map<String, String> mdc) {
    BulkheadPermit permit = new BulkheadPermit();

    // must come before the scopes open: setContextMap replaces the map and would drop the
    // traceId/spanId that opening them puts into MDC
    MDC.setContextMap(mdc);
    try (SpanInScope _ = tracer.withSpan(span);
        Observation.Scope _ = observation.openScope()) {
      transaction.execute(permit);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      transaction.failed(exception);
    } catch (Exception exception) {
      transaction.failed(exception);
    } finally {
      permit.release();
      end(observation, span);
      MDC.clear();
    }
  }

  // Never throws: the message may be the very reason it never started, and the observation and the
  // span must end either way.
  private void shed(Transaction transaction, RuntimeException cause, String reason,
      Observation observation, Span span) {
    try {
      transaction.notStarted(cause, reason);
    } catch (RuntimeException failure) {
      log.error(AppLogMessage.message("#Transaction - shedding failed").error(failure));
    } finally {
      end(observation, span);
    }
  }

  private static void end(Observation observation, Span span) {
    observation.stop();
    span.end();
  }

  private final class BulkheadPermit implements Permit {

    private boolean held;

    @Override
    public boolean tryAcquire() throws InterruptedException {
      held = inFlightBulkhead.tryAcquire(inFlightAcquireTimeoutMs, TimeUnit.MILLISECONDS);
      return held;
    }

    private void release() {
      if (held) {
        inFlightBulkhead.release();
      }
    }
  }
}
