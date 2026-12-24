package de.caritas.cob.userservice.api.service.consultingtype;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics.RoutingOutcome;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics.RoutingStage;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.availability.ConsultantActivityRegistry;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Resolves consultants eligible to receive topic-scoped anonymous live-chat enquiries. */
@Service
@RequiredArgsConstructor
public class TopicConsultantRoutingService {

  private final @NonNull ConsultantTopicRepository consultantTopicRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull ConsultantActivityRegistry consultantActivityRegistry;
  private final @NonNull LiveChatDiagnosticMetrics diagnosticMetrics;
  private final @NonNull LiveChatAcceptance acceptance;

  @Value("${consultant.availability.activeWindowMs:120000}")
  private long activeWindowMs;

  /**
   * Returns consultant IDs assigned to the topic who are not absent. When the platform reports
   * online consultants for the consulting type, the result is intersected with that set.
   */
  /**
   * Consultants currently <em>available</em> to take a new topic-scoped anonymous live chat:
   * assigned to the topic, not absent, seen active (app open) within the configured window, and
   * allowed to accept it ({@link LiveChatAcceptance}, ORISO-Frontend#3138).
   *
   * <p>This is the signal the live-chat UI should display. Unlike {@link
   * #findEligibleConsultantIds} it does not fall back to "everyone assigned" — an empty result
   * means genuinely nobody is reachable right now, which is exactly what the asker needs to know.
   */
  public List<String> findAvailableConsultantIds(Long topicId) {
    if (topicId == null) {
      diagnosticMetrics.recordRouting(RoutingStage.AVAILABILITY, RoutingOutcome.INVALID_TOPIC, 0);
      return Collections.emptyList();
    }

    // Public topic availability is cross-tenant: one Live Chat link feeds a shared topic queue.
    AvailableCandidates candidates =
        TenantContext.supplyAcrossTenants(
            () -> {
              List<String> topicConsultantIds =
                  consultantTopicRepository.findConsultantIdsByTopicId(topicId);
              if (topicConsultantIds.isEmpty()) {
                return new AvailableCandidates(Collections.emptyList(), false);
              }
              return new AvailableCandidates(
                  consultantRepository.findAllByIdIn(topicConsultantIds).stream()
                      .filter(consultant -> consultant != null && !consultant.isAbsent())
                      .map(Consultant::getId)
                      .collect(Collectors.toList()),
                  true);
            });
    if (!candidates.hasAssignments()) {
      diagnosticMetrics.recordRouting(RoutingStage.AVAILABILITY, RoutingOutcome.NO_ASSIGNMENT, 0);
      return Collections.emptyList();
    }

    List<String> activeConsultantIds = candidates.consultantIds();
    if (activeConsultantIds.isEmpty()) {
      diagnosticMetrics.recordRouting(
          RoutingStage.AVAILABILITY, RoutingOutcome.NO_ELIGIBLE_CONSULTANT, 0);
      return Collections.emptyList();
    }

    var presentConsultantIds =
        new ArrayList<>(
            consultantActivityRegistry.filterActiveOrThrow(activeConsultantIds, activeWindowMs));
    var availableConsultantIds = acceptance.withoutBlocked(presentConsultantIds, topicId);
    var outcome = RoutingOutcome.AVAILABLE;
    if (presentConsultantIds.isEmpty()) {
      outcome = RoutingOutcome.AVAILABILITY_EXPIRED;
    } else if (availableConsultantIds.isEmpty()) {
      outcome = RoutingOutcome.ACCEPTANCE_BLOCKED;
    }
    diagnosticMetrics.recordRouting(
        RoutingStage.AVAILABILITY, outcome, availableConsultantIds.size());
    return availableConsultantIds;
  }

  private record AvailableCandidates(List<String> consultantIds, boolean hasAssignments) {}

  public List<String> findEligibleConsultantIds(Long topicId) {
    if (topicId == null) {
      diagnosticMetrics.recordRouting(RoutingStage.ELIGIBILITY, RoutingOutcome.INVALID_TOPIC, 0);
      return Collections.emptyList();
    }

    // Same shared topic queue as availability, so eligibility is cross-tenant too.
    List<String> topicConsultantIds =
        TenantContext.supplyAcrossTenants(
            () -> consultantTopicRepository.findConsultantIdsByTopicId(topicId));
    if (topicConsultantIds.isEmpty()) {
      diagnosticMetrics.recordRouting(RoutingStage.ELIGIBILITY, RoutingOutcome.NO_ASSIGNMENT, 0);
      return Collections.emptyList();
    }

    List<Consultant> consultants =
        TenantContext.supplyAcrossTenants(
            () -> consultantRepository.findAllByIdIn(topicConsultantIds));
    List<String> activeConsultantIds =
        consultants.stream()
            .filter(consultant -> consultant != null && !consultant.isAbsent())
            .map(Consultant::getId)
            .collect(Collectors.toList());

    if (activeConsultantIds.isEmpty()) {
      diagnosticMetrics.recordRouting(
          RoutingStage.ELIGIBILITY, RoutingOutcome.NO_ELIGIBLE_CONSULTANT, 0);
      return Collections.emptyList();
    }

    // Primary signal: real-time Matrix presence of the topic's (non-absent) consultants.
    List<String> candidateMatrixUserIds =
        consultants.stream()
            .filter(consultant -> consultant != null && !consultant.isAbsent())
            .map(Consultant::getMatrixUserId)
            .filter(matrixUserId -> matrixUserId != null && !matrixUserId.isBlank())
            .collect(Collectors.toList());

    Optional<Set<String>> onlineMatrixUserIds =
        candidateMatrixUserIds.isEmpty()
            ? Optional.empty()
            : matrixSynapseService.findOnlineMatrixUserIds(candidateMatrixUserIds);

    if (onlineMatrixUserIds.isPresent()) {
      // Authoritative answer from Matrix — trust it even when empty (genuinely nobody online).
      Set<String> online = onlineMatrixUserIds.get();
      var eligibleConsultantIds =
          consultants.stream()
              .filter(consultant -> consultant != null && !consultant.isAbsent())
              .filter(
                  consultant ->
                      consultant.getMatrixUserId() != null
                          && online.contains(consultant.getMatrixUserId()))
              .map(Consultant::getId)
              .collect(Collectors.toList());
      diagnosticMetrics.recordRouting(
          RoutingStage.ELIGIBILITY,
          eligibleConsultantIds.isEmpty()
              ? RoutingOutcome.NO_ELIGIBLE_CONSULTANT
              : RoutingOutcome.AVAILABLE,
          eligibleConsultantIds.size());
      return eligibleConsultantIds;
    }

    // Presence may be disabled or temporarily unavailable. Assignment remains possible for all
    // non-absent topic consultants; the stricter public availability indicator uses the activity
    // registry in findAvailableConsultantIds.
    diagnosticMetrics.recordRouting(
        RoutingStage.ELIGIBILITY, RoutingOutcome.PRESENCE_UNAVAILABLE, activeConsultantIds.size());
    return activeConsultantIds;
  }
}
