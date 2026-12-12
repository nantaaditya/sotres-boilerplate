package com.nantaaditya.sotres.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;

import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.properties.LogProperties;
import com.nantaaditya.sotres.support.LogCapture;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.actuate.web.exchanges.HttpExchange;

@DisplayName("TraceLogConfiguration")
@ExtendWith(MockitoExtension.class)
class TraceLogConfigurationTest {

  @Mock
  private LogProperties logProperties;
  @Mock
  private TracerHelper tracerHelper;
  @Mock
  private HttpExchange trace;
  @Mock
  private HttpExchange.Request request;
  @Mock
  private HttpExchange.Response response;

  private TraceLogConfiguration config;

  @BeforeEach
  void setUp() {
    config = new TraceLogConfiguration(logProperties, tracerHelper);
  }

  @Test
  @DisplayName("findAll is empty: exchanges are logged, never kept for the actuator endpoint")
  void findAll_isEmpty() {
    assertThat(config.findAll()).isEmpty();
  }

  @Test
  @DisplayName("add returns early when trace log is disabled")
  void add_whenTraceLogDisabled_returnsEarly() {
    when(trace.getRequest()).thenReturn(request);
    when(trace.getResponse()).thenReturn(response);
    when(logProperties.enableTraceLog()).thenReturn(false);

    config.add(trace);

    assertThat(config.findAll()).isEmpty();
  }

  @Test
  @DisplayName("add returns early when path is in ignored list")
  void add_whenPathIgnored_returnsEarly() {
    when(trace.getRequest()).thenReturn(request);
    when(trace.getResponse()).thenReturn(response);
    when(logProperties.enableTraceLog()).thenReturn(true);
    when(request.getUri()).thenReturn(URI.create("http://localhost/actuator/health"));
    when(logProperties.isIgnoredPath("/actuator/health")).thenReturn(true);

    config.add(trace);

    assertThat(config.findAll()).isEmpty();
  }

  @Test
  @DisplayName("add logs the request headers and the response headers, each from its own side")
  void add_whenEnabledAndPathNotIgnored_logsBothSides() {
    when(trace.getRequest()).thenReturn(request);
    when(trace.getResponse()).thenReturn(response);
    when(trace.getTimeTaken()).thenReturn(Duration.ofMillis(100));
    when(logProperties.enableTraceLog()).thenReturn(true);
    when(request.getUri()).thenReturn(URI.create("http://localhost/api/payment"));
    when(request.getHeaders()).thenReturn(Map.of(
        "x-client-id", List.of("acquirer"), "user-agent", List.of("curl")));
    when(response.getHeaders()).thenReturn(Map.of(
        "x-response-time", List.of("2026-12-10"), "content-type", List.of("application/json")));
    when(request.getMethod()).thenReturn("POST");
    when(response.getStatus()).thenReturn(200);
    when(logProperties.isIgnoredPath("/api/payment")).thenReturn(false);

    try (LogCapture logs = LogCapture.start(TraceLogConfiguration.class)) {
      config.add(trace);

      await().untilAsserted(() -> assertThat(logs.appMessages())
          .anySatisfy(message -> {
            assertThat(message.getHttpRequest().headers()).containsOnlyKeys("x-client-id");
            assertThat(message.getHttpResponse().headers()).containsOnlyKeys("x-response-time");
          }));
    }
    assertThat(config.findAll()).isEmpty();
  }
}
