package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.IsoCategory;
import com.nantaaditya.sotres.model.constant.RegistryType;
import com.nantaaditya.sotres.model.dto.InboundMessage;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.ClientProperties;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import com.solab.iso8583.IsoMessage;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

/**
 * Decides once what an inbound message is, and completes the correlation of a reply while doing so.
 * Only a response MTI can be a reply, and only the selector list of the active registry type counts.
 * Runs before the hand off to a worker thread, so it must not block.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class InboundClassifier {

  private static final Set<Integer> NETWORK_MTI = Set.of(0x800, 0x810);

  private final SystemPropertiesService systemPropertiesService;
  private final ClientProperties clientProperties;
  private final CorrelationRegistry correlationRegistry;

  public InboundMessage classify(IsoMessage message) {
    if (NETWORK_MTI.contains(message.getType())) {
      return InboundMessage.network();
    }
    if (!IsoFieldHelper.isMTIResponse(message.getType())) {
      return InboundMessage.newRequest();
    }

    boolean responseMode = RegistryType.RESPONSE == clientProperties.getRegistryType();
    // read per message: the cache is filled after startup and reloads must take effect
    ConfigGroup selectors = responseMode
        ? ConfigGroup.REGISTRY_RESPONSE_SELECTOR
        : ConfigGroup.REGISTRY_CALLBACK_SELECTOR;
    if (!ConfigGroup.getList(systemPropertiesService, selectors).contains(IsoFields.of(message).selector())) {
      return InboundMessage.unlistedReply();
    }

    return responseMode
        ? InboundMessage.registryReply(completeForWaitingCaller(message))
        : InboundMessage.callbackReply(correlationRegistry.complete(message));
  }

  // nothing is ever written back for such a reply, so a failure is logged and the reply still observed
  private IsoCategory completeForWaitingCaller(IsoMessage message) {
    try {
      return correlationRegistry.complete(message);
    } catch (Exception e) {
      log.error(AppLogMessage.message("#Transaction - correlation completion failed for RRN {}",
          IsoFields.of(message).rrn()).error(e));
      return null;
    }
  }
}
