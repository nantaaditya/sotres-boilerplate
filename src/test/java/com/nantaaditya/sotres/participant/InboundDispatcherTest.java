package com.nantaaditya.sotres.participant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.helper.InboundClassifier;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.ChannelHandlerContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

@DisplayName("InboundDispatcher")
class InboundDispatcherTest {

  private final InboundClassifier classifier = mock(InboundClassifier.class);
  private final TracerHelper tracerHelper = mock(TracerHelper.class, RETURNS_DEEP_STUBS);
  private final NetworkProcessorParticipant network = mock(NetworkProcessorParticipant.class);
  private final TransactionProcessorParticipant transaction = mock(TransactionProcessorParticipant.class);
  private final TransactionResponseParticipant response = mock(TransactionResponseParticipant.class);
  private final ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
  private final IsoMessage message = new IsoMessage();

  private final InboundDispatcher dispatcher =
      new InboundDispatcher(classifier, tracerHelper, network, transaction, response);

  private void dispatch(InboundMessage inbound) {
    when(classifier.classify(message)).thenReturn(inbound);
    assertThat(dispatcher.applies(message)).isTrue();
    assertThat(dispatcher.onMessage(ctx, message)).isFalse();
  }

  @Test
  @DisplayName("a network message goes to the network participant only")
  void network() {
    dispatch(InboundMessage.network());

    verify(network).onMessage(ctx, message);
    verifyNoInteractions(transaction, response);
  }

  @Test
  @DisplayName("a registry reply goes to the response participant only")
  void registryReply() {
    InboundMessage inbound = InboundMessage.registryReply(IsoCategory.SUCCESS);

    dispatch(inbound);

    verify(response).complete(message, inbound);
    verifyNoInteractions(network, transaction);
  }

  @Test
  @DisplayName("requests, callback replies and unlisted replies go to the transaction participant")
  void everythingElse() {
    for (InboundMessage inbound : new InboundMessage[] {InboundMessage.newRequest(),
        InboundMessage.callbackReply(IsoCategory.ORPHAN), InboundMessage.unlistedReply()}) {
      dispatch(inbound);
      verify(transaction).process(ctx, message, inbound);
    }
    verifyNoInteractions(network, response);
  }

  @Test
  @DisplayName("nothing it puts in the MDC outlives the message")
  void restoresMdc() {
    MDC.clear();
    org.mockito.Mockito.doAnswer(invocation -> {
      MDC.put("request_id", "leak");
      return null;
    }).when(tracerHelper).createTraceContext(message);

    dispatch(InboundMessage.network());

    assertThat(MDC.get("request_id")).isNull();
  }
}
