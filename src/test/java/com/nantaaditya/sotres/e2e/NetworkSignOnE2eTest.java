package com.nantaaditya.sotres.e2e;

import com.nantaaditya.sotres.service.NetworkService;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.nantaaditya.sotres.e2e.support.IsoMessages;

import com.nantaaditya.sotres.helper.HealthCheckHelper;
import com.nantaaditya.sotres.helper.IsoFields;
import com.nantaaditya.sotres.helper.MessageFactoryHelper;
import com.nantaaditya.sotres.helper.SignOnManager;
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

  @Autowired
  NetworkService networkService;

  @Autowired
  SignOnManager signOnManager;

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

  @Test
  @DisplayName("after a sign off from the host transactions get 91 until the host signs on again")
  void hostSignOff_blocksTransactionsUntilSignOn() throws InterruptedException {
    await().atMost(Duration.ofSeconds(10)).until(ISO_HOST::isClientConnected);
    try {
      ISO_HOST.send(networkRequest("002"));
      await().atMost(Duration.ofSeconds(5)).until(() -> !healthCheckHelper.isSignedOn());
      ISO_HOST.drain();

      ISO_HOST.send(IsoMessages.authRequest("4111111111111111", "970000", 150000, "000321",
          "RRN000000321", "E001"));
      IsoMessage reply = ISO_HOST.awaitMessage(m -> m.getType() == 0x210, Duration.ofSeconds(10));

      assertThat(reply).as("0210 reply").isNotNull();
      assertThat(IsoFields.of(reply).responseCode()).isEqualTo("91");
    } finally {
      ISO_HOST.send(networkRequest("001"));
      await().atMost(Duration.ofSeconds(5)).until(healthCheckHelper::isSignedOn);
    }
  }

  @Test
  @DisplayName("echoes are answered through the pipeline; declined ones lead to a new sign on")
  void declinedEchoes_signOnAgain() throws InterruptedException {
    await().atMost(Duration.ofSeconds(10)).until(healthCheckHelper::isSignedOn);
    assertThat(networkService.sendEcho()).isTrue();
    ISO_HOST.drain();
    ISO_HOST.answerEchoesWith("96");
    try {
      for (int i = 0; i < 3; i++) {
        assertThat(networkService.sendEcho()).isFalse();
      }
    } finally {
      ISO_HOST.answerEchoesWith("00");
    }

    assertThat(ISO_HOST.awaitMessage(
        m -> "001".equals(IsoFields.of(m).networkManagementCode()), Duration.ofSeconds(10)))
        .as("new sign on").isNotNull();
    await().atMost(Duration.ofSeconds(5)).until(healthCheckHelper::isSignedOn);
  }

  private IsoMessage networkRequest(String code) {
    IsoMessage request = messageFactoryHelper.getDefaultMessageFactory().newMessage(0x800);
    request.setValue(7, "1205093000", IsoType.NUMERIC, 10);
    request.setValue(11, "000002", IsoType.NUMERIC, 6);
    request.setValue(70, code, IsoType.NUMERIC, 3);
    return request;
  }

  private IsoMessage signOnReply() {
    IsoMessage reply = messageFactoryHelper.getDefaultMessageFactory().newMessage(0x810);
    reply.setValue(7, "1205093000", IsoType.NUMERIC, 10);
    reply.setValue(39, "00", IsoType.ALPHA, 2);
    reply.setValue(70, "001", IsoType.NUMERIC, 3);
    return reply;
  }

  private void assertSignsOn(IsoMessage reply) throws InterruptedException {
    await().atMost(Duration.ofSeconds(10)).until(healthCheckHelper::isSignedOn);
    ISO_HOST.drain();
    ISO_HOST.answerNetworkRequests(false);
    try {
      healthCheckHelper.setIsSignedOn(false);
      signOnManager.requestSignOn();
      IsoMessage request = ISO_HOST.awaitMessage(
          m -> "001".equals(IsoFields.of(m).networkManagementCode()), Duration.ofSeconds(10));
      assertThat(request).as("sign on request").isNotNull();
      reply.setValue(11, IsoFields.of(request).stan(), IsoType.NUMERIC, 6);

      ISO_HOST.send(reply);

      await().atMost(Duration.ofSeconds(5)).until(healthCheckHelper::isSignedOn);
    } finally {
      ISO_HOST.answerNetworkRequests(true);
    }
  }
}
