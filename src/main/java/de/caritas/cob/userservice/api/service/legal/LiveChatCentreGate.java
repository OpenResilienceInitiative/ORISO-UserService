package de.caritas.cob.userservice.api.service.legal;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.livechat.LiveChatCentres;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#3068, #3076: a live chat belongs to a topic, not to a centre, until a counsellor
 * accepts it. When no centre may accept it, for want of its own legal texts or of its Träger's AVV,
 * the guest is told so at the door instead of waiting in a queue nobody may serve. One centre that
 * may is enough, whichever Träger the link belongs to.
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
  private final NewCounsellingDpaPolicy dpaPolicy;

  public void requireServingCentre(Long topicId) {
    if (topicId == null) {
      return;
    }
    var centres = centresOfTopicCounsellors(topicId);
    var serving = centres.stream().filter(centre -> serves(centre, topicId)).toList();
    var blocked =
        serving.stream()
            .filter(centre -> CentreLegalTextsPolicy.isBlocked(centre, topicId))
            .toList();
    if (!serving.isEmpty() && blocked.size() == serving.size()) {
      throw CentreLegalTextsPolicy.refusal();
    }
    // Not only the serving centres: a counsellor whose centre does not serve the topic accepts
    // without a centre, under the AVV of the same Träger.
    requireOneAgreement(
        centres.stream()
            .filter(centre -> !blocked.contains(centre))
            .map(AgencyDTO::getTenantId)
            .distinct()
            .toList());
  }

  /** One Träger whose AVV permits new counselling is enough, or one whose AVV cannot be read. */
  private void requireOneAgreement(List<Long> tenantIds) {
    CustomValidationHttpStatusException refusal = null;
    for (var tenantId : tenantIds) {
      try {
        dpaPolicy.requireForTenant(tenantId);
        return;
      } catch (CustomValidationHttpStatusException failure) {
        if (!HttpStatus.FORBIDDEN.equals(failure.getHttpStatus())) {
          return;
        }
        refusal = failure;
      }
    }
    if (refusal != null) {
      throw refusal;
    }
  }

  /**
   * The centres of every counsellor of the topic; none when one of them cannot be read. A centre
   * that no longer exists is left out, as at acceptance.
   */
  private List<AgencyDTO> centresOfTopicCounsellors(Long topicId) {
    Map<String, Set<Long>> centreIds;
    LiveChatCentres centres;
    try {
      // One topic queue is shared by all Träger, as in TopicConsultantRoutingService.
      centreIds = TenantContext.supplyAcrossTenants(() -> centreIdsByCounsellor(topicId));
      var ids = centreIds.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
      // Across tenants too: AgencyService hides the centres of other Träger from the caller's.
      centres = TenantContext.supplyAcrossTenants(() -> LiveChatCentres.read(agencyService, ids));
    } catch (RuntimeException failure) {
      log.warn(
          "Centres for topic {} not readable: {}", topicId, failure.getClass().getSimpleName());
      return List.of();
    }
    var known = centres.known();
    if (!centres.unreadable().isEmpty()
        // A counsellor left without any centre accepts without one, under the AVV of their own
        // Träger, which is not known here.
        || centreIds.values().stream()
            .anyMatch(own -> own.stream().noneMatch(known::containsKey))) {
      return List.of();
    }
    return List.copyOf(known.values());
  }

  private static boolean serves(AgencyDTO centre, Long topicId) {
    return !Boolean.TRUE.equals(centre.getOffline())
        && centre.getTopicIds() != null
        && centre.getTopicIds().contains(topicId);
  }

  private Map<String, Set<Long>> centreIdsByCounsellor(Long topicId) {
    var consultantIds = consultantTopicRepository.findConsultantIdsByTopicId(topicId);
    if (consultantIds.isEmpty()) {
      return Map.of();
    }
    List<ConsultantAgency> relations =
        consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(
            new HashSet<>(consultantIds));
    return relations.stream()
        .filter(relation -> relation.getAgencyId() != null)
        .collect(
            Collectors.groupingBy(
                relation -> relation.getConsultant().getId(),
                Collectors.mapping(ConsultantAgency::getAgencyId, Collectors.toSet())));
  }
}
