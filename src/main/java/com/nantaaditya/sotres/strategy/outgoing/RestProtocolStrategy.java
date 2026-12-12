package com.nantaaditya.sotres.strategy.outgoing;

import com.nantaaditya.sotres.client.TransactionClient;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.HeaderConstant;
import com.nantaaditya.sotres.model.constant.OutgoingProtocol;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.dto.TransactionException;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.ChannelHandlerContext;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Forwards an ISO8583 transaction to the downstream REST backend via {@link TransactionClient}
 * (blocking {@code RestClient} on a virtual thread). What the acquirer is told about the outcome is
 * decided by {@link com.nantaaditya.sotres.participant.TransactionReplyPolicy}.
 * Selected when {@code iso8583.configuration.outgoing-protocol=REST}.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "iso8583.configuration", name = "outgoing-protocol", havingValue = "REST")
public class RestProtocolStrategy implements SenderProtocolStrategy {

  private final TransactionClient transactionClient;
  private final TracerHelper tracerHelper;

  @Override
  public OutgoingProtocol getProtocol() {
    return OutgoingProtocol.REST;
  }

  @Override
  public ResponseContext send(ChannelHandlerContext context, IsoMessage incomingMessage, RequestContext requestContext) {
    try {
      ResponseContext responseContext = transactionClient.send(requestContext);
      tracerHelper.setBaggage(HeaderConstant.REQUEST_ID.getHeader(), requestContext.getRrn());
      return responseContext;
    } catch (Exception exception) {
      throw translateError(requestContext, exception);
    }
  }

  private TransactionException translateError(RequestContext requestContext, Throwable throwable) {
    if (throwable instanceof TransactionException te) {
      return te;
    }
    return new TransactionException(throwable, requestContext);
  }
}
