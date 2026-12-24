package de.caritas.cob.userservice.api.service.livechat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.session.AnonymousSessionRegistration;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
@Slf4j
public class LiveChatAcceptance {

  static final Duration KEPT_FOR = Duration.ofSeconds(10);

  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final ConsultantRepository consultantRepository;
  private final AgencyService agencyService;
  private final NewCounsellingDpaPolicy dpaPolicy;

  private final Cache<Question, Optional<LiveChatAcceptBlockedReasonDTO>> answers;

  @Autowired
  public LiveChatAcceptance(
      ConsultantAgencyRepository consultantAgencyRepository,
      ConsultantRepository consultantRepository,
      AgencyService agencyService,
      NewCounsellingDpaPolicy dpaPolicy) {
    this(
        consultantAgencyRepository,
        consultantRepository,
        agencyService,
        dpaPolicy,
        Ticker.systemTicker());
  }

  LiveChatAcceptance(
      ConsultantAgencyRepository consultantAgencyRepository,
      ConsultantRepository consultantRepository,
      AgencyService agencyService,
      NewCounsellingDpaPolicy dpaPolicy,
      Ticker ticker) {
    this.consultantAgencyRepository = consultantAgencyRepository;
    this.consultantRepository = consultantRepository;
    this.agencyService = agencyService;
    this.dpaPolicy = dpaPolicy;
    this.answers =
        Caffeine.newBuilder().expireAfterWrite(KEPT_FOR).maximumSize(10_000).ticker(ticker).build();
  }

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
        .getAll(questions, this::answer)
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
   * Tells the counsellor on each waiting live chat they could not accept why. Other rows stay
   * unmarked, and so does a chat that already belongs to a centre: the topic does not decide it.
   */
  public void markBlocked(Collection<ConsultantSessionResponseDTO> rows, String consultantId) {
    var questions = new IdentityHashMap<ConsultantSessionResponseDTO, Question>();
    for (var enquiry : rows) {
      var session = enquiry.getSession();
      if (session != null
          && isWaitingLiveChat(session)
          && session.getAgencyId() == null
          && session.getTopic() != null
          && session.getTopic().getId() != null) {
        questions.put(enquiry, new Question(consultantId, session.getTopic().getId()));
      }
    }
    // All topics of the page in one read.
    var reasons = answers.getAll(new HashSet<>(questions.values()), this::answer);
    questions.forEach(
        (enquiry, question) -> enquiry.setAcceptBlockedReason(reasons.get(question).orElse(null)));
  }

  private static boolean isWaitingLiveChat(SessionDTO session) {
    return Objects.equals(session.getStatus(), SessionStatus.NEW.getValue())
        && AnonymousSessionRegistration.matches(
            session.getRegistrationType(), session.getPostcode());
  }

  private Map<Question, Optional<LiveChatAcceptBlockedReasonDTO>> answer(
      Set<? extends Question> questions) {
    Map<Question, LiveChatAcceptBlockedReasonDTO> reasons;
    try {
      reasons = read(questions);
    } catch (RuntimeException failure) {
      log.warn("Live chat acceptance not readable: {}", failure.getClass().getSimpleName());
      reasons = Map.of();
    }
    var answered = new HashMap<Question, Optional<LiveChatAcceptBlockedReasonDTO>>();
    for (var question : questions) {
      answered.put(question, Optional.ofNullable(reasons.get(question)));
    }
    return answered;
  }

  private Map<Question, LiveChatAcceptBlockedReasonDTO> read(Set<? extends Question> questions) {
    var consultantIds = questions.stream().map(Question::consultantId).collect(Collectors.toSet());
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

    var agreements = new HashMap<Long, Optional<Boolean>>();
    var blocked = new HashMap<Question, LiveChatAcceptBlockedReasonDTO>();
    for (var question : questions) {
      var ids = centreIds.getOrDefault(question.consultantId(), Set.of());
      var own = ids.stream().map(centres::get).filter(Objects::nonNull).toList();
      var reason =
          LiveChatAcceptanceRule.of(
                  ids,
                  own,
                  question.topicId(),
                  null,
                  tenants.get(question.consultantId()),
                  tenantId -> agreement(tenantId, agreements))
              .blocked();
      if (reason != null) {
        blocked.put(question, reason);
      }
    }
    return blocked;
  }

  private Boolean agreement(Long tenantId, Map<Long, Optional<Boolean>> agreements) {
    return tenantId == null
        ? null
        : agreements
            .computeIfAbsent(
                tenantId, id -> Optional.ofNullable(dpaPolicy.allowsNewCounselling(id)))
            .orElse(null);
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
}
