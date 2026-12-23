package de.caritas.cob.userservice.api.service.legal;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#3068: a live chat belongs to a topic, not to a centre, until a counsellor accepts
 * it. When every centre that could accept it is blocked, the guest is told so at the door instead
 * of waiting in a queue nobody may serve.
 *
 * <p>Refuses only on a certain answer. Whatever cannot be read here is decided at acceptance, where
 * a blocked centre is never bound.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LiveChatCentreGate {

  private final ConsultantTopicRepository consultantTopicRepository;
  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final AgencyService agencyService;

  public void requireServingCentre(Long topicId) {
    if (topicId != null && onlyBlockedCentresServe(topicId)) {
      throw CentreLegalTextsPolicy.refusal();
    }
  }

  private boolean onlyBlockedCentresServe(Long topicId) {
    List<Long> agencyIds;
    List<AgencyDTO> agencies;
    try {
      // One topic queue is shared by all Träger, as in TopicConsultantRoutingService.
      agencyIds = TenantContext.supplyAcrossTenants(() -> agencyIdsServing(topicId));
      if (agencyIds.isEmpty()) {
        return false;
      }
      var ids = agencyIds;
      // Across tenants too: AgencyService hides the centres of other Träger from the caller's.
      agencies =
          TenantContext.supplyAcrossTenants(() -> agencyService.getAgenciesWithoutCaching(ids));
    } catch (RuntimeException failure) {
      log.warn(
          "Legal texts of the centres for topic {} not readable: {}",
          topicId,
          failure.getClass().getSimpleName());
      return false;
    }
    if (agencies == null || agencies.size() < agencyIds.size()) {
      // A centre missing from the answer might be a released one.
      return false;
    }
    var serving =
        agencies.stream()
            .filter(agency -> !Boolean.TRUE.equals(agency.getOffline()))
            .filter(
                agency -> agency.getTopicIds() != null && agency.getTopicIds().contains(topicId))
            .toList();
    return !serving.isEmpty()
        && serving.stream().allMatch(agency -> CentreLegalTextsPolicy.isBlocked(agency, topicId));
  }

  private List<Long> agencyIdsServing(Long topicId) {
    var consultantIds = consultantTopicRepository.findConsultantIdsByTopicId(topicId);
    if (consultantIds.isEmpty()) {
      return List.of();
    }
    List<ConsultantAgency> relations =
        consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(
            new HashSet<>(consultantIds));
    return relations.stream()
        .map(ConsultantAgency::getAgencyId)
        .filter(Objects::nonNull)
        .distinct()
        .sorted()
        .toList();
  }
}
