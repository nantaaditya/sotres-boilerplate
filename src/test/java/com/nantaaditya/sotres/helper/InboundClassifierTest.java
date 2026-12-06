package com.nantaaditya.sotres.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.constant.RegistryType;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.nantaaditya.sotres.properties.ClientProperties;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("InboundClassifier")
@ExtendWith(MockitoExtension.class)
class InboundClassifierTest {

  @Mock
  private SystemPropertiesService systemPropertiesService;
  @Mock
  private ClientProperties clientProperties;
  @Mock
  private CorrelationRegistry correlationRegistry;
  @InjectMocks
  private InboundClassifier classifier;

  @BeforeEach
  void listEverySelector() {
    list(ConfigGroup.REGISTRY_CALLBACK_SELECTOR, "20.00-QR,21.00-QR");
    list(ConfigGroup.REGISTRY_RESPONSE_SELECTOR, "20.00-QR,21.00-QR");
  }

  private void list(ConfigGroup group, String selectors) {
    lenient().when(systemPropertiesService.getProperty(group, group.getPropertyId())).thenReturn(selectors);
  }

  private void mode(RegistryType type) {
    lenient().when(clientProperties.getRegistryType()).thenReturn(type);
  }

  private static IsoMessage message(int mti, String processingCode) {
    IsoMessage message = new IsoMessage();
    message.setType(mti);
    message.setField(3, IsoType.NUMERIC.value(processingCode, 6));
    message.setField(48, IsoType.LLLVAR.value("PI02QR"));
    return message;
  }

  @ParameterizedTest
  @ValueSource(ints = {0x800, 0x810})
  @DisplayName("a network message is one, without reading any configuration")
  void network(int mti) {
    assertThat(classifier.classify(message(mti, "000000"))).isEqualTo(InboundMessage.network());
    verifyNoInteractions(systemPropertiesService, correlationRegistry);
  }

  @ParameterizedTest
  @ValueSource(ints = {0x200, 0x400, 0x420})
  @DisplayName("a request MTI is a new request, even when its selector is listed")
  void request(int mti) {
    assertThat(classifier.classify(message(mti, "000000"))).isEqualTo(InboundMessage.newRequest());
    verify(correlationRegistry, never()).complete(any());
  }

  @ParameterizedTest
  @EnumSource(value = IsoCategory.class, names = {"SUCCESS", "LATE_RESPONSE", "ORPHAN"})
  @DisplayName("a listed reply in callback mode completes its correlation once")
  void callbackReply(IsoCategory outcome) {
    mode(RegistryType.CALLBACK);
    IsoMessage reply = message(0x210, "000000");
    when(correlationRegistry.complete(reply)).thenReturn(outcome);

    assertThat(classifier.classify(reply)).isEqualTo(InboundMessage.callbackReply(outcome));
    verify(correlationRegistry).complete(reply);
  }

  @Test
  @DisplayName("a listed reply in response mode belongs to the waiting caller")
  void registryReply() {
    mode(RegistryType.RESPONSE);
    IsoMessage reply = message(0x210, "000000");
    when(correlationRegistry.complete(reply)).thenReturn(IsoCategory.SUCCESS);

    assertThat(classifier.classify(reply)).isEqualTo(InboundMessage.registryReply(IsoCategory.SUCCESS));
    verify(correlationRegistry).complete(reply);
  }

  @Test
  @DisplayName("a completion failure in response mode still yields a registry reply")
  void registryReply_completionFails() {
    mode(RegistryType.RESPONSE);
    IsoMessage reply = message(0x210, "000000");
    when(correlationRegistry.complete(reply)).thenThrow(new IllegalStateException("boom"));

    assertThat(classifier.classify(reply)).isEqualTo(InboundMessage.registryReply(null));
  }

  @ParameterizedTest
  @EnumSource(RegistryType.class)
  @DisplayName("a reply on a selector missing from the active list is unlisted")
  void unlistedReply(RegistryType type) {
    mode(type);

    assertThat(classifier.classify(message(0x210, "990000"))).isEqualTo(InboundMessage.unlistedReply());
    verify(correlationRegistry, never()).complete(any());
  }

  @ParameterizedTest
  @EnumSource(RegistryType.class)
  @DisplayName("the list of the other mode does not count")
  void otherModesList_isIgnored(RegistryType type) {
    mode(type);
    list(type == RegistryType.CALLBACK
        ? ConfigGroup.REGISTRY_CALLBACK_SELECTOR : ConfigGroup.REGISTRY_RESPONSE_SELECTOR, "");

    assertThat(classifier.classify(message(0x210, "000000"))).isEqualTo(InboundMessage.unlistedReply());
  }
}
