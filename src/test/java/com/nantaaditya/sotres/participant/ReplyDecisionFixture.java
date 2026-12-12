package com.nantaaditya.sotres.participant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.client.TransactionClient;
import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoFieldWriter;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoObservationContext;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.ManagerConstant;
import com.nantaaditya.sotres.model.constant.ObservationConstant;
import com.nantaaditya.sotres.model.constant.OutgoingProtocol;
import com.nantaaditya.sotres.model.constant.PackagerConstant;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.nantaaditya.sotres.model.dto.ParticipantContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.nantaaditya.sotres.properties.ParticipantConfigurationProperties;
import com.nantaaditya.sotres.properties.embedded.ParticipantPoolConfiguration;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.nantaaditya.sotres.strategy.outgoing.RestProtocolStrategy;
import com.nantaaditya.sotres.strategy.transaction.AbstractTransactionHandler;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import tools.jackson.databind.ObjectMapper;

/**
 * Wires the real reply path (participant, lifecycle, strategy, reply policy, sender) with fakes only at its
 * edges, for {@link ReplyDecisionTableTest}. The wiring here may change with the design; the cases
 * in the table may not.
 */
class ReplyDecisionFixture {

  private static final MessageFactoryHelper FACTORY =
      new MessageFactoryHelper(PackagerConstant.DEFAULT);

  final SystemPropertiesService properties = mock(SystemPropertiesService.class);
  final TransactionClient downstream = mock(TransactionClient.class);
  final IsoMessageLoggerHelper messageLogger = spy(new IsoMessageLoggerHelper(properties));
  final StubHandler handler = new StubHandler();
  /** The real one, so a case can have the handler write its own answer. */
  final IsoResponseSender sender =
      new IsoResponseSender(FACTORY, messageLogger, new ObjectMapper());

  Executor executor = Runnable::run;
  int bulkheadPermits = 1;
  boolean signedOn = true;
  boolean writeFails = false;
  InboundMessage inbound = InboundMessage.newRequest();

  private final List<IsoMessage> written = new ArrayList<>();

  /** A request the gateway accepts; cases break one field at a time. */
  static IsoMessage message(int mti) {
    IsoMessage message = (IsoMessage) FACTORY.getDefaultMessageFactory().newMessage(mti);
    message.setField(3, IsoType.NUMERIC.value("000000", 6));
    message.setField(4, IsoType.NUMERIC.value("100000", 12));
    message.setField(7, IsoType.ALPHA.value("0615103045", 10));
    message.setField(11, IsoType.NUMERIC.value("123456", 6));
    message.setField(37, IsoType.ALPHA.value("000000000001", 12));
    message.setField(48, IsoType.LLLVAR.value("PI02QR"));
    message.setField(49, IsoType.ALPHA.value("360", 3));
    return message;
  }

  void property(ConfigGroup group, String value) {
    when(properties.getProperty(group, group.getPropertyId())).thenReturn(value);
  }

  void downstreamAnswers(String code) {
    when(downstream.send(any())).thenReturn(ResponseContext.builder()
        .response(ResponseContext.Response.builder().code(code).build())
        .build());
  }

  /** Runs one message through the reply path and returns DE39 of every message written back. */
  List<String> repliesTo(IsoMessage message) {
    handler.selectors = handler.selectors != null
        ? handler.selectors : Set.of(IsoFields.of(message).selector());
    participant().process(channel(), message, inbound);
    return written.stream().map(reply -> reply.getField(39).toString()).toList();
  }

  private ChannelHandlerContext channel() {
    ChannelHandlerContext channel = mock(ChannelHandlerContext.class);
    lenient().doAnswer(invocation -> {
      written.add(invocation.getArgument(0));
      if (writeFails) {
        throw new IllegalStateException("channel closed after the write");
      }
      return mock(ChannelFuture.class);
    }).when(channel).writeAndFlush(any());
    return channel;
  }

  private TransactionProcessorParticipant participant() {
    TracerHelper tracerHelper = mock(TracerHelper.class);
    doAnswer(invocation -> new IsoObservationContext(
        Observation.start(ObservationConstant.ISO_MESSAGE.getName(),
            (ObservationRegistry) invocation.getArgument(1)),
        Span.NOOP, new HashMap<>(), null))
        .when(tracerHelper).startIsoObservation(any(), any());

    IsoMessageProperties isoMessageProperties = mock(IsoMessageProperties.class);
    when(isoMessageProperties.outgoingProtocol()).thenReturn(OutgoingProtocol.REST);
    ParticipantConfigurationProperties pools = mock(ParticipantConfigurationProperties.class);
    when(pools.getPool(ManagerConstant.TRANSACTION))
        .thenReturn(new ParticipantPoolConfiguration(1, 1));

    RestProtocolStrategy strategy = new RestProtocolStrategy(downstream, tracerHelper);
    HealthCheckHelper healthCheck = new HealthCheckHelper();
    healthCheck.setIsSignedOn(signedOn);
    TransactionReplyPolicy policy = new TransactionReplyPolicy(
        properties, sender, new IsoFieldWriter(FACTORY), healthCheck);

    TransactionLifecycle lifecycle = new TransactionLifecycle(ObservationRegistry.NOOP, tracerHelper,
        Tracer.NOOP, executor, new Semaphore(bulkheadPermits), pools);

    return new TransactionProcessorParticipant(properties, List.of(handler), messageLogger, sender,
        List.of(strategy), isoMessageProperties, policy, lifecycle);
  }

  static class StubHandler extends AbstractTransactionHandler {

    Set<String> selectors;
    Consumer<ParticipantContext> onProcess = context -> { };
    Consumer<ParticipantContext> onPopulate = context -> { };
    Map<Integer, String> fields = Map.of();

    @Override
    public Set<String> getSelectors() {
      return selectors;
    }

    @Override
    protected ParticipantContext validate(ParticipantContext context) {
      return context;
    }

    @Override
    protected ParticipantContext process(ParticipantContext context) {
      onProcess.accept(context);
      return context;
    }

    @Override
    public void populateResponse(ParticipantContext context) {
      onPopulate.accept(context);
    }

    @Override
    public Map<Integer, String> responseFields(ParticipantContext context) {
      return fields;
    }
  }
}
