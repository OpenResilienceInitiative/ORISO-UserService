package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAvailabilityDTO;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics.AvailabilityEndpoint;
import de.caritas.cob.userservice.api.service.consultingtype.TopicConsultantRoutingService;
import de.caritas.cob.userservice.api.service.legal.LiveChatCentreGate;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public endpoint reporting whether any consultant is currently available for a given topic, so the
 * anonymous live-chat screen can show the "no counsellor available" alert before an enquiry is
 * created.
 *
 * <p>It reuses {@link TopicConsultantRoutingService} — the exact same routing logic the backend
 * applies when an anonymous enquiry is actually created — so the alert reflects real routing
 * behaviour (topic-assigned, not absent, intersected with online presence when known).
 */
@RestController
@RequiredArgsConstructor
@Slf4j
public class TopicConsultantAvailabilityController {

  private final @NonNull TopicConsultantRoutingService topicConsultantRoutingService;
  private final @NonNull LiveChatDiagnosticMetrics liveChatDiagnosticMetrics;
  private final @NonNull LiveChatCentreGate liveChatCentreGate;

  @GetMapping("/conversations/anonymous/availability")
  public ResponseEntity<ConsultantAvailabilityDTO> getTopicConsultantAvailability(
      @RequestParam Long topicId, @RequestParam(required = false) Integer consultingTypeId) {

    List<String> availableConsultantIds;
    try {
      // Only counsellors who could actually accept count as available (ORISO-Frontend#3076).
      availableConsultantIds =
          liveChatCentreGate.counsellorsWhoMayAccept(
              topicId,
              consultingTypeId,
              topicConsultantRoutingService.findAvailableConsultantIds(topicId));
    } catch (Exception ex) {
      // Still answered as "nobody", the endpoint's contract — but no longer silently (#1270). Only
      // the topic and the exception class are logged: no message, stack trace or user data (KDG).
      log.warn(
          "Live-chat availability lookup failed; reporting nobody live (endpoint=anonymous_door,"
              + " topicId={}, exception={})",
          topicId,
          ex.getClass().getSimpleName());
      liveChatDiagnosticMetrics.recordAvailabilityLookupFailure(
          AvailabilityEndpoint.ANONYMOUS_DOOR);
      availableConsultantIds = List.of();
    }

    return ResponseEntity.ok(
        new ConsultantAvailabilityDTO(
            !availableConsultantIds.isEmpty(), availableConsultantIds.size()));
  }
}
