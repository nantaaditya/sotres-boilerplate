package com.nantaaditya.sotres.e2e;

import static org.awaitility.Awaitility.await;

import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The sign on reply has to survive the whole inbound pipeline, not only the participant. */
@DisplayName("network sign on reply")
class NetworkSignOnE2eTest extends SharedInfraE2eTestBase {

  @Autowired
  HealthCheckHelper healthCheckHelper;

  @Autowired
  MessageFactoryHelper messageFactoryHelper;

  @Test
  @DisplayName("an approved 0810 without DE48 signs the application on")
  void approvedReplyWithoutAdditionalData_signsOn() throws InterruptedException {
    assertSignsOn(signOnReply());
  }

  @Test
  @DisplayName("an approved 0810 echoing a DE48 that is not TLV signs the application on")
  void approvedReplyWithNonTlvAdditionalData_signsOn() throws InterruptedException {
    IsoMessage reply = signOnReply();
    reply.setValue(48, "6011000112N003602", IsoType.LLLVAR, 20);

    assertSignsOn(reply);
  }

  private IsoMessage signOnReply() {
    IsoMessage reply = messageFactoryHelper.getDefaultMessageFactory().newMessage(0x810);
    reply.setValue(7, "1205093000", IsoType.NUMERIC, 10);
    reply.setValue(11, "000001", IsoType.NUMERIC, 6);
    reply.setValue(39, "00", IsoType.ALPHA, 2);
    reply.setValue(70, "001", IsoType.NUMERIC, 3);
    return reply;
  }

  private void assertSignsOn(IsoMessage reply) throws InterruptedException {
    await().atMost(Duration.ofSeconds(10)).until(ISO_HOST::isClientConnected);
    // the host auto replies to the sign on sent at connect; let that settle before resetting
    ISO_HOST.noMessage(_ -> false, Duration.ofSeconds(1));
    healthCheckHelper.setIsSignedOn(false);

    ISO_HOST.send(reply);

    await().atMost(Duration.ofSeconds(5)).until(healthCheckHelper::isSignedOn);
  }
}
