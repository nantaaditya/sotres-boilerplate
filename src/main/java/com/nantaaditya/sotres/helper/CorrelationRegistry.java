package com.nantaaditya.sotres.helper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.constant.ManagerConstant;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.nantaaditya.sotres.properties.embedded.ParticipantPoolConfiguration;
import com.solab.iso8583.IsoMessage;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Matches an outbound ISO8583 request to its inbound reply and classifies how late the reply was.
 * RESPONSE mode blocks on the future from {@link #register}; CALLBACK mode ignores it and
 * {@code InboundClassifier} calls {@link #complete} when the reply arrives.
 *
 * <p>Two Caffeine caches keyed by correlation id:
 * <ul>
 *   <li>{@code inFlights}, TTL {@code flightQueueTimeOut}: holds the future. Expiry completes it
 *       with a {@code TimeoutException}, best effort only, so a RESPONSE-mode caller relies on its
 *       own {@code get(timeout)}.</li>
 *   <li>{@code registered}, TTL {@code messageQueueTimeOut}: the longer grace window. A reply after
 *       {@code inFlights} expired but inside this window is {@link IsoCategory#LATE_RESPONSE},
 *       otherwise {@link IsoCategory#ORPHAN}.</li>
 * </ul>
 *
 * <p>Both caches are TTL-only and never size-capped: a size eviction would drop a live correlation
 * and misclassify its reply. The isoTransaction bulkhead bounds concurrency upstream.
 */
@Log4j2
@Component
public class CorrelationRegistry {

  private final Cache<String, CompletableFuture<IsoMessage>> inFlights;
  private final Cache<String, Boolean> registered;

  /**
   * @param participantConfigurationProperties supplies the {@code transaction} pool timings;
   *     construction fails fast if {@code messageQueueTimeOut < flightQueueTimeOut}
   *     (see {@link ParticipantConfigurationProperties#getPool}).
   * @param meterRegistry backs the {@code correlation.inflight}/{@code correlation.registered}
   *     gauges below — both cache sizes, sampled on read, not push-updated.
   */
  public CorrelationRegistry(ParticipantConfigurationProperties participantConfigurationProperties,
      MeterRegistry meterRegistry, CaffeineCacheHelper caffeineCacheHelper) {
    ParticipantPoolConfiguration pool = participantConfigurationProperties.getPool(ManagerConstant.TRANSACTION);
    this.inFlights = caffeineCacheHelper.createCache(pool.flightQueueTimeOut(), TimeUnit.MILLISECONDS,
        caffeine -> caffeine.removalListener((key, future, cause) -> {
          if (cause == RemovalCause.EXPIRED && future != null && !future.isDone()) {
            future.completeExceptionally(
                new TimeoutException("message [" + key + "] timed out before a response arrived"));
          }
        }));

    this.registered = caffeineCacheHelper.createCache(
        pool.messageQueueTimeOut(),
        TimeUnit.MILLISECONDS,
        UnaryOperator.identity()
    );

    // alert on inflight: near the bulkhead ceiling (BulkheadConfiguration.resolvePermits) it means
    // the bulkhead is saturated; registered also holds the grace window, so it always runs higher
    Gauge.builder("correlation.inflight", inFlights, Cache::estimatedSize)
        .description("Pending ISO8583 correlations awaiting a reply (real-timeout window)")
        .register(meterRegistry);
    Gauge.builder("correlation.registered", registered, Cache::estimatedSize)
        .description("Registered ISO8583 correlations still within the grace window (real-timeout window + late-response grace window)")
        .register(meterRegistry);
  }

  /**
   * Register a pending correlation in both windows. RESPONSE-mode callers block on the
   * returned future; CALLBACK-mode callers ignore it and let the pipeline complete it.
   */
  public CompletableFuture<IsoMessage> register(String correlationId) {
    CompletableFuture<IsoMessage> future = new CompletableFuture<>();
    inFlights.put(correlationId, future);
    registered.put(correlationId, Boolean.TRUE);
    log.info(AppLogMessage.message("#ISO - registering correlation key {}", correlationId));
    return future;
  }

  /**
   * Deliver an inbound response to its waiting future and classify the outcome.
   *
   * <p>Safe to call more than once for the same message: a second call finds the future already
   * removed and reports {@link IsoCategory#ORPHAN}. {@code InboundClassifier} is the only caller.
   *
   * @return {@link IsoCategory#SUCCESS} when the response arrived within the real-timeout
   *         window; {@link IsoCategory#LATE_RESPONSE} when that window had lapsed but the
   *         grace window is still open; {@link IsoCategory#ORPHAN} otherwise.
   */
  public IsoCategory complete(IsoMessage response) {
    String correlationId = IsoFields.of(response).correlationId();
    if (correlationId == null) {
      log.warn(AppLogMessage.message("#ISO - orphan response, no correlation key can be derived"));
      return IsoCategory.ORPHAN;
    }
    CompletableFuture<IsoMessage> future = inFlights.asMap().remove(correlationId);

    if (future != null && future.complete(response)) {
      registered.invalidate(correlationId);
      log.info(AppLogMessage.message("#ISO - completed correlation key {}", correlationId));
      return IsoCategory.SUCCESS;
    }

    // real-timeout window lapsed (pending expired), grace window still open
    if (registered.asMap().remove(correlationId) != null) {
      log.warn(AppLogMessage.message("#ISO - late response for correlation key {}", correlationId));
      return IsoCategory.LATE_RESPONSE;
    }

    // no record of this request (never registered, cancelled, or grace window also lapsed)
    log.warn(AppLogMessage.message("#ISO - orphan response for correlation key {}", correlationId));
    return IsoCategory.ORPHAN;
  }

  /** Abandon a pending correlation in both windows (e.g. the Netty write failed, or a
   *  RESPONSE-mode caller's own wait timed out). */
  public void cancel(String correlationId) {
    CompletableFuture<IsoMessage> future = inFlights.asMap().remove(correlationId);
    registered.invalidate(correlationId);
    if (future != null) {
      future.cancel(false);
    }
    log.warn(AppLogMessage.message("#ISO - cancelled correlation key {}", correlationId));
  }
}
