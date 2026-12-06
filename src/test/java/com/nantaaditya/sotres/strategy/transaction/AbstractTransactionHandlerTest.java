package com.nantaaditya.sotres.strategy.transaction;

import static org.assertj.core.api.Assertions.assertThat;

import com.nantaaditya.sotres.model.dto.ParticipantContext;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AbstractTransactionHandler")
class AbstractTransactionHandlerTest {

  private static final class MinimalHandler extends AbstractTransactionHandler {
    @Override
    public Set<String> getSelectors() {
      return Set.of("20.00-QR");
    }

    @Override
    protected ParticipantContext validate(ParticipantContext participantContext) {
      return participantContext;
    }

    @Override
    protected ParticipantContext process(ParticipantContext participantContext) {
      return participantContext;
    }
  }

  @Test
  @DisplayName("a handler that says nothing adds no field to the reply")
  void responseFields_defaultsToNone() {
    assertThat(new MinimalHandler().responseFields(new ParticipantContext())).isEmpty();
  }
}
