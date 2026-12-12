package com.nantaaditya.sotres.api.internal;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nantaaditya.sotres.api.ApiExceptionHandler;
import com.nantaaditya.sotres.helper.ContextHelper;
import com.nantaaditya.sotres.helper.ObservationWrapper;
import com.nantaaditya.sotres.helper.ResponseHelper;
import com.nantaaditya.sotres.helper.TracerHelper;
import com.nantaaditya.sotres.service.internal.EventLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

@DisplayName("EventLogController")
class EventLogControllerTest {

  private EventLogService eventLogService;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    eventLogService = mock(EventLogService.class);
    ResponseHelper responseHelper =
        new ResponseHelper(mock(TracerHelper.class), mock(ContextHelper.class));
    ApiExceptionHandler exceptionHandler =
        new ApiExceptionHandler(new ObjectMapper(), responseHelper,
            mock(ObservationWrapper.class), mock(HttpServletRequest.class));
    EventLogController controller = new EventLogController(eventLogService);
    ReflectionTestUtils.setField(controller, "responseHelper", responseHelper);
    ReflectionTestUtils.setField(controller, "observationWrapper", mock(ObservationWrapper.class));

    mockMvc = MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(exceptionHandler)
        .build();
  }

  @Test
  @DisplayName("DELETE / removes rows older than the given days, down to one")
  void remove_oneDay_isAccepted() throws Exception {
    mockMvc.perform(delete("/internal-api/event_log").param("days", "1"))
        .andExpect(status().isOk());

    verify(eventLogService).remove(1);
  }

  @ParameterizedTest(name = "days={0}")
  @ValueSource(strings = {"0", "-1"})
  @DisplayName("DELETE / rejects a threshold below one day, which would delete everything")
  void remove_daysBelowOne_isRejected(String days) throws Exception {
    mockMvc.perform(delete("/internal-api/event_log").param("days", days))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.response.code").value("900"))
        .andExpect(jsonPath("$.error.violations.days").exists());

    verifyNoInteractions(eventLogService);
  }
}
