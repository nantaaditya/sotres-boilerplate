package com.nantaaditya.sotres.model.dto;

/** What the reply policy needs to know about a host's answer, whatever protocol carried it. */
public interface HostResult {

  /** The host's own response code, before any mapping. */
  String getResponseCode();

  /** The approval code for DE38, or {@code null} if the host sent none. */
  String getApprovalCode();
}
