package com.nantaaditya.sotres.listener;

import static org.mockito.Mockito.when;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import tools.jackson.databind.ObjectMapper;
import com.nantaaditya.sotres.support.LogCapture;
import com.google.gson.Gson;
import com.nantaaditya.sotres.entity.DeadLetterProcess;
import com.nantaaditya.sotres.model.constant.RetryConstant;
import com.nantaaditya.sotres.model.constant.RetryStatus;
import com.nantaaditya.sotres.properties.LogProperties;
import com.nantaaditya.sotres.repository.DeadLetterProcessRepository;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.retry.context.RetryContextSupport;
import org.springframework.web.client.ResourceAccessException;

@DisplayName("RestSenderRetryListener")
@ExtendWith(MockitoExtension.class)
class RestSenderRetryListenerTest {

  private static final int MAX_ATTEMPTS = 3;

  @Mock
  private DeadLetterProcessRepository deadLetterProcessRepository;

  private static final Gson GSON = new Gson();
  private static final LogProperties LOG_PROPERTIES =
      new LogProperties(true, true, true, "cardNo,password", "json", "");

  private RestSenderRetryListener listener;

  @BeforeEach
  void setUp() {
    listener = new RestSenderRetryListener(
        deadLetterProcessRepository, new ObjectMapper(), GSON, LOG_PROPERTIES);
  }

  private RetryContextSupport exhaustedContext(Throwable last) {
    return exhaustedContext(last, true);
  }

  private RetryContextSupport exhaustedContext(Throwable last, boolean deadLetterEnabled) {
    RetryContextSupport context = new RetryContextSupport(null);
    context.setAttribute(RetryConstant.CLIENT_NAME.key(), "transaction");
    context.setAttribute(RetryConstant.PROCESS_NAME.key(), "transaction");
    context.setAttribute(RetryConstant.METHOD.key(), "POST");
    context.setAttribute(RetryConstant.PATH.key(), "/api/payment");
    context.setAttribute(RetryConstant.REQUEST_ID.key(), "RRN-1");
    context.setAttribute(RetryConstant.MAX_ATTEMPTS.key(), MAX_ATTEMPTS);
    context.setAttribute(RetryConstant.DEAD_LETTER_ENABLED.key(), deadLetterEnabled);
    HttpHeaders headers = new HttpHeaders();
    headers.add("x-request-id", "RRN-1");
    context.setAttribute(RetryConstant.HEADERS.key(), headers);
    context.setAttribute(RetryConstant.REQUEST.key(), Map.of("amount", 100));
    for (int i = 0; i < MAX_ATTEMPTS; i++) {
      context.registerThrowable(last);
    }
    return context;
  }

  @Test
  @DisplayName("persists a NEW dead-letter row when the retry budget is exhausted")
  void close_exhausted_persistsDeadLetter() {
    ResourceAccessException last = new ResourceAccessException("downstream down");

    listener.close(exhaustedContext(last), null, last);

    ArgumentCaptor<DeadLetterProcess> captor = ArgumentCaptor.forClass(DeadLetterProcess.class);
    verify(deadLetterProcessRepository).save(captor.capture());
    DeadLetterProcess saved = captor.getValue();
    assertThat(saved.getProcessType()).isEqualTo("client");
    assertThat(saved.getProcessName()).isEqualTo("transaction");
    assertThat(saved.getClientName()).isEqualTo("transaction");
    assertThat(saved.getMethod()).isEqualTo("POST");
    assertThat(saved.getPath()).isEqualTo("/api/payment");
    assertThat(saved.getIdempotencyKey()).isEqualTo("RRN-1");
    assertThat(saved.getStatus()).isEqualTo(RetryStatus.NEW.name());
    assertThat(saved.getRetryCount()).isZero();
    assertThat(saved.getMaxRetry()).isEqualTo(MAX_ATTEMPTS);
    assertThat(saved.getLastError()).isEqualTo("downstream down");
    assertThat(saved.getHeaders()).contains("x-request-id");
    assertThat(saved.getPayload()).isNotEmpty();
    assertThat(saved.getRetryHistories()).isNotEmpty();
  }

  @Test
  @DisplayName("does nothing when the call ultimately succeeded")
  void close_success_noPersist() {
    listener.close(exhaustedContext(new ResourceAccessException("x")), null, null);
    verifyNoInteractions(deadLetterProcessRepository);
  }

  @Test
  @DisplayName("does not persist when the loop stopped before exhausting the budget")
  void close_notExhausted_noPersist() {
    ResourceAccessException last = new ResourceAccessException("one-shot");
    RetryContextSupport context = new RetryContextSupport(null);
    context.setAttribute(RetryConstant.MAX_ATTEMPTS.key(), MAX_ATTEMPTS);
    context.registerThrowable(last); // retryCount == 1 < MAX_ATTEMPTS

    listener.close(context, null, last);

    verify(deadLetterProcessRepository, never()).save(any());
  }

  @Test
  @DisplayName("swallows a repository failure so the caller still sees the original exception")
  void close_repositoryThrows_isSwallowed() {
    ResourceAccessException last = new ResourceAccessException("downstream down");
    doThrow(new RuntimeException("db down")).when(deadLetterProcessRepository).save(any());

    assertThatCode(() -> listener.close(exhaustedContext(last), null, last)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("a dead letter that cannot be saved is logged with the request id")
  void close_repositoryThrows_logsRequestId() {
    ResourceAccessException last = new ResourceAccessException("downstream down");
    when(deadLetterProcessRepository.save(any())).thenThrow(new IllegalStateException("db down"));

    try (LogCapture logs = LogCapture.start()) {
      listener.close(exhaustedContext(last), null, last);

      await().untilAsserted(() -> assertThat(logs.messages())
          .anyMatch(m -> m.contains("failed to persist dead letter") && m.contains("RRN-1")));
    }
  }

  @Test
  @DisplayName("deadLetterEnabled=false: exhaustion is logged, not persisted")
  void close_deadLetterDisabled_noPersist() {
    ResourceAccessException last = new ResourceAccessException("downstream down");

    listener.close(exhaustedContext(last, false), null, last);

    verifyNoInteractions(deadLetterProcessRepository);
  }

  @Test
  @DisplayName("maxAttempts=1: a single failure is logged, not persisted")
  void close_maxAttemptsOne_noPersist() {
    ResourceAccessException last = new ResourceAccessException("downstream down");
    RetryContextSupport context = new RetryContextSupport(null);
    context.setAttribute(RetryConstant.MAX_ATTEMPTS.key(), 1);
    context.setAttribute(RetryConstant.DEAD_LETTER_ENABLED.key(), true);
    context.registerThrowable(last); // retryCount == 1 == maxAttempts

    listener.close(context, null, last);

    verifyNoInteractions(deadLetterProcessRepository);
  }

  @Test
  @DisplayName("persists the request payload unmasked — dead-letter reprocessing needs the exact original request")
  void close_payloadContainsPan_persistsOriginalUnmasked() {
    RetryContextSupport context = exhaustedContext(new ResourceAccessException("downstream down"));
    context.setAttribute(RetryConstant.REQUEST.key(), Map.of("cardNo", "1234567890123456"));
    ResourceAccessException last = new ResourceAccessException("downstream down");

    listener.close(context, null, last);

    ArgumentCaptor<DeadLetterProcess> captor = ArgumentCaptor.forClass(DeadLetterProcess.class);
    verify(deadLetterProcessRepository).save(captor.capture());
    String payload = new String(captor.getValue().getPayload(), StandardCharsets.UTF_8);
    assertThat(payload).contains("1234567890123456");
  }

  @Test
  @DisplayName("persists header values unmasked — dead-letter reprocessing needs the exact original request")
  void close_sensitiveHeader_persistsOriginalUnmasked() {
    RetryContextSupport context = new RetryContextSupport(null);
    context.setAttribute(RetryConstant.CLIENT_NAME.key(), "transaction");
    context.setAttribute(RetryConstant.PROCESS_NAME.key(), "transaction");
    context.setAttribute(RetryConstant.METHOD.key(), "POST");
    context.setAttribute(RetryConstant.PATH.key(), "/api/payment");
    context.setAttribute(RetryConstant.REQUEST_ID.key(), "RRN-1");
    context.setAttribute(RetryConstant.MAX_ATTEMPTS.key(), MAX_ATTEMPTS);
    context.setAttribute(RetryConstant.DEAD_LETTER_ENABLED.key(), true);
    HttpHeaders headers = new HttpHeaders();
    headers.add("password", "super-secret-value");
    context.setAttribute(RetryConstant.HEADERS.key(), headers);
    context.setAttribute(RetryConstant.REQUEST.key(), Map.of("amount", 100));
    ResourceAccessException last = new ResourceAccessException("downstream down");
    for (int i = 0; i < MAX_ATTEMPTS; i++) {
      context.registerThrowable(last);
    }

    listener.close(context, null, last);

    ArgumentCaptor<DeadLetterProcess> captor = ArgumentCaptor.forClass(DeadLetterProcess.class);
    verify(deadLetterProcessRepository).save(captor.capture());
    assertThat(captor.getValue().getHeaders()).contains("super-secret-value");
  }

  @Test
  @DisplayName("persists the downstream response body unmasked within retry histories — needed for exact reprocessing")
  void close_responseContainsPan_persistsRetryHistoriesOriginalUnmasked() {
    RetryContextSupport context = exhaustedContext(new ResourceAccessException("downstream down"));
    context.setAttribute(RetryConstant.RESPONSE.key(), "{\"cardNo\":\"1234567890123456\"}");
    ResourceAccessException last = new ResourceAccessException("downstream down");

    listener.close(context, null, last);

    ArgumentCaptor<DeadLetterProcess> captor = ArgumentCaptor.forClass(DeadLetterProcess.class);
    verify(deadLetterProcessRepository).save(captor.capture());
    String histories = new String(captor.getValue().getRetryHistories(), StandardCharsets.UTF_8);
    assertThat(histories).contains("1234567890123456");
  }

  @Test
  @DisplayName("persists the exception message unmasked as lastError")
  void close_exceptionMessageContainsSensitiveText_persistsOriginalLastError() {
    ResourceAccessException last =
        new ResourceAccessException("downstream rejected cardNo 1234567890123456");

    listener.close(exhaustedContext(last), null, last);

    ArgumentCaptor<DeadLetterProcess> captor = ArgumentCaptor.forClass(DeadLetterProcess.class);
    verify(deadLetterProcessRepository).save(captor.capture());
    assertThat(captor.getValue().getLastError()).contains("1234567890123456");
  }
}
