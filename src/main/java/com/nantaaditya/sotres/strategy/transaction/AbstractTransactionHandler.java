package com.nantaaditya.sotres.strategy.transaction;

import com.nantaaditya.sotres.model.dto.ParticipantContext;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public abstract class AbstractTransactionHandler {

  public abstract Set<String> getSelectors();

  protected abstract ParticipantContext validate(ParticipantContext participantContext);

  protected abstract ParticipantContext process(ParticipantContext participantContext);

  public void populateResponse(ParticipantContext participantContext) {
    // override on transaction handler child class
  }

  /**
   * Extra ISO reply fields (DE number to value) for an answered transaction; read the values from
   * {@code getResponseContext()}. DE38 and DE39 are not allowed. Default: none.
   */
  public Map<Integer, String> responseFields(ParticipantContext participantContext) {
    return Map.of();
  }

  public ParticipantContext execute(ParticipantContext participantContext) {
    return process(validate(participantContext));
  }
}
