package de.caritas.cob.userservice.api.service.legal;

import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptanceRule;
import de.caritas.cob.userservice.api.service.livechat.LiveChatCentres;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#3068, #3076: a live chat belongs to a topic, not to a centre, until a counsellor
 * accepts it. When no counsellor of the topic may accept it, for want of their centre's own legal
 * texts or of the Träger's AVV, the guest is told so at the door instead of waiting in a queue
 * nobody may serve. One counsellor who may is enough, whichever Träger the link belongs to.
 *
 * <p>Asks {@link LiveChatAcceptanceRule} for each counsellor on their own, as acceptance does: a
 * blocked centre of one counsellor says nothing about another who accepts without a centre.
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
  private final ConsultantRepository consultantRepository;
  private final AgencyService agencyService;
  private final NewCounsellingDpaPolicy dpaPolicy;

  /** The counsellors of a topic who are not deleted, their centres by counsellor, the centres. */
  private record Counsellors(
      List<Consultant> all, Map<String, Set<Long>> centreIds, LiveChatCentres centres) {}

  public void requireServingCentre(Long topicId) {
    if (topicId == null) {
      return;
    }
    Counsellors counsellors;
    try {
      // One topic queue is shared by all Träger, as in TopicConsultantRoutingService. AgencyService
      // too hides the centres of other Träger from the caller's.
      counsellors = TenantContext.supplyAcrossTenants(() -> counsellorsOf(topicId));
    } catch (RuntimeException failure) {
      log.warn(
          "Counsellors for topic {} not readable: {}", topicId, failure.getClass().getSimpleName());
      return;
    }

    var reasons = EnumSet.noneOf(LiveChatAcceptBlockedReasonDTO.class);
    var agreements = new HashMap<Long, Optional<Boolean>>();
    for (var counsellor : counsellors.all()) {
      var rule =
          LiveChatAcceptanceRule.of(
              counsellors.centreIds().getOrDefault(counsellor.getId(), Set.of()),
              counsellors.centres(),
              topicId,
              null,
              counsellor.getTenantId(),
              tenantId ->
                  agreements
                      .computeIfAbsent(tenantId, id -> Optional.ofNullable(allowsNewWork(id)))
                      .orElse(null));
      if (rule.blocked() == null) {
        // This counsellor may accept, or an unreadable centre leaves it to acceptance.
        return;
      }
      reasons.add(rule.blocked());
    }
    refuse(reasons);
  }

  /** The reason closest to an open chat wins. Only inactive centres are no refusal at the door. */
  private static void refuse(Set<LiveChatAcceptBlockedReasonDTO> reasons) {
    if (reasons.contains(LiveChatAcceptBlockedReasonDTO.DPA_NEW_COUNSELLING_NOT_ALLOWED)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.DPA_NEW_COUNSELLING_NOT_ALLOWED, HttpStatus.FORBIDDEN);
    }
    if (reasons.contains(LiveChatAcceptBlockedReasonDTO.CENTRE_LEGAL_TEXTS_MISSING)) {
      throw CentreLegalTextsPolicy.refusal();
    }
  }

  /** Whether the AVV of the Träger permits new counselling, {@code null} when it is unreadable. */
  private Boolean allowsNewWork(Long tenantId) {
    try {
      dpaPolicy.requireForTenant(tenantId);
      return true;
    } catch (CustomValidationHttpStatusException failure) {
      return HttpStatus.FORBIDDEN.equals(failure.getHttpStatus()) ? Boolean.FALSE : null;
    }
  }

  private Counsellors counsellorsOf(Long topicId) {
    var assigned = Set.copyOf(consultantTopicRepository.findConsultantIdsByTopicId(topicId));
    if (assigned.isEmpty()) {
      return new Counsellors(List.of(), Map.of(), new LiveChatCentres(Map.of(), Set.of()));
    }
    var counsellors = consultantRepository.findByIdInAndDeleteDateIsNull(assigned);
    var centreIds =
        centreIdsByCounsellor(
            counsellors.stream().map(Consultant::getId).collect(Collectors.toSet()));
    var ids = centreIds.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
    return new Counsellors(counsellors, centreIds, LiveChatCentres.read(agencyService, ids));
  }

  private Map<String, Set<Long>> centreIdsByCounsellor(Set<String> consultantIds) {
    List<ConsultantAgency> relations =
        consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(consultantIds);
    return relations.stream()
        .filter(relation -> relation.getAgencyId() != null)
        .collect(
            Collectors.groupingBy(
                relation -> relation.getConsultant().getId(),
                Collectors.mapping(ConsultantAgency::getAgencyId, Collectors.toSet())));
  }
}
