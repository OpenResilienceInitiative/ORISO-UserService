package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.service.journey.RegistrationAnswersService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** The check-in record of a conversation, for its counsellors (ADR-040 decision 6). */
@RestController
@RequiredArgsConstructor
public class RegistrationAnswersController {

  private final RegistrationAnswersService service;

  @GetMapping({
    "/users/sessions/{sessionId}/registration-answers",
    "/service/users/sessions/{sessionId}/registration-answers"
  })
  public ResponseEntity<Map<String, Object>> registrationAnswers(@PathVariable Long sessionId) {
    return service
        .forSession(sessionId)
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.noContent().build());
  }
}
