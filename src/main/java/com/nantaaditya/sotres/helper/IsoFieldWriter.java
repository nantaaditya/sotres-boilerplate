package com.nantaaditya.sotres.helper;

import com.solab.iso8583.IsoMessage;
import com.solab.iso8583.IsoType;
import com.solab.iso8583.IsoValue;
import com.solab.iso8583.parse.FieldParseInfo;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Writes handler-supplied fields into the reply, typed and sized by the packager definition for the
 * reply's message type. All fields are checked first, so a refusal leaves the reply untouched.
 */
@Component
@RequiredArgsConstructor
public class IsoFieldWriter {

  private static final Set<Integer> RESERVED = Set.of(38, 39);

  private final MessageFactoryHelper messageFactoryHelper;

  /**
   * @throws IllegalArgumentException when a field is reserved, undefined, too long or not of its type
   */
  public void write(IsoMessage reply, Map<Integer, String> fields) {
    if (fields == null || fields.isEmpty()) {
      return;
    }

    Map<Integer, IsoValue<?>> values = new TreeMap<>();
    fields.forEach((field, value) -> values.put(field, toValue(reply.getType(), field, value)));
    values.forEach(reply::setField);
  }

  private IsoValue<?> toValue(int mti, int field, String value) {
    FieldParseInfo definition = definitionFor(mti, field);
    requireFits(field, value, definition);
    return typed(field, value, definition);
  }

  private FieldParseInfo definitionFor(int mti, int field) {
    if (RESERVED.contains(field)) {
      throw new IllegalArgumentException("DE" + field + " is set by the approval code and the response code");
    }
    return messageFactoryHelper.fieldDefinition(mti, field)
        .orElseThrow(() -> new IllegalArgumentException(
            "DE" + field + " is not defined for message type " + String.format("%04x", mti)));
  }

  private static void requireFits(int field, String value, FieldParseInfo definition) {
    if (value == null) {
      throw new IllegalArgumentException("DE" + field + " has no value");
    }
    int limit = maxLength(definition);
    if (value.length() > limit) {
      throw new IllegalArgumentException("DE" + field + " is longer than " + limit);
    }
  }

  private static IsoValue<?> typed(int field, String value, FieldParseInfo definition) {
    IsoType type = definition.getType();
    return switch (type) {
      case ALPHA -> type.value(value, definition.getLength());
      case NUMERIC -> {
        if (!value.chars().allMatch(c -> c >= '0' && c <= '9')) {
          throw new IllegalArgumentException("DE" + field + " takes digits only");
        }
        yield type.value(value, definition.getLength());
      }
      case LLVAR, LLLVAR -> type.value(value);
      default -> throw new IllegalArgumentException("DE" + field + " has a type that is not supported: " + type);
    };
  }

  // j8583 keeps no declared maximum for LLVAR/LLLVAR, only what the length prefix can hold
  private static int maxLength(FieldParseInfo definition) {
    return switch (definition.getType()) {
      case LLVAR -> 99;
      case LLLVAR -> 999;
      default -> definition.getLength();
    };
  }
}
