package com.nantaaditya.sotres.strategy.outgoing;

import com.nantaaditya.sotres.model.constant.OutgoingProtocol;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.ChannelHandlerContext;

/**
 * Carries a transaction to the host over one outbound protocol. It does not reply to the acquirer:
 * wrap a send failure in a {@link com.nantaaditya.sotres.model.dto.TransactionException} and the
 * reply policy decides the rest.
 */
public interface SenderProtocolStrategy {
    OutgoingProtocol getProtocol();
    ResponseContext send(ChannelHandlerContext ctx, IsoMessage incomingMessage, RequestContext requestContext);
}
