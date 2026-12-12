package com.nantaaditya.sotres.model.dto;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

@DisplayName("ContextDTO")
class ContextDTOTest {

  private static ContextDTO decorated(String requestId) {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/sotres/api/payment");
    if (requestId != null) {
      request.addHeader("x-request-id", requestId);
    }
    ContextDTO context = new ContextDTO();
    context.decorateContext(request, "/sotres");
    return context;
  }

  @Test
  @DisplayName("keeps the request id the client sent")
  void getRequestId_headerPresent_isKept() {
    assertThat(decorated("req-001").getRequestId()).isEqualTo("req-001");
  }

  @Test
  @DisplayName("a missing request id is replaced once, and every read sees the same one")
  void getRequestId_headerMissing_isGeneratedOnce() {
    ContextDTO context = decorated(null);

    assertThat(context.getRequestId()).isNotBlank().isEqualTo(context.getRequestId());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  "})
  @DisplayName("a blank request id is treated as missing")
  void getRequestId_headerBlank_isGeneratedOnce(String blank) {
    ContextDTO context = decorated(blank);

    assertThat(context.getRequestId()).isNotBlank().isNotEqualTo(blank)
        .isEqualTo(context.getRequestId());
  }

  @Test
  @DisplayName("two requests without an id do not share one")
  void getRequestId_headerMissing_differsPerRequest() {
    assertThat(decorated(null).getRequestId()).isNotEqualTo(decorated(null).getRequestId());
  }
}
