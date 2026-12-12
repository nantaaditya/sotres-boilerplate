package com.nantaaditya.sotres.model.dto;

import com.solab.iso8583.IsoMessage;
import java.util.function.Consumer;

public sealed interface ReplyDecision {

  Throwable cause();

  record Answer(String code, Throwable cause, Consumer<IsoMessage> writer)
      implements ReplyDecision { }

  record Silent(String observedCode, Throwable cause) implements ReplyDecision { }
}
