package com.nantaaditya.sotres.helper;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** Hands the reply to an echo back to whoever sent it, matched on the STAN (DE11). */
@Component
public class EchoTracker {

  private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();

  /** Must be called before the echo is written. Completes with the response code (DE39). */
  public CompletableFuture<String> expect(String stan) {
    CompletableFuture<String> reply = new CompletableFuture<>();
    pending.put(stan, reply);
    return reply;
  }

  public void onReply(String stan, String responseCode) {
    if (stan == null) {
      return;
    }
    CompletableFuture<String> reply = pending.remove(stan);
    if (reply != null) {
      reply.complete(responseCode);
    }
  }

  public void forget(String stan) {
    pending.remove(stan);
  }
}
