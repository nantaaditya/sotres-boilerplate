package com.nantaaditya.sotres.model.dto;

import com.nantaaditya.sotres.model.logger.AppLogMessage;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;

/**
 * DE48 as a sequence of two character tag, two digit length and value. There is one parser with two
 * ways of failing: {@link #parse} throws, for callers that need the content, and
 * {@link #tagsOrEmpty} reads an unparsable value as no tags at all, for routing, because network
 * messages carry something else there and must not be dropped.
 */
@Log4j2
public final class AdditionalData {

  private static final int TAG_LENGTH = 2;
  private static final int LENGTH_SIZE = 2;
  private static final String PRODUCT_INDICATOR = "PI";

  private AdditionalData() { }

  /**
   * @return the tags in wire order, empty when {@code raw} is {@code null}
   * @throws NumberFormatException when a length is not a number
   * @throws IndexOutOfBoundsException when {@code raw} ends inside a tag, a length or a value
   */
  public static Map<String, String> parse(String raw) {
    Map<String, String> tags = new LinkedHashMap<>();
    if (raw == null) {
      return tags;
    }
    int i = 0;
    while (i < raw.length()) {
      String tag = raw.substring(i, i + TAG_LENGTH);
      i += TAG_LENGTH;
      int valueLength = Integer.parseInt(raw.substring(i, i + LENGTH_SIZE));
      i += LENGTH_SIZE;
      tags.put(tag, raw.substring(i, i + valueLength));
      i += valueLength;
    }
    return tags;
  }

  public static Map<String, String> tagsOrEmpty(String raw) {
    try {
      return parse(raw);
    } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
      log.debug(AppLogMessage.message("#Selector - DE48 is not TLV, ignored").error(e));
      return Map.of();
    }
  }

  /** The {@code PI} tag, or {@code fallback} when DE48 has none or cannot be parsed. */
  public static String productIndicator(String raw, String fallback) {
    return tagsOrEmpty(raw).getOrDefault(PRODUCT_INDICATOR, fallback);
  }

  public static String pack(Map<String, String> tags) {
    StringBuilder packed = new StringBuilder();
    for (Entry<String, String> tag : tags.entrySet()) {
      packed.append(tag.getKey())
          .append(StringUtils.leftPad(String.valueOf(tag.getValue().length()), LENGTH_SIZE, '0'))
          .append(tag.getValue());
    }
    return packed.toString();
  }
}
