package com.nantaaditya.sotres.helper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.nantaaditya.sotres.entity.SystemProperties;
import com.nantaaditya.sotres.model.constant.TemplateGroup;
import com.nantaaditya.sotres.model.error.InvalidTemplateException;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.repository.SystemPropertiesRepository;
import com.schibsted.spt.data.jslt.Expression;
import com.schibsted.spt.data.jslt.JsltException;
import com.schibsted.spt.data.jslt.Parser;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Synchronous JSLT transform with a compile-once cache.
 *
 * <p>The cache value is {@code Optional<Expression>}; {@link Optional#empty()} means "no template,
 * pass through" and is cached too, so a selector without a template does not hit the DB per message.
 */
@Log4j2
@Component
public class JsltTransformationHelper {

  private final Cache<String, Optional<Expression>> expressionCache;

  private final SystemPropertiesRepository systemPropertiesRepository;
  private final ObjectMapper objectMapper;

  public JsltTransformationHelper(
      SystemPropertiesRepository systemPropertiesRepository,
      ObjectMapper objectMapper,
      CaffeineCacheHelper caffeineCacheHelper) {
    this.systemPropertiesRepository = systemPropertiesRepository;
    this.objectMapper = objectMapper;

    this.expressionCache = caffeineCacheHelper.createCache(
        "jslt",
        caffeine -> caffeine.removalListener(((key, value, cause) -> {
          if (cause == RemovalCause.SIZE) {
            log.warn(AppLogMessage.message("#JSLT - evicted cache for key={} due to size limit", key));
          }
        }))
    );
  }

  public JsonNode transform(TemplateGroup group, String selector, Object input) {
    Optional<Expression> expression = expressionCache.get(
        cacheKey(group, selector), k -> loadExpression(group, selector));

    if (expression == null || expression.isEmpty()) {
      return toJsonNode(input);
    }
    return apply(expression.get(), input);
  }

  public void evictExpression(TemplateGroup group, String selector) {
    expressionCache.invalidate(cacheKey(group, selector));
    log.info(AppLogMessage.message("#JSLT - evicted cache for group={} selector={}", group.getGroup(), selector));
  }

  public Map<String, String> evictAndReload(String selector) {
    evictExpression(TemplateGroup.CLIENT_SPEC_REQUEST, selector);
    evictExpression(TemplateGroup.CLIENT_SPEC_RESPONSE, selector);

    Map<String, String> templates = new LinkedHashMap<>();
    templates.put(TemplateGroup.CLIENT_SPEC_REQUEST.getGroup(),
        reloadOne(TemplateGroup.CLIENT_SPEC_REQUEST, selector));
    templates.put(TemplateGroup.CLIENT_SPEC_RESPONSE.getGroup(),
        reloadOne(TemplateGroup.CLIENT_SPEC_RESPONSE, selector));
    return templates;
  }

  /**
   * Rewarms the cache for every configured selector. A template that fails to compile is cached as
   * a pass-through, so live traffic keeps flowing, and reported as {@code false} in the result,
   * keyed {@code "<groupId>:<selector>"}.
   */
  public Map<String, Boolean> evictAll() {
    expressionCache.invalidateAll();
    log.info(AppLogMessage.message("#JSLT - evicted all cached expressions"));

    Map<String, Boolean> results = new LinkedHashMap<>();
    for (TemplateGroup group : new TemplateGroup[]{
        TemplateGroup.CLIENT_SPEC_REQUEST, TemplateGroup.CLIENT_SPEC_RESPONSE}) {
      systemPropertiesRepository.findByGroupId(group.getGroup())
          .forEach(sp -> {
            Optional<Expression> compiled = compileQuietly(sp.getGroupId(), sp.getPropertyId(), sp.getPropertyValue());
            expressionCache.put(cacheKey(sp.getGroupId(), sp.getPropertyId()), compiled);
            results.put(cacheKey(sp.getGroupId(), sp.getPropertyId()), compiled.isPresent());
          });
    }
    return results;
  }

  public void validateTemplate(String template) {
    if (template == null || template.isBlank()) {
      throw new InvalidTemplateException("template must not be blank");
    }
    try {
      Parser.compileString(template);
    } catch (JsltException e) {
      throw new InvalidTemplateException("invalid JSLT syntax", e);
    }
  }

  public Map<String, String> getTemplates(String selector) {
    Map<String, String> templates = new LinkedHashMap<>();
    templates.put(TemplateGroup.CLIENT_SPEC_REQUEST.getGroup(),
        Optional.ofNullable(rawTemplate(TemplateGroup.CLIENT_SPEC_REQUEST, selector)).orElse(""));
    templates.put(TemplateGroup.CLIENT_SPEC_RESPONSE.getGroup(),
        Optional.ofNullable(rawTemplate(TemplateGroup.CLIENT_SPEC_RESPONSE, selector)).orElse(""));
    return templates;
  }

  private Optional<Expression> loadExpression(TemplateGroup group, String selector) {
    String template = rawTemplate(group, selector);
    if (template == null || template.isBlank()) {
      log.warn(AppLogMessage.message("#JSLT - no template for group={} selector={}, using pass-through",
          group.getGroup(), selector));
      return Optional.empty();
    }
    return Optional.of(compile(group.getGroup(), selector, template));
  }

  /**
   * Reloads one direction's template. A compile failure is cached as a pass-through but thrown as
   * {@link InvalidTemplateException}, so the operator on the reload endpoint learns it did not take
   * effect.
   */
  private String reloadOne(TemplateGroup group, String selector) {
    String template = rawTemplate(group, selector);
    if (template == null || template.isBlank()) {
      return "";
    }
    Optional<Expression> compiled = compileQuietly(group.getGroup(), selector, template);
    expressionCache.put(cacheKey(group, selector), compiled);
    if (compiled.isEmpty()) {
      throw new InvalidTemplateException(
          "template for group=" + group.getGroup() + " selector=" + selector + " failed to compile");
    }
    return template;
  }

  private Optional<Expression> compileQuietly(String groupId, String selector, String template) {
    try {
      return Optional.of(compile(groupId, selector, template));
    } catch (JsltException e) {
      return Optional.empty();
    }
  }

  private Expression compile(String groupId, String selector, String template) {
    try {
      Expression expression = Parser.compileString(template);
      log.info(AppLogMessage.message("#JSLT - compiled template for group={} selector={}", groupId, selector));
      return expression;
    } catch (JsltException e) {
      log.error(AppLogMessage.message("#JSLT - failed to compile template for group={} selector={}", groupId, selector).error(e));
      throw e;
    }
  }

  /**
   * JSLT only understands Jackson 2 and has no Jackson 3 release (schibsted/jslt#380). This is the
   * one place where the two meet, via a byte round-trip through a private Jackson 2 mapper. Remove
   * it once JSLT supports Jackson 3.
   */
  private static final com.fasterxml.jackson.databind.ObjectMapper JACKSON2_MAPPER =
      buildJackson2Mapper();

  /**
   * Both settings are needed to keep the scale of "1234.50": {@code USE_BIG_DECIMAL_FOR_FLOATS}
   * yields a DecimalNode, and only {@code withExactBigDecimals(true)} stops the default factory
   * from stripping its trailing zeroes.
   */
  private static com.fasterxml.jackson.databind.ObjectMapper buildJackson2Mapper() {
    com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, true);
    mapper.setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));
    return mapper;
  }

  /**
   * The Jackson 3 side of the same problem: the shared mapper strips trailing BigDecimal zeroes, so
   * the re-parse in {@link #toJackson3} uses this local reader instead of reconfiguring the bean.
   */
  private static final ObjectMapper JACKSON3_EXACT_READER = JsonMapper.builder()
      .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
      .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
      .build();

  private JsonNode apply(Expression expression, Object input) {
    com.fasterxml.jackson.databind.JsonNode jackson2Input = toJackson2(toJsonNode(input));
    com.fasterxml.jackson.databind.JsonNode jackson2Result = expression.apply(jackson2Input);
    return toJackson3(jackson2Result);
  }

  private JsonNode toJsonNode(Object input) {
    return (input instanceof JsonNode jsonNode) ? jsonNode : objectMapper.valueToTree(input);
  }

  private com.fasterxml.jackson.databind.JsonNode toJackson2(JsonNode jackson3Node) {
    try {
      return JACKSON2_MAPPER.readTree(objectMapper.writeValueAsBytes(jackson3Node));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("failed to convert Jackson 3 -> Jackson 2 for JSLT", e);
    }
  }

  private JsonNode toJackson3(com.fasterxml.jackson.databind.JsonNode jackson2Node) {
    try {
      return JACKSON3_EXACT_READER.readTree(JACKSON2_MAPPER.writeValueAsBytes(jackson2Node));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("failed to convert Jackson 2 -> Jackson 3 after JSLT", e);
    }
  }

  private String rawTemplate(TemplateGroup group, String selector) {
    return systemPropertiesRepository
        .findByGroupIdAndPropertyId(group.getGroup(), selector)
        .map(SystemProperties::getPropertyValue)
        .orElse(null);
  }

  private String cacheKey(TemplateGroup group, String selector) {
    return group.getGroup() + ":" + selector;
  }

  private String cacheKey(String groupId, String selector) {
    return groupId + ":" + selector;
  }
}
