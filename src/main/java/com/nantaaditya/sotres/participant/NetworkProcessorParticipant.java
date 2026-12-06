package com.nantaaditya.sotres.participant;

import com.nantaaditya.sotres.helper.EchoTracker;
import com.nantaaditya.sotres.helper.IsoFieldHelper;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.IsoMessageLoggerHelper;
import com.nantaaditya.sotres.helper.IsoResponseSender;
import com.nantaaditya.sotres.helper.SignOnManager;
import com.nantaaditya.sotres.model.constant.IsoResponseCode;
import com.nantaaditya.sotres.model.constant.NetworkInformationCode;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.ChannelHandlerContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Component;

@Log4j2
@Component
@RequiredArgsConstructor
public class NetworkProcessorParticipant {

  private final SignOnManager signOnManager;
  private final EchoTracker echoTracker;
  private final IsoMessageLoggerHelper isoMessageLoggerHelper;
  private final IsoResponseSender isoResponseSender;


  public void onMessage(@NotNull ChannelHandlerContext channelHandlerContext,
      @NotNull IsoMessage isoMessage) {

    isoMessageLoggerHelper.logIsoMessage(isoMessage, IsoMessageLoggerHelper.INCOMING_ISO);

    String nic = IsoFields.of(isoMessage).networkManagementCode();
    if (StringUtils.equals(nic, NetworkInformationCode.LOGON.getCode())) {
      handleSignOn(channelHandlerContext, isoMessage);
    } else if (StringUtils.equals(nic, NetworkInformationCode.LOGOFF.getCode())) {
      handleSignOff(channelHandlerContext, isoMessage);
    } else if (StringUtils.equals(nic, NetworkInformationCode.ECHO.getCode())) {
      if (isoMessage.getType() == IsoFieldHelper.NETWORK_RESPONSE_MTI) {
        echoTracker.onReply(IsoFields.of(isoMessage).stan(),
            IsoFields.of(isoMessage).responseCode());
      }
      acknowledge(channelHandlerContext, isoMessage, "echo");
    } else if (StringUtils.equals(nic, NetworkInformationCode.CUTOVER.getCode())) {
      acknowledge(channelHandlerContext, isoMessage, "cut over");
    } else if (isoMessage.getType() == IsoFieldHelper.NETWORK_REQUEST_MTI) {
      log.warn(AppLogMessage.message("#Network - unsupported network management code {}, refusing", nic));
      isoResponseSender.sendResponse(channelHandlerContext, isoMessage, IsoResponseCode.INVALID_TRANSACTION.getCode());
    }
  }

  private void handleSignOn(ChannelHandlerContext channelHandlerContext, IsoMessage isoMessage) {
    switch (isoMessage.getType()) {
      case IsoFieldHelper.NETWORK_REQUEST_MTI -> {
        log.info(AppLogMessage.message("#Network - got message sign on request"));
        signOnManager.onHostSignOn();

        sendApproved(channelHandlerContext, isoMessage);
      }
      case IsoFieldHelper.NETWORK_RESPONSE_MTI -> {
        log.info(AppLogMessage.message("#Network - got message sign on response"));
        signOnManager.onReply(IsoFields.of(isoMessage).stan(),
            IsoFields.of(isoMessage).responseCode());
      }
      default -> warnUnexpectedType(isoMessage);
    }
  }

  private void handleSignOff(ChannelHandlerContext channelHandlerContext, IsoMessage isoMessage) {
    if (isoMessage.getType() == IsoFieldHelper.NETWORK_REQUEST_MTI) {
      // first, so we stop counting as signed on before the peer sees the reply
      signOnManager.signOff();
    }
    acknowledge(channelHandlerContext, isoMessage, "sign off");
  }

  // network management messages that need nothing beyond approving a request
  private void acknowledge(ChannelHandlerContext channelHandlerContext, IsoMessage isoMessage,
      String operation) {
    switch (isoMessage.getType()) {
      case IsoFieldHelper.NETWORK_REQUEST_MTI -> {
        log.info(AppLogMessage.message("#Network - got message {} request", operation));
        sendApproved(channelHandlerContext, isoMessage);
      }
      case IsoFieldHelper.NETWORK_RESPONSE_MTI -> log.info(AppLogMessage.message("#Network - got message {} response", operation));
      default -> warnUnexpectedType(isoMessage);
    }
  }

  private void sendApproved(ChannelHandlerContext channelHandlerContext, IsoMessage isoMessage) {
    isoResponseSender.sendResponse(channelHandlerContext, isoMessage, IsoResponseCode.APPROVED.getCode());
  }

  private void warnUnexpectedType(IsoMessage isoMessage) {
    log.warn(AppLogMessage.message("#Network - ignoring message with unexpected MTI {}",
        Integer.toHexString(isoMessage.getType())));
  }
}
