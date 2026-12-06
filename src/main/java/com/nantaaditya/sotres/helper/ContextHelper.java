package com.nantaaditya.sotres.helper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.nantaaditya.sotres.model.dto.ContextDTO;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Tracks the in-flight {@link ContextDTO} (and any additional error detail) per HTTP request, keyed
 * by request id. {@link #cleanUp} removes entries at the end of every request; the caches'
 * write-expiry TTL (under {@code apps.cache.configurations}) is only a backstop, and
 * {@link #logIfLeaked} warns when it, rather than {@link #cleanUp}, reclaims an entry.
 */
@Log4j2
@Component
public class ContextHelper {

  static final String CONTEXT_CACHE = "context";
  static final String ADDITIONAL_CONTEXT_CACHE = "additionalContext";

  private final Cache<String, ContextDTO> contexts;
  private final Cache<String, String> additionalContexts;

  public ContextHelper(CaffeineCacheHelper caffeineCacheHelper) {
    this.contexts = caffeineCacheHelper.createCache(
        CONTEXT_CACHE,
        caffeine -> caffeine
            .removalListener((String requestId, ContextDTO value, RemovalCause cause) -> logIfLeaked(CONTEXT_CACHE, requestId, cause))
    );
    this.additionalContexts = caffeineCacheHelper.createCache(
        ADDITIONAL_CONTEXT_CACHE,
        caffeine -> caffeine
            .removalListener((String requestId, String value, RemovalCause cause) -> logIfLeaked(ADDITIONAL_CONTEXT_CACHE, requestId, cause))
    );
  }

  public void put(ContextDTO contextDTO) {
    try {
      Optional.ofNullable(contextDTO)
        .ifPresent(ctx -> contexts.put(ctx.getRequestId(), ctx));
    } catch (Exception ex) {
      log.error(AppLogMessage.message("#Context - failed to save {}", contextDTO.getRequestId()).error(ex));
    }
  }

  public void update(String requestId, UnaryOperator<ContextDTO> contextFunction) {
    ContextDTO contextDTO = get(requestId);
    if (contextDTO != null) {
      contextDTO = contextFunction.apply(contextDTO);
      put(contextDTO);
    }
  }

  public void put(String requestId, String additionalData) {
    try {
      additionalContexts.put(requestId, additionalData);
    } catch (Exception ex) {
      log.error(AppLogMessage.message("#Context - failed to update {}", requestId).error(ex));
    }
  }

  public List<ContextDTO> list() {
    return contexts.asMap().values().stream().toList();
  }

  public ContextDTO get(String requestId) {
    try {
      return contexts.getIfPresent(requestId);
    } catch (Exception ex) {
      log.error(AppLogMessage.message("#MDC - failed to get {}", requestId).error(ex));
      return null;
    }
  }

  public byte[] getAdditionalData(String requestId) {
    String json = additionalContexts.getIfPresent(requestId);
    return Optional.ofNullable(json)
        .map(result -> result.getBytes(StandardCharsets.UTF_8))
        .orElse(null);
  }

  /**
   * Removes this request's entries. Deliberately leaves MDC alone: {@code HeaderFilter} owns it and
   * clears it after the filter chain, and this runs earlier (from {@code afterCompletion}), so
   * clearing here would wipe the trace ids before Logbook logs the response.
   */
  public void cleanUp(String requestId) {
    contexts.invalidate(requestId);
    additionalContexts.invalidate(requestId);
  }

  public int size() {
    return contexts.asMap().size();
  }

  /**
   * {@code RemovalCause.EXPIRED} on either cache means an entry outlived its TTL without
   * {@link #cleanUp} ever running for it — i.e. some request path never reached
   * {@code EventLogInterceptor.afterCompletion}, so this is a leak, not routine turnover.
   * {@code EXPLICIT} (a normal {@code cleanUp}/{@code invalidate} call) and every other cause are
   * silent.
   */
  void logIfLeaked(String cacheName, String requestId, RemovalCause cause) {
    if (cause == RemovalCause.EXPIRED) {
      log.warn(AppLogMessage.message(
          "#Context - {} cache entry for requestId {} expired without cleanUp — likely leak "
              + "(a request path that never reached EventLogInterceptor.afterCompletion)",
          cacheName, requestId));
    }
  }
}
