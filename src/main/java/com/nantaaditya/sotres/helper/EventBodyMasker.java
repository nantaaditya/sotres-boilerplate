package com.nantaaditya.sotres.helper;

import com.google.gson.Gson;
import com.nantaaditya.sotres.properties.LogProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Masks the configured sensitive keys in a JSON body before it is published as an event. */
@Component
@RequiredArgsConstructor
public class EventBodyMasker {

  private final Gson gson;
  private final LogProperties logProperties;

  public String mask(String jsonPayload) {
    return MaskingHelper.maskingJson(gson, logProperties.getSensitiveFields(), jsonPayload);
  }
}
