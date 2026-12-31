package de.caritas.cob.userservice.api.adapters.web.controller.interceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import de.caritas.cob.userservice.api.adapters.web.dto.MagicLinkConsumeDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PasswordResetConfirmDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

class UnreadableRequestBodyLoggingTest {

  private final MockMvc mockMvc =
      MockMvcBuilders.standaloneSetup(new RegistrationController())
          .setControllerAdvice(new ApiResponseEntityExceptionHandler())
          .build();

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"password\":\"Sommer%ZxRegen\"}",
        "{\"password\":ZxRegen}",
        "{\"password\":\"Sommer\"ZxRegen\"}",
        "{\"agencyId\":\"ZxRegen\"}"
      })
  void unreadableBodyIsRejectedWithoutLoggingItsContent(String body) throws Exception {
    try (var logs = LogbackCaptor.forClass(ApiResponseEntityExceptionHandler.class)) {
      mockMvc
          .perform(post("/registration").contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest());

      assertThat(logs.events()).hasSize(1);
      assertThat(logs.events().stream().map(this::fullText).collect(Collectors.joining()))
          .contains("400")
          .doesNotContain("Z");
    }
  }

  @Test
  void logsDeclaredFieldNamesButNoNamesChosenByTheClient() throws Exception {
    try (var logs = LogbackCaptor.forClass(ApiResponseEntityExceptionHandler.class)) {
      for (var body : List.of("{\"texts\":{\"Zx\":{}}}", "{\"count\":\"Zx\"}")) {
        mockMvc
            .perform(post("/texts").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isBadRequest());
      }

      assertThat(logs.events()).hasSize(2);
      assertThat(fullText(logs.events().get(0))).endsWith("[texts, *]");
      assertThat(fullText(logs.events().get(1))).endsWith("[count]");
    }
  }

  @Test
  void magicLinkRequestDoesNotPrintItsToken() {
    var consume = new MagicLinkConsumeDTO();
    consume.setToken("magic-token-value");

    assertThat(consume.toString()).doesNotContain("magic-token-value");
  }

  @Test
  void passwordResetRequestPrintsNeitherPasswordNorToken() {
    var reset = new PasswordResetConfirmDTO();
    reset.setToken("reset-token-value");
    reset.setNewPassword("new-password-value");

    assertThat(reset.toString()).doesNotContain("reset-token-value", "new-password-value");
  }

  private String fullText(ILoggingEvent event) {
    return event.getFormattedMessage()
        + (event.getThrowableProxy() == null
            ? ""
            : ThrowableProxyUtil.asString(event.getThrowableProxy()));
  }

  record Texts(Map<String, String> texts, Integer count) {}

  // Not static, so the component scan of the integration tests skips it.
  @RestController
  class RegistrationController {

    @PostMapping("/registration")
    void register(@RequestBody UserDTO user) {}

    @PostMapping("/texts")
    void texts(@RequestBody Texts texts) {}
  }
}
