package com.nantaaditya.sotres.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import com.nantaaditya.sotres.model.constant.OutgoingProtocol;
import com.nantaaditya.sotres.model.constant.PackagerConstant;
import com.nantaaditya.sotres.properties.IsoMessageProperties;
import com.nantaaditya.sotres.properties.embedded.IsoMessageNetworkConfiguration;
import com.nantaaditya.sotres.support.LogCapture;
import com.solab.iso8583.IsoMessage;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SignOnManager")
class SignOnManagerTest {

  private static final int RETRY_MS = 15_000;

  private final HealthCheckHelper healthCheckHelper = new HealthCheckHelper();
  private final MessageFactoryHelper messageFactoryHelper =
      new MessageFactoryHelper(PackagerConstant.DEFAULT);
  private final List<String> sentStans = new ArrayList<>();
  private EmbeddedChannel channel;

  @BeforeEach
  void setUp() {
    channel = new EmbeddedChannel();
    channel.freezeTime();
  }

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
  }

  @Test
  @DisplayName("sends a sign on as soon as the connection is established")
  void connected_sendsSignOn() {
    manager(true).onConnected(channel);

    IsoMessage sent = channel.readOutbound();
    assertThat(IsoFields.of(sent).networkManagementCode()).isEqualTo("001");
  }

  @Test
  @DisplayName("repeats the sign on every interval while it is unanswered")
  void unanswered_isRepeated() {
    manager(true).onConnected(channel);

    assertThat(sentCount()).isEqualTo(1);
    elapse(RETRY_MS - 1);
    assertThat(sentCount()).isZero();
    elapse(1);
    assertThat(sentCount()).isEqualTo(1);
    elapse(RETRY_MS);
    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("stops repeating once approved")
  void approved_stopsRepeating() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    sentCount();

    manager.onReply(latestStan(), "00");
    elapse(RETRY_MS * 3);

    assertThat(sentCount()).isZero();
    assertThat(healthCheckHelper.isSignedOn()).isTrue();
  }

  @Test
  @DisplayName("keeps repeating after a decline and warns with the response code")
  void declined_keepsRepeating() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    sentCount();

    try (LogCapture logs = LogCapture.start()) {
      manager.onReply(latestStan(), "91");
      await().untilAsserted(() -> assertThat(logs.warnings())
          .anyMatch(message -> message.contains("declined with response code 91")));
    }
    elapse(RETRY_MS);

    assertThat(sentCount()).isEqualTo(1);
    assertThat(healthCheckHelper.isSignedOn()).isFalse();
  }

  @Test
  @DisplayName("once approved, a late decline of an earlier or later attempt changes nothing")
  void lateDeclineAfterApproval_isIgnored() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    String first = latestStan();
    elapse(RETRY_MS);
    String second = latestStan();

    manager.onReply(first, "00");
    manager.onReply(second, "94");

    assertThat(healthCheckHelper.isSignedOn()).isTrue();
  }

  @Test
  @DisplayName("a host that is always slower than the retry interval can still approve")
  void approvalOfAnEarlierAttempt_signsOn() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    String first = latestStan();
    elapse(RETRY_MS);
    elapse(RETRY_MS);
    sentCount();

    manager.onReply(first, "00");
    elapse(RETRY_MS * 3);

    assertThat(healthCheckHelper.isSignedOn()).isTrue();
    assertThat(sentCount()).isZero();
  }

  @Test
  @DisplayName("a reply that answers nothing we are waiting for is ignored")
  void unknownReply_isIgnored() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    sentCount();

    manager.onReply("not-ours", "00");
    manager.onReply(null, "00");

    assertThat(healthCheckHelper.isSignedOn()).isFalse();
    elapse(RETRY_MS);
    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("an attempt made on a lost connection cannot approve the next one")
  void replyForALostConnection_isIgnored() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    String old = latestStan();
    manager.onDisconnected();
    manager.onConnected(channel);

    manager.onReply(old, "00");

    assertThat(healthCheckHelper.isSignedOn()).isFalse();
  }

  @Test
  @DisplayName("a lost connection stops the retry and clears the sign on; the next one starts again")
  void reconnect_startsOver() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    manager.onReply(latestStan(), "00");
    sentCount();

    manager.onDisconnected();

    assertThat(healthCheckHelper.isSignedOn()).isFalse();
    elapse(RETRY_MS * 2);
    assertThat(sentCount()).isZero();

    manager.onConnected(channel);
    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("sign off stops the retry and is remembered across reconnects")
  void signedOff_noAutomaticSignOn() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    sentCount();

    manager.signOff();
    elapse(RETRY_MS * 2);
    manager.onDisconnected();
    manager.onConnected(channel);

    assertThat(sentCount()).isZero();
    assertThat(healthCheckHelper.isSignedOn()).isFalse();
  }

  @Test
  @DisplayName("a late approval does not undo a sign off")
  void lateApprovalAfterSignOff_isIgnored() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);

    String stan = latestStan();
    manager.signOff();
    manager.onReply(stan, "00");

    assertThat(healthCheckHelper.isSignedOn()).isFalse();
  }

  @Test
  @DisplayName("a requested sign on lifts the sign off and retries like the automatic one")
  void requestSignOn_afterSignOff() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    manager.signOff();
    sentCount();

    manager.requestSignOn();

    assertThat(sentCount()).isEqualTo(1);
    elapse(RETRY_MS);
    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("a sign on from the host lifts the sign off, signs on and stops the retry")
  void hostSignOn_signsOn() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    manager.signOff();
    sentCount();

    manager.onHostSignOn();
    elapse(RETRY_MS * 2);

    assertThat(healthCheckHelper.isSignedOn()).isTrue();
    assertThat(sentCount()).isZero();
    manager.onDisconnected();
    manager.onConnected(channel);
    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("with automatic sign on disabled nothing is sent until requested")
  void autoDisabled_onlyOnRequest() {
    SignOnManager manager = manager(false);
    manager.onConnected(channel);
    assertThat(sentCount()).isZero();

    manager.requestSignOn();

    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("a sign on requested while disconnected is sent on the next connection")
  void requestWhileDisconnected_waitsForConnection() {
    SignOnManager manager = manager(true);
    manager.signOff();

    manager.requestSignOn();
    assertThat(sentCount()).isZero();
    manager.onConnected(channel);

    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("signs on again after too many failed echoes in a row")
  void failedEchoes_signOnAgain() {
    SignOnManager manager = signedOnManager();

    manager.onEchoResult(manager.session(), false);
    manager.onEchoResult(manager.session(), false);
    assertThat(healthCheckHelper.isSignedOn()).isTrue();
    assertThat(sentCount()).isZero();

    manager.onEchoResult(manager.session(), false);

    assertThat(healthCheckHelper.isSignedOn()).isFalse();
    assertThat(sentCount()).isEqualTo(1);
    elapse(RETRY_MS);
    assertThat(sentCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("an approved echo starts the count again")
  void approvedEcho_resetsFailures() {
    SignOnManager manager = signedOnManager();

    manager.onEchoResult(manager.session(), false);
    manager.onEchoResult(manager.session(), false);
    manager.onEchoResult(manager.session(), true);
    manager.onEchoResult(manager.session(), false);
    manager.onEchoResult(manager.session(), false);

    assertThat(healthCheckHelper.isSignedOn()).isTrue();
  }

  @Test
  @DisplayName("echoes sent before the current sign on do not count against it")
  void staleEchoes_areIgnored() {
    SignOnManager manager = signedOnManager();
    long previous = manager.session();
    manager.onDisconnected();
    manager.onConnected(channel);
    manager.onReply(latestStan(), "00");
    sentCount();

    for (int i = 0; i < 3; i++) {
      manager.onEchoResult(previous, false);
    }

    assertThat(healthCheckHelper.isSignedOn()).isTrue();
  }

  @Test
  @DisplayName("failed echoes never undo a sign off")
  void failedEchoesAfterSignOff_sendNothing() {
    SignOnManager manager = signedOnManager();
    long session = manager.session();
    manager.signOff();

    for (int i = 0; i < 3; i++) {
      manager.onEchoResult(session, false);
      manager.onEchoResult(manager.session(), false);
    }

    assertThat(sentCount()).isZero();
  }

  @Test
  @DisplayName("a sign on requested while signed on is sent once, without a retry")
  void requestWhileSignedOn_sentOnce() {
    SignOnManager manager = signedOnManager();

    manager.requestSignOn();

    assertThat(sentCount()).isEqualTo(1);
    elapse(RETRY_MS * 3);
    assertThat(sentCount()).isZero();
    assertThat(healthCheckHelper.isSignedOn()).isTrue();
  }

  @Test
  @DisplayName("a declined sign on keeps the session that is already approved")
  void declinedWhileSignedOn_keepsSession() {
    SignOnManager manager = signedOnManager();
    manager.requestSignOn();

    try (LogCapture logs = LogCapture.start()) {
      manager.onReply(latestStan(), "94");
      await().untilAsserted(() -> assertThat(logs.warnings())
          .anyMatch(message -> message.contains("declined with response code 94")));
    }
    elapse(RETRY_MS * 3);

    assertThat(healthCheckHelper.isSignedOn()).isTrue();
    assertThat(sentCount()).isZero();
  }

  @Test
  @DisplayName("a declined sign on does not reset the count of failed echoes")
  void declinedWhileSignedOn_keepsEchoFailures() {
    SignOnManager manager = signedOnManager();
    long session = manager.session();
    manager.onEchoResult(session, false);
    manager.onEchoResult(session, false);
    manager.requestSignOn();
    manager.onReply(latestStan(), "94");

    manager.onEchoResult(session, false);

    assertThat(healthCheckHelper.isSignedOn()).isFalse();
    assertThat(sentCount()).isEqualTo(1);
    elapse(RETRY_MS);
    assertThat(sentCount()).isEqualTo(1);
  }

  private SignOnManager signedOnManager() {
    SignOnManager manager = manager(true);
    manager.onConnected(channel);
    manager.onReply(latestStan(), "00");
    sentCount();
    return manager;
  }

  private SignOnManager manager(boolean autoSignOn) {
    IsoMessageProperties properties = new IsoMessageProperties(OutgoingProtocol.REST, null, null,
        new IsoMessageNetworkConfiguration(60_000, 15_000, false, 30_000, autoSignOn, RETRY_MS, 3, 60_000));
    return new SignOnManager(healthCheckHelper, messageFactoryHelper,
        mock(IsoMessageLoggerHelper.class), properties);
  }

  private void elapse(long millis) {
    channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
  }

  private int sentCount() {
    int count = 0;
    for (IsoMessage sent = channel.readOutbound(); sent != null; sent = channel.readOutbound()) {
      sentStans.add(IsoFields.of(sent).stan());
      count++;
    }
    return count;
  }

  private String latestStan() {
    sentCount();
    return sentStans.getLast();
  }
}
