package com.nantaaditya.sotres.helper;

import com.nantaaditya.sotres.model.logger.AppLogMessage;
import com.nantaaditya.sotres.model.logger.JsonLogHttpRequest;
import com.nantaaditya.sotres.model.logger.JsonLogHttpResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.log4j.Log4j2;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.zalando.logbook.Correlation;
import org.zalando.logbook.HttpLogWriter;
import org.zalando.logbook.Precorrelation;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Log4j2
public class ApiLogbookWriter implements HttpLogWriter {

  private static final String PROTOCOL = "protocol";

  private final ObjectMapper mapper;

  public ApiLogbookWriter(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  @Override
  public void write(Precorrelation precorrelation, String request) throws IOException {
    try {
      Map<String, Object> content = mapper.readValue(request, LinkedHashMap.class);
      String method = (String) content.get("method");
      String url = (String) content.get("uri");
      MultiValueMap<String, String> headers = getHeaders(content);
      Object body = getBody(content.get("body"));
      JsonLogHttpRequest jsonLogHttpRequest = new JsonLogHttpRequest(
          method,
          url,
          headers,
          body
      );

      Map<String, Object> additionalData = new LinkedHashMap<>();
      additionalData.put("type", "request");
      additionalData.put("correlation", precorrelation.getId());
      additionalData.put(PROTOCOL, content.get(PROTOCOL));

      log.info(AppLogMessage.message("#API: request")
          .httpRequest(jsonLogHttpRequest)
          .additionalData(additionalData));
    } catch (Exception e) {
      log.error(AppLogMessage.message("#API: request").error(e));
    }
  }

  @Override
  public void write(Correlation correlation, String response) throws IOException {
    try {
      Map<String, Object> content = mapper.readValue(response, LinkedHashMap.class);
      int status = (int) content.get("status");
      int duration =  (int) content.get("duration");
      MultiValueMap<String, String> headers = getHeaders(content);
      Object body = getBody(content.get("body"));
      JsonLogHttpResponse jsonLogHttpResponse = new JsonLogHttpResponse(
          null,
          null,
          String.valueOf(status),
          String.format("%s ms", duration),
          headers,
          body
      );

      Map<String, Object> additionalData = new LinkedHashMap<>();
      additionalData.put("type", "response");
      additionalData.put("correlation", correlation.getId());
      additionalData.put(PROTOCOL, content.get(PROTOCOL));

      log.info(AppLogMessage.message("#API: response")
          .httpResponse(jsonLogHttpResponse)
          .additionalData(additionalData));
    } catch (Exception e) {
      log.error(AppLogMessage.message("#API: response").error(e));
    }
  }

  private MultiValueMap<String, String> getHeaders(Map<String, Object> content) {
    Map<String, List<String>> headers = mapper.convertValue(content.get("headers"), new TypeReference<Map<String, List<String>>>() {});
    MultiValueMap<String, String> multiValueMap = new LinkedMultiValueMap<>();
    for (String key : headers.keySet()) {
      multiValueMap.put(key, headers.get(key));
    }
    return multiValueMap;
  }

  private Object getBody(Object body) {
    try {
      if (body == null) {
        return null;
      }

      if (body instanceof JsonNode node) {
        return mapper.convertValue(node, Map.class);
      }

      if (body instanceof String str) {
        return mapper.readValue(str, Map.class);
      }

      return mapper.convertValue(body, Map.class);
    } catch (Exception e) {
      return body;
    }
  }
}