package com.nantaaditya.sotres.model.dto;

import com.nantaaditya.sotres.model.constant.InboundKind;
import com.nantaaditya.sotres.model.constant.IsoCategory;

/**
 * What an inbound message was found to be. It travels with the message as a value, so one message
 * can never read what was decided about another.
 *
 * @param category how the correlation of a reply ended; {@code EXTERNAL_REQUEST} for anything that
 *     answers nothing of ours, and {@code null} for network messages and for a reply whose
 *     correlation could not be completed
 */
public record InboundMessage(InboundKind kind, IsoCategory category) {

  public static InboundMessage network() {
    return new InboundMessage(InboundKind.NETWORK, null);
  }

  public static InboundMessage newRequest() {
    return new InboundMessage(InboundKind.NEW_REQUEST, IsoCategory.EXTERNAL_REQUEST);
  }

  public static InboundMessage callbackReply(IsoCategory category) {
    return new InboundMessage(InboundKind.CALLBACK_REPLY, category);
  }

  public static InboundMessage registryReply(IsoCategory category) {
    return new InboundMessage(InboundKind.REGISTRY_REPLY, category);
  }

  public static InboundMessage unlistedReply() {
    return new InboundMessage(InboundKind.UNLISTED_REPLY, IsoCategory.EXTERNAL_REQUEST);
  }
}
