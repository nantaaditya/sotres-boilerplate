package com.nantaaditya.sotres.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import tools.jackson.databind.ObjectMapper;
import com.nantaaditya.sotres.entity.DeadLetterProcess;
import com.nantaaditya.sotres.helper.RetryProcessorHelper;
import com.nantaaditya.sotres.model.constant.RetryStatus;
import com.nantaaditya.sotres.model.request.RetryDeadLetterProcessRequest;
import com.nantaaditya.sotres.repository.DeadLetterProcessRepository;
import com.nantaaditya.sotres.service.AbstractRetryProcessorService;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("DeadLetterProcessServiceImpl")
@ExtendWith(MockitoExtension.class)
class DeadLetterProcessServiceImplTest {

  @Mock
  private DeadLetterProcessRepository deadLetterProcessRepository;
  @Mock
  private RetryProcessorHelper retryProcessorHelper;

  private DeadLetterProcessServiceImpl service;
  private RetryDeadLetterProcessRequest request;

  @BeforeEach
  void setUp() {
    service = new DeadLetterProcessServiceImpl(deadLetterProcessRepository, retryProcessorHelper);
    request = new RetryDeadLetterProcessRequest("ORDER", "PAYMENT", 10);
  }

  private DeadLetterProcess buildDlp(int retryCount, int maxRetry) {
    DeadLetterProcess dlp = new DeadLetterProcess();
    dlp.setProcessType("ORDER");
    dlp.setProcessName("PAYMENT");
    dlp.setRetryCount(retryCount);
    dlp.setMaxRetry(maxRetry);
    dlp.setStatus(RetryStatus.NEW.name());
    dlp.setRetryHistories("[]".getBytes());
    dlp.setCreatedDate(LocalDateTime.now());
    dlp.setUpdatedDate(LocalDateTime.now());
    return dlp;
  }

  @Nested
  @DisplayName("remove")
  class Remove {

    @Test
    @DisplayName("deletes exhausted records older than the given days threshold")
    void deletesExhaustedRecordsBeforeDateThreshold() {
      service.remove(7);

      verify(deadLetterProcessRepository).deleteByCreatedDateBeforeAndStatus(
          argThat(date -> date.isBefore(LocalDateTime.now())),
          eq(RetryStatus.EXHAUSTED.name())
      );
    }
  }

  @Nested
  @DisplayName("retry")
  class Retry {

    @Test
    @DisplayName("filters records that reached maxRetry and completes without executing")
    void filtersRecordsAtMaxRetry_completesEmpty() {
      DeadLetterProcess dlp = buildDlp(3, 3); // 3 >= 3 -> filtered
      when(deadLetterProcessRepository.findByProcessTypeAndProcessNameAndStatusIn(
          eq("ORDER"), eq("PAYMENT"), anySet(), any()))
          .thenReturn(List.of(dlp));

      service.retry(request);

      verify(retryProcessorHelper).getProcessor("ORDER", "PAYMENT");
    }
  }

  @Nested
  @DisplayName("executeRetryProcess")
  class ExecuteRetryProcess {

    @Test
    @DisplayName("returns early when no processor is registered")
    void returnsEarly_whenNoProcessorRegistered() {
      when(retryProcessorHelper.getProcessor("ORDER", "PAYMENT")).thenReturn(null);

      service.executeRetryProcess(request, List.of());

      verify(deadLetterProcessRepository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("sets SUCCESS status and increments notEligibleCounter for ineligible records")
    void setsSuccessStatus_andIncrementsNotEligibleCounter_forIneligibleRecords() {
      DeadLetterProcess dlp = buildDlp(0, 3);
      AbstractRetryProcessorService processor = new IneligibleTestProcessor(deadLetterProcessRepository);

      when(retryProcessorHelper.getProcessor("ORDER", "PAYMENT")).thenReturn(processor);
      when(deadLetterProcessRepository.saveAll(anyList())).thenReturn(List.of(dlp));
      when(deadLetterProcessRepository.save(dlp)).thenReturn(dlp);

      service.executeRetryProcess(request, List.of(dlp));

      assertThat(dlp.getStatus()).isEqualTo(RetryStatus.SUCCESS.name());
      assertThat(processor.getNotEligibleCounter().get()).isEqualTo(1);
    }

    @Test
    @DisplayName("executes eligible records and saves SUCCESS status")
    void executesEligibleRecords_andSavesSuccessStatus() {
      DeadLetterProcess dlp = buildDlp(0, 3);
      AbstractRetryProcessorService processor = new EligibleTestProcessor(deadLetterProcessRepository);

      when(retryProcessorHelper.getProcessor("ORDER", "PAYMENT")).thenReturn(processor);
      when(deadLetterProcessRepository.saveAll(anyList())).thenReturn(List.of(dlp));
      when(deadLetterProcessRepository.save(dlp)).thenReturn(dlp);

      service.executeRetryProcess(request, List.of(dlp));

      assertThat(dlp.getStatus()).isEqualTo(RetryStatus.SUCCESS.name());
      assertThat(processor.getSuccessCounter().get()).isEqualTo(1);
    }

    @Test
    @DisplayName("counts a throwing execute as a failed attempt and carries on with the next record")
    void countsThrowingExecute_asFailedAttempt_andContinues() {
      DeadLetterProcess broken = buildDlp(0, 3);
      DeadLetterProcess healthy = buildDlp(0, 3);
      AbstractRetryProcessorService processor =
          new ThrowingTestProcessor(deadLetterProcessRepository, broken);

      when(retryProcessorHelper.getProcessor("ORDER", "PAYMENT")).thenReturn(processor);
      when(deadLetterProcessRepository.saveAll(anyList())).thenReturn(List.of(broken, healthy));

      service.executeRetryProcess(request, List.of(broken, healthy));

      assertThat(broken.getStatus()).isEqualTo(RetryStatus.FAILED.name());
      assertThat(broken.getRetryCount()).isEqualTo(1);
      assertThat(broken.getLastError()).isEqualTo("downstream unreachable");
      assertThat(healthy.getStatus()).isEqualTo(RetryStatus.SUCCESS.name());
    }

    @Test
    @DisplayName("exhausts a record whose last allowed attempt throws")
    void exhaustsRecord_whenLastAttemptThrows() {
      DeadLetterProcess broken = buildDlp(2, 3);
      AbstractRetryProcessorService processor =
          new ThrowingTestProcessor(deadLetterProcessRepository, broken);

      when(retryProcessorHelper.getProcessor("ORDER", "PAYMENT")).thenReturn(processor);
      when(deadLetterProcessRepository.saveAll(anyList())).thenReturn(List.of(broken));

      service.executeRetryProcess(request, List.of(broken));

      assertThat(broken.getStatus()).isEqualTo(RetryStatus.EXHAUSTED.name());
    }
  }

  private static class ThrowingTestProcessor extends EligibleTestProcessor {

    private final DeadLetterProcess broken;

    ThrowingTestProcessor(DeadLetterProcessRepository repo, DeadLetterProcess broken) {
      super(repo);
      this.broken = broken;
    }

    @Override
    public DeadLetterContext execute(DeadLetterProcess dlp) {
      if (dlp == broken) {
        throw new IllegalStateException("downstream unreachable");
      }
      return super.execute(dlp);
    }
  }

  private static class IneligibleTestProcessor extends AbstractRetryProcessorService {

    IneligibleTestProcessor(DeadLetterProcessRepository repo) {
      super(repo, new ObjectMapper());
    }

    @Override
    public String getProcessType() {
      return "ORDER";
    }

    @Override
    public String getProcessName() {
      return "PAYMENT";
    }

    @Override
    public boolean isEligibleToBeRetried(DeadLetterProcess dlp) {
      return false;
    }

    @Override
    public DeadLetterContext execute(DeadLetterProcess dlp) {
      throw new UnsupportedOperationException("should not be called");
    }

    @Override
    public void onSuccess(DeadLetterProcess dlp, String response) {
    }

    @Override
    public void onError(DeadLetterProcess dlp, Throwable throwable) {
    }
  }

  private static class EligibleTestProcessor extends AbstractRetryProcessorService {

    EligibleTestProcessor(DeadLetterProcessRepository repo) {
      super(repo, new ObjectMapper());
    }

    @Override
    public String getProcessType() {
      return "ORDER";
    }

    @Override
    public String getProcessName() {
      return "PAYMENT";
    }

    @Override
    public boolean isEligibleToBeRetried(DeadLetterProcess dlp) {
      return true;
    }

    @Override
    public DeadLetterContext execute(DeadLetterProcess dlp) {
      return new DeadLetterContext(Boolean.TRUE, "ok", null);
    }

    @Override
    public void onSuccess(DeadLetterProcess dlp, String response) {
    }

    @Override
    public void onError(DeadLetterProcess dlp, Throwable throwable) {
    }
  }
}
