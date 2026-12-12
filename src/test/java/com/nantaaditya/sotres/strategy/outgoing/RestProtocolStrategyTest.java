package com.nantaaditya.sotres.strategy.outgoing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.client.TransactionClient;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.model.constant.HeaderConstant;
import com.nantaaditya.sotres.model.constant.OutgoingProtocol;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.dto.TransactionException;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.ChannelHandlerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("RestProtocolStrategy")
@ExtendWith(MockitoExtension.class)
class RestProtocolStrategyTest {

  @Mock
  private TransactionClient transactionClient;
  @Mock
  private TracerHelper tracerHelper;
  @Mock
  private ChannelHandlerContext channelHandlerContext;
  @Mock
  private IsoMessage isoMessage;
  @Mock
  private ResponseContext responseContext;

  private RestProtocolStrategy strategy;
  private RequestContext requestContext;

  @BeforeEach
  void setUp() {
    strategy = new RestProtocolStrategy(transactionClient, tracerHelper);

    requestContext = new RequestContext();
    requestContext.setRrn("rrn-001");
  }

  @Test
  @DisplayName("getProtocol returns REST")
  void getProtocol_returnsRest() {
    assertThat(strategy.getProtocol()).isEqualTo(OutgoingProtocol.REST);
  }

  @Test
  @DisplayName("send delegates to TransactionClient and returns ResponseContext")
  void send_delegatesToTransactionClient_returnsResponseContext() {
    when(transactionClient.send(requestContext)).thenReturn(responseContext);

    ResponseContext result = strategy.send(channelHandlerContext, isoMessage, requestContext);

    assertThat(result).isSameAs(responseContext);
    verify(tracerHelper).setBaggage(HeaderConstant.REQUEST_ID.getHeader(), "rrn-001");
  }

  @Test
  @DisplayName("send wraps TransactionClient error in TransactionException")
  void send_whenTransactionClientErrors_wrapsInTransactionException() {
    when(transactionClient.send(requestContext))
        .thenThrow(new RuntimeException("network error"));

    assertThatThrownBy(() -> strategy.send(channelHandlerContext, isoMessage, requestContext))
        .isInstanceOf(TransactionException.class);
  }
}
