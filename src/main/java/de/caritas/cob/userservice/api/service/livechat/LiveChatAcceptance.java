package de.caritas.cob.userservice.api.service.livechat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#3138: which counsellors could not accept a live chat on a topic right now. Only
 * counsellors who could accept it count as available for guests, are notified, and see "Accept".
 *
 * <p>Blocks only on a certain answer. Whatever cannot be read here is decided at acceptance, which
 * reads everything afresh. Guests poll the availability every few seconds, so answers are kept for
 * a moment; a lifted block shows after at most {@link #KEPT_FOR}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LiveChatAcceptance {

  static final Duration KEPT_FOR = Duration.ofSeconds(10);

  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final ConsultantRepository consultantRepository;
  private final AgencyService agencyService;
  private final NewCounsellingDpaPolicy dpaPolicy;

  private final Cache<Question, Optional<LiveChatAcceptBlockedReasonDTO>> answers =
      Caffeine.newBuilder().expireAfterWrite(KEPT_FOR).maximumSize(10_000).build();

  private record Question(String consultantId, Long topicId) {}

  /** The blocked ones of the given counsellors with the reason; the others are left out. */
  public Map<String, LiveChatAcceptBlockedReasonDTO> blocked(
      Collection<String> consultantIds, Long topicId) {
    if (topicId == null || consultantIds == null || consultantIds.isEmpty()) {
      return Map.of();
    }
    var questions =
        consultantIds.stream()
            .filter(Objects::nonNull)
            .map(id -> new Question(id, topicId))
            .collect(Collectors.toSet());
    var blocked = new HashMap<String, LiveChatAcceptBlockedReasonDTO>();
    answers
        .getAll(questions, open -> answer(open, topicId))
        .forEach(
            (question, reason) ->
                reason.ifPresent(value -> blocked.put(question.consultantId(), value)));
    return blocked;
  }

  /** The given counsellors without the blocked ones, in the same order. */
  public List<String> withoutBlocked(List<String> consultantIds, Long topicId) {
    var blocked = blocked(consultantIds, topicId);
    return blocked.isEmpty()
        ? consultantIds
        : consultantIds.stream().filter(id -> !blocked.containsKey(id)).toList();
  }

  /**
   * Tells the counsellor on each waiting live chat they could not accept why. A chat that already
   * belongs to a centre is not decided by the topic, so it stays unmarked.
   */
  public void markBlocked(Collection<ConsultantSessionResponseDTO> enquiries, String consultantId) {
    for (var enquiry : enquiries) {
      var session = enquiry.getSession();
      if (session == null || session.getAgencyId() != null || session.getTopic() == null) {
        continue;
      }
      enquiry.setAcceptBlockedReason(
          blocked(List.of(consultantId), session.getTopic().getId()).get(consultantId));
    }
  }

  private Map<Question, Optional<LiveChatAcceptBlockedReasonDTO>> answer(
      Set<? extends Question> questions, Long topicId) {
    Map<String, LiveChatAcceptBlockedReasonDTO> reasons;
    try {
      reasons =
          read(questions.stream().map(Question::consultantId).collect(Collectors.toSet()), topicId);
    } catch (RuntimeException failure) {
      log.warn(
          "Live chat acceptance for topic {} not readable: {}",
          topicId,
          failure.getClass().getSimpleName());
      reasons = Map.of();
    }
    var answers = new HashMap<Question, Optional<LiveChatAcceptBlockedReasonDTO>>();
    for (var question : questions) {
      answers.put(question, Optional.ofNullable(reasons.get(question.consultantId())));
    }
    return answers;
  }

  private Map<String, LiveChatAcceptBlockedReasonDTO> read(
      Set<String> consultantIds, Long topicId) {
    // One topic queue is shared by all Träger, as in TopicConsultantRoutingService.
    List<ConsultantAgency> relations =
        TenantContext.supplyAcrossTenants(
            () ->
                consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(consultantIds));
    Map<String, Set<Long>> centreIds =
        relations.stream()
            .filter(relation -> relation.getAgencyId() != null)
            .collect(
                Collectors.groupingBy(
                    relation -> relation.getConsultant().getId(),
                    Collectors.mapping(ConsultantAgency::getAgencyId, Collectors.toSet())));
    Map<Long, AgencyDTO> centres = centres(centreIds.values());
    Map<String, Long> tenants =
        TenantContext.supplyAcrossTenants(
                () -> consultantRepository.findAllByIdIn(List.copyOf(consultantIds)))
            .stream()
            .filter(consultant -> consultant.getTenantId() != null)
            .collect(Collectors.toMap(Consultant::getId, Consultant::getTenantId, (a, b) -> a));

    var agreements = new HashMap<Long, Boolean>();
    var blocked = new HashMap<String, LiveChatAcceptBlockedReasonDTO>();
    for (var consultantId : consultantIds) {
      var ids = centreIds.getOrDefault(consultantId, Set.of());
      // Centres missing from the answer are left out, as acceptance does.
      var own = ids.stream().map(centres::get).filter(Objects::nonNull).toList();
      var rule = LiveChatAcceptanceRule.of(own, topicId, null);
      var reason =
          rule.blocked() != null
              ? rule.blocked()
              : agreementMissing(rule, tenants.get(consultantId), agreements);
      if (reason != null) {
        blocked.put(consultantId, reason);
      }
    }
    return blocked;
  }

  private Map<Long, AgencyDTO> centres(Collection<Set<Long>> centreIds) {
    var ids = new HashSet<Long>();
    centreIds.forEach(ids::addAll);
    if (ids.isEmpty()) {
      return Map.of();
    }
    // Across tenants too: AgencyService hides the centres of other Träger from the caller's.
    var centres =
        TenantContext.supplyAcrossTenants(
            () -> agencyService.getAgenciesWithoutCaching(ids.stream().sorted().toList()));
    return centres == null
        ? Map.of()
        : centres.stream()
            .filter(centre -> centre != null && centre.getId() != null)
            .collect(Collectors.toMap(AgencyDTO::getId, Function.identity(), (a, b) -> a));
  }

  /** The AVV of the centre's Träger, or of the counsellor's own when no centre serves the topic. */
  private LiveChatAcceptBlockedReasonDTO agreementMissing(
      LiveChatAcceptanceRule rule, Long consultantTenantId, Map<Long, Boolean> agreements) {
    var tenantIds =
        rule.open().isEmpty()
            ? Collections.singleton(consultantTenantId)
            : rule.open().stream().map(AgencyDTO::getTenantId).collect(Collectors.toSet());
    for (var tenantId : tenantIds) {
      if (tenantId == null) {
        return null;
      }
      var refused =
          agreements.computeIfAbsent(
              tenantId, id -> Boolean.FALSE.equals(dpaPolicy.allowsNewCounselling(id)));
      if (!refused) {
        return null;
      }
    }
    return LiveChatAcceptBlockedReasonDTO.DPA_NEW_COUNSELLING_NOT_ALLOWED;
  }
}
