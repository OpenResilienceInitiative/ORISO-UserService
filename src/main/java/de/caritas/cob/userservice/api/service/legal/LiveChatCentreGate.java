package de.caritas.cob.userservice.api.service.legal;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
  private final ConsultantRepository consultantRepository;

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

  /**
   * The counsellors of the list who could accept a live chat for the topic: availability must not
   * count one whose acceptance is refused for the centre's legal texts or the Träger's AVV. Same
   * order as acceptance ({@code AnonymousEnquiryDepartmentResolver}). As at the door, only a
   * certain answer removes anyone.
   */
  public List<String> counsellorsWhoMayAccept(Long topicId, List<String> consultantIds) {
    if (topicId == null || consultantIds.isEmpty()) {
      return consultantIds;
    }
    Map<String, List<Long>> agencyIdsByConsultant;
    Map<Long, AgencyDTO> centres;
    Map<String, Long> tenantByConsultant;
    try {
      agencyIdsByConsultant =
          TenantContext.supplyAcrossTenants(
              () ->
                  consultantAgencyRepository
                      .findByConsultantIdInAndDeleteDateIsNull(new HashSet<>(consultantIds))
                      .stream()
                      .filter(relation -> relation.getAgencyId() != null)
                      .collect(
                          Collectors.groupingBy(
                              relation -> relation.getConsultant().getId(),
                              Collectors.mapping(
                                  ConsultantAgency::getAgencyId, Collectors.toList()))));
      var allAgencyIds =
          agencyIdsByConsultant.values().stream()
              .flatMap(List::stream)
              .distinct()
              .sorted()
              .toList();
      centres =
          allAgencyIds.isEmpty()
              ? Map.of()
              : TenantContext.supplyAcrossTenants(
                      () -> agencyService.getAgenciesWithoutCaching(allAgencyIds))
                  .stream()
                  .collect(Collectors.toMap(AgencyDTO::getId, centre -> centre));
      tenantByConsultant =
          TenantContext.supplyAcrossTenants(
              () -> {
                var tenants = new HashMap<String, Long>();
                consultantRepository
                    .findAllByIdIn(consultantIds)
                    .forEach(c -> tenants.put(c.getId(), c.getTenantId()));
                return tenants;
              });
    } catch (RuntimeException failure) {
      log.warn(
          "Centres of available counsellors for topic {} not readable: {}",
          topicId,
          failure.getClass().getSimpleName());
      return consultantIds;
    }

    var agreements = new HashMap<Long, Boolean>();
    return consultantIds.stream()
        .filter(
            id ->
                mayAccept(
                    topicId,
                    agencyIdsByConsultant.getOrDefault(id, List.of()),
                    centres,
                    tenantByConsultant.get(id),
                    agreements))
        .toList();
  }

  private boolean mayAccept(
      Long topicId,
      List<Long> agencyIds,
      Map<Long, AgencyDTO> centres,
      Long consultantTenantId,
      Map<Long, Boolean> agreements) {
    if (agencyIds.stream().anyMatch(id -> !centres.containsKey(id))) {
      return true;
    }
    var serving =
        agencyIds.stream().map(centres::get).filter(centre -> serves(centre, topicId)).toList();
    if (serving.isEmpty()) {
      // Accepted without a centre, under the AVV of the counsellor's own Träger.
      return consultantTenantId == null || agreementPermits(consultantTenantId, agreements);
    }
    return serving.stream()
        .filter(centre -> !CentreLegalTextsPolicy.isBlocked(centre, topicId))
        .anyMatch(centre -> agreementPermits(centre.getTenantId(), agreements));
  }

  private boolean agreementPermits(Long tenantId, Map<Long, Boolean> agreements) {
    return agreements.computeIfAbsent(
        tenantId,
        id -> {
          try {
            dpaPolicy.requireForTenant(id);
            return true;
          } catch (CustomValidationHttpStatusException failure) {
            return !HttpStatus.FORBIDDEN.equals(failure.getHttpStatus());
          }
        });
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

  /** The centres of every counsellor of the topic; none when one of them cannot be read. */
  private List<AgencyDTO> centresOfTopicCounsellors(Long topicId) {
    List<Long> agencyIds;
    List<AgencyDTO> agencies;
    try {
      // One topic queue is shared by all Träger, as in TopicConsultantRoutingService.
      agencyIds = TenantContext.supplyAcrossTenants(() -> agencyIdsServing(topicId));
      if (agencyIds.isEmpty()) {
        return List.of();
      }
      var ids = agencyIds;
      // Across tenants too: AgencyService hides the centres of other Träger from the caller's.
      agencies =
          TenantContext.supplyAcrossTenants(() -> agencyService.getAgenciesWithoutCaching(ids));
    } catch (RuntimeException failure) {
      log.warn(
          "Centres for topic {} not readable: {}", topicId, failure.getClass().getSimpleName());
      return List.of();
    }
    if (agencies == null || agencies.size() < agencyIds.size()) {
      // A centre missing from the answer might be a released one.
      return List.of();
    }
    return agencies;
  }

  private static boolean serves(AgencyDTO centre, Long topicId) {
    return !Boolean.TRUE.equals(centre.getOffline())
        && centre.getTopicIds() != null
        && centre.getTopicIds().contains(topicId);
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
