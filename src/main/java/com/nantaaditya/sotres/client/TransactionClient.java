package com.nantaaditya.sotres.client;

import com.google.gson.Gson;
import com.nantaaditya.sotres.helper.DateTimeHelper;
import com.nantaaditya.sotres.helper.JsltTransformationHelper;
import com.nantaaditya.sotres.helper.MaskingHelper;
import com.nantaaditya.sotres.helper.ObservationHelper;
import com.nantaaditya.sotres.helper.RestSender;
import com.nantaaditya.sotres.helper.RetryTemplateHelper;
import com.nantaaditya.sotres.model.constant.ApiResponseCode;
import com.nantaaditya.sotres.model.constant.ConfigGroup;
import com.nantaaditya.sotres.model.constant.ExternalFeatureConstant;
import com.nantaaditya.sotres.model.constant.HeaderConstant;
import com.nantaaditya.sotres.model.constant.ObservationConstant;
import com.nantaaditya.sotres.model.constant.TemplateGroup;
import com.nantaaditya.sotres.model.dto.RequestContext;
import com.nantaaditya.sotres.model.dto.ResponseContext;
import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.properties.ClientProperties;
import com.nantaaditya.sotres.properties.LogProperties;
import com.nantaaditya.sotres.properties.embedded.ClientConfiguration;
import com.nantaaditya.sotres.service.internal.SystemPropertiesService;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.zalando.logbook.Logbook;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Log4j2
@Component
public class TransactionClient extends BaseClient {

  private final SystemPropertiesService systemPropertiesService;
  private final JsltTransformationHelper jsltTransformationHelper;
  private final ObjectMapper objectMapper;
  private final ClientProperties clientProperties;
  private final ClientConfiguration clientConfiguration;
  private final RestSender restSender;
  private final ObservationRegistry observationRegistry;
  private final Gson gson;
  private final LogProperties logProperties;

  @Value("${spring.application.name}")
  private String applicationName;

  private static final String CLIENT_NAME = "transaction";
  private static final String REQUEST = "request";
  private static final String RESPONSE = "response";
  private static final ParameterizedTypeReference<JsonNode> JSON_NODE =
      new ParameterizedTypeReference<>() {};

  public TransactionClient(SystemPropertiesService systemPropertiesService,
      JsltTransformationHelper jsltTransformationHelper,
      ObjectMapper objectMapper,
      Logbook logbook,
      ClientProperties clientProperties,
      RetryTemplateHelper retryTemplateHelper,
      ObservationRegistry observationRegistry,
      Gson gson,
      LogProperties logProperties
  ) {

    this.systemPropertiesService = systemPropertiesService;
    this.jsltTransformationHelper = jsltTransformationHelper;
    this.objectMapper = objectMapper;
    this.clientProperties = clientProperties;
    this.clientConfiguration = this.clientProperties.getConfiguration(CLIENT_NAME);
    this.restSender = createRestSender(
        CLIENT_NAME,
        logbook,
        this.clientConfiguration,
        retryTemplateHelper.getRetryTemplate(CLIENT_NAME),
        retryTemplateHelper.getRetryConfiguration(CLIENT_NAME)
    );
    this.observationRegistry = observationRegistry;
    this.gson = gson;
    this.logProperties = logProperties;

    log.info(AppLogMessage.message(
        "#Client - create transaction client with configuration: hostname {}, connect time out {}ms, read time out {}ms",
        this.clientConfiguration.hostname(),
        this.clientConfiguration.clientConnectTimeOut(),
        this.clientConfiguration.clientReadTimeOut()
        )
    );
  }

  public <R extends RequestContext> ResponseContext send(R requestContext) {
    String selector = requestContext.getSelector();
    String apiPath = getPath(requestContext);

    Observation observation = Observation.start(ObservationConstant.API_EXTERNAL.getName(), observationRegistry);
    String featureConstant = ExternalFeatureConstant.getFeature(HttpMethod.POST.name(), apiPath);
    ObservationHelper.createTransactionContext(observation, requestContext.getRrn(), featureConstant);

    try {
      JsonNode transformedRequestBody = jsltTransformationHelper.transform(
          TemplateGroup.CLIENT_SPEC_REQUEST,
          selector,
          requestContext
      );

      ObservationHelper.publishEvent(observation, REQUEST, maskedJson(transformedRequestBody));

      JsonNode rawResponse = restSender.executeWithRetry(
          HttpMethod.POST,
          apiPath,
          buildHeaders(requestContext),
          transformedRequestBody,
          JSON_NODE,
          CLIENT_NAME
      )
          .getBody();
      ObservationHelper.publishEvent(observation, RESPONSE, maskedJson(rawResponse));

      JsonNode normalized = jsltTransformationHelper.transform(
          TemplateGroup.CLIENT_SPEC_RESPONSE,
          selector,
          rawResponse
      );
      ResponseContext responseContext = objectMapper.treeToValue(normalized, ResponseContext.class);
      ObservationHelper.observeResponse(observation, responseContext.getResponseCode(), null);
      return responseContext;
    } catch (RuntimeException e) {
      observeFailure(observation, e);
      throw e;
    } catch (Exception e) {
      observeFailure(observation, e);
      throw new IllegalStateException(e);
    } finally {
      observation.stop();
    }
  }

  private void observeFailure(Observation observation, Exception e) {
    ObservationHelper.observeResponse(observation, ApiResponseCode.INTERNAL_ERROR.getCode(), e);
  }

  private HttpHeaders buildHeaders(RequestContext requestContext) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.setAccept(List.of(MediaType.APPLICATION_JSON));
    headers.set(HeaderConstant.CLIENT_ID.getHeader(), applicationName);
    headers.set(HeaderConstant.REQUEST_ID.getHeader(), requestContext.getRrn());
    headers.set(HeaderConstant.REQUEST_TIME.getHeader(), DateTimeHelper.getDateInFormat(
        ZonedDateTime.now(ZoneId.systemDefault()), DateTimeHelper.ISO_8601_GMT7_FORMAT)
    );
    return headers;
  }

  private String toJson(JsonNode jsonNode) {
    try {
      return objectMapper.writeValueAsString(jsonNode);
    } catch (Exception e) {
      log.error(AppLogMessage.message("#Transaction - failed to convert json node to string").error(e));
      return null;
    }
  }

  // events reach logs and trace backends, so they never carry the PAN in clear
  private String maskedJson(JsonNode jsonNode) {
    return MaskingHelper.maskingJson(gson, logProperties.getSensitiveFields(), toJson(jsonNode));
  }

  private String getPath(RequestContext requestContext) {
    return ConfigGroup.getMap(systemPropertiesService, ConfigGroup.PATH_MAPPING)
        .get(requestContext.getSelector());
  }
}
