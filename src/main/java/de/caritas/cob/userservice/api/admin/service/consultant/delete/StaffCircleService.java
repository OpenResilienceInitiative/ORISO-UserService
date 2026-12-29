package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.archive.PendingCircleDeletionService;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrence;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceProjector;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What happens to the self-help circles and internal team chats of a counsellor whose account an
 * admin deletes at once (decided 2026-12-23 and 2026-12-24, ORISO-Frontend#2974, ADR-049). The
 * delete dialog lists them and proposes a colleague for each; the admin's answer names every one
 * and what happens to it. The account is only deleted when that answer covers exactly what the
 * counsellor owns at that moment, so nothing goes without a decision.
 *
 * <p>"Circle" in the names below stands for both; {@link CircleKind} tells them apart. A
 * members-only team chat is private: only a colleague who already takes part can take it over, and
 * where the admin can pick nobody it is not listed. It then goes the way it always went, to the
 * next participant ({@code MembersOnlyRevocation}).
 */
@Service
@RequiredArgsConstructor
public class StaffCircleService {

  /** Far enough for every series; the projection stops at the first date it finds. */
  private static final int DATE_HORIZON_YEARS = 20;

  public enum CircleAction {
    TAKE_OVER,
    DELETE
  }

  public enum CircleKind {
    CIRCLE,
    TEAM_CHAT
  }

  /** {@code newOwnerId} belongs to {@link CircleAction#TAKE_OVER} only. */
  public record CircleDecision(Long circleId, CircleAction action, String newOwnerId) {}

  public record NewOwner(String id, String firstName, String lastName) {}

  public record CircleView(
      Long id,
      CircleKind kind,
      String topic,
      LocalDateTime nextDate,
      String proposedNewOwnerId,
      List<NewOwner> newOwners) {}

  /**
   * {@code archivedCircles} were deleted by the counsellor before and wait until {@code
   * archivedUntil} at the latest; the account's data stays with them until then.
   */
  public record Preview(
      StaffCircleRule rule,
      List<CircleView> circles,
      int archivedCircles,
      LocalDateTime archivedUntil) {}

  /** The checked answer of the admin: circle ids to new owners, with every row locked. */
  public record Plan(
      Consultant leaving,
      Map<Long, String> takeovers,
      List<Long> deletions,
      LocalDateTime archivedUntil) {}

  /** A circle or team chat that now belongs to somebody else. */
  public record HandedOver(Long id, CircleKind kind, String roomId, String newOwnerId) {}

  /** What was done, to tell the people concerned once it has committed. */
  public record Outcome(List<Chat> deletedCircles, List<HandedOver> handedOver) {}

  private final ConsultantPictureStore consultantRows;
  private final ChatRepository chatRepository;
  private final ChatAgencyRepository chatAgencyRepository;
  private final ChatOccurrenceExceptionRepository occurrenceExceptions;
  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final GroupChatParticipantRepository participantRepository;
  private final SessionRepository sessionRepository;
  private final DeletionSettingsService deletionSettingsService;
  private final CircleTakeoverService circleTakeoverService;
  private final PendingCircleDeletionService pendingCircleDeletionService;
  private final AdminScope adminScope;
  private final AuthenticatedUser authenticatedUser;
  private final EntityManager entityManager;
  private final Clock clock;

  private final ChatOccurrenceProjector projector = new ChatOccurrenceProjector();

  @Transactional(readOnly = true)
  public Preview preview(String consultantId) {
    var owned = chatRepository.findByChatOwnerId(consultantId);
    var owners = eligibleOwnersOf(owned);
    var live =
        owned.stream()
            .filter(owners::needDecision)
            .sorted(Comparator.comparing(Chat::getId))
            .toList();
    var exceptions = exceptionsOf(live);
    var circles =
        live.stream()
            .map(circle -> view(circle, owners, exceptions.getOrDefault(circle.getId(), List.of())))
            .toList();
    var archived = owned.stream().filter(StaffCircleService::isArchivedCircle).toList();
    return new Preview(
        deletionSettingsService.circleRuleForStaffDeletion(),
        circles,
        archived.size(),
        lastDueDateOf(archived));
  }

  /**
   * The former way to delete a counsellor, with 48 hours to cancel and without a word about the
   * circles, stays for clients that do not know the dialog yet. It must not get around a platform
   * that requires a takeover. Checked with the counsellor's row locked, as every new circle takes
   * that lock too: one created a moment ago is seen, and none is added before the deletion commits.
   *
   * @return the locked counsellor
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Consultant lockForDeletionWithoutDecision(String consultantId) {
    var leaving = consultantRows.lockActiveConsultant(consultantId);
    if (deletionSettingsService.circleRuleForStaffDeletion() == StaffCircleRule.TAKEOVER_REQUIRED) {
      var owned = lockCirclesOf(consultantId);
      if (owned.stream().anyMatch(eligibleOwnersOf(owned)::needDecision)) {
        throw conflict(HttpStatusExceptionReason.CIRCLE_TAKEOVER_REQUIRED);
      }
    }
    return leaving;
  }

  /**
   * Locks the counsellor, the new owners and the circles, checks the answer against them and the
   * rule the dialog showed, and takes the circles' technical sessions away from the counsellor, so
   * they neither count as open cases nor are deleted with them. Database only; nothing has happened
   * in Matrix yet.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Plan prepare(String consultantId, StaffCircleRule shownRule, List<CircleDecision> answer) {
    var decisions = validated(shownRule, answer);
    // Always in the same order, so two deletions that name each other's counsellor cannot block
    // each other; counsellor rows before circles, as every other group writer.
    var accounts = lockAccounts(consultantId, decisions);
    var leaving = accounts.get(consultantId);
    var owned = lockCirclesOf(consultantId);
    var owners = eligibleOwnersOf(owned);
    var live = owned.stream().filter(owners::needDecision).toList();
    var archived = owned.stream().filter(StaffCircleService::isArchivedCircle).toList();

    if (!live.stream().map(Chat::getId).collect(Collectors.toSet()).equals(decisions.keySet())) {
      throw conflict(HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED);
    }
    requireAllowed(shownRule, decisions);

    var takeovers = new LinkedHashMap<Long, String>();
    var deletions = new ArrayList<Long>();
    for (var circle : live) {
      var decision = decisions.get(circle.getId());
      if (decision.action() == CircleAction.DELETE) {
        moveTechnicalSession(circle, null);
        deletions.add(circle.getId());
        continue;
      }
      if (owners.of(circle).stream()
          .noneMatch(candidate -> candidate.getId().equals(decision.newOwnerId()))) {
        throw conflict(HttpStatusExceptionReason.CIRCLE_NEW_OWNER_NOT_ELIGIBLE);
      }
      moveTechnicalSession(circle, accounts.get(decision.newOwnerId()));
      takeovers.put(circle.getId(), decision.newOwnerId());
    }

    archived.forEach(circle -> moveTechnicalSession(circle, null));
    return new Plan(leaving, takeovers, deletions, lastDueDateOf(archived));
  }

  /**
   * The part that reaches Matrix. Takeovers first: they are taken back by the cleanup journal when
   * a later step fails, and a closed room is opened again.
   *
   * <p>A deleted team chat has no dates to cancel, so it is not among the deleted circles.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Outcome carryOut(Plan plan) {
    var handedOver =
        plan.takeovers().entrySet().stream()
            .map(
                takeover -> {
                  var circle =
                      circleTakeoverService.takeOver(
                          takeover.getKey(), plan.leaving(), takeover.getValue());
                  return new HandedOver(
                      circle.getId(),
                      kindOf(circle),
                      circle.getMatrixRoomId(),
                      takeover.getValue());
                })
            .toList();
    var deletedCircles =
        plan.deletions().stream()
            .map(
                circle ->
                    pendingCircleDeletionService.deleteWithOwnerAccount(circle, plan.leaving()))
            .flatMap(Optional::stream)
            .filter(StaffCircleService::isCircle)
            .toList();
    return new Outcome(deletedCircles, handedOver);
  }

  /** The caller holds the counsellor's row. */
  private List<Chat> lockCirclesOf(String consultantId) {
    // Forget what was read before the lock: a managed circle would keep its former state.
    chatRepository.findByChatOwnerId(consultantId).forEach(entityManager::detach);
    return chatRepository.findByChatOwnerIdForUpdate(consultantId);
  }

  private static Map<Long, CircleDecision> validated(
      StaffCircleRule shownRule, List<CircleDecision> answer) {
    if (shownRule == null) {
      throw new BadRequestException("The rule the decision was made under is required");
    }
    // An empty list says "no circles"; a missing one says nothing and must not delete at once.
    if (answer == null) {
      throw new BadRequestException("The decision about the circles is required");
    }
    var decisions = new LinkedHashMap<Long, CircleDecision>();
    for (var decision : answer) {
      if (decision == null || decision.circleId() == null || decision.action() == null) {
        throw new BadRequestException("Every circle needs an id and an action");
      }
      var namesOwner = decision.newOwnerId() != null && !decision.newOwnerId().isBlank();
      if (namesOwner != (decision.action() == CircleAction.TAKE_OVER)) {
        throw new BadRequestException("A takeover names a new owner, a deletion does not");
      }
      if (decisions.put(decision.circleId(), decision) != null) {
        throw new BadRequestException("Circle given twice: " + decision.circleId());
      }
    }
    return decisions;
  }

  /**
   * The setting may have changed while the dialog was open. Even where the answer would still be
   * allowed, the admin confirmed something else, so the dialog shows what applies now and asks
   * again.
   */
  private void requireAllowed(StaffCircleRule shownRule, Map<Long, CircleDecision> decisions) {
    if (decisions.isEmpty()) {
      return;
    }
    var rule = deletionSettingsService.circleRuleForStaffDeletion();
    if (rule != shownRule) {
      throw conflict(HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED);
    }
    var actions =
        decisions.values().stream().map(CircleDecision::action).collect(Collectors.toSet());
    if (rule == StaffCircleRule.TAKEOVER_REQUIRED && actions.contains(CircleAction.DELETE)) {
      throw conflict(HttpStatusExceptionReason.CIRCLE_TAKEOVER_REQUIRED);
    }
    if (rule == StaffCircleRule.ALWAYS_DELETE && actions.contains(CircleAction.TAKE_OVER)) {
      throw conflict(HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED);
    }
  }

  private Map<String, Consultant> lockAccounts(
      String consultantId, Map<Long, CircleDecision> decisions) {
    var ids = new TreeSet<String>();
    ids.add(consultantId);
    decisions.values().stream()
        .map(CircleDecision::newOwnerId)
        .filter(Objects::nonNull)
        .filter(id -> !id.isBlank())
        .forEach(ids::add);
    var accounts = new LinkedHashMap<String, Consultant>();
    for (var id : ids) {
      try {
        accounts.put(id, consultantRows.lockActiveConsultant(id));
      } catch (NotFoundException gone) {
        if (id.equals(consultantId)) {
          throw gone;
        }
        throw conflict(HttpStatusExceptionReason.CIRCLE_NEW_OWNER_NOT_ELIGIBLE);
      }
    }
    return accounts;
  }

  private CircleView view(
      Chat circle, EligibleOwners owners, List<ChatOccurrenceException> exceptions) {
    var eligible = owners.of(circle);
    return new CircleView(
        circle.getId(),
        kindOf(circle),
        circle.getTopic(),
        nextDateOf(circle, exceptions),
        proposalFor(eligible, owners.rosterOf(circle)),
        eligible.stream()
            .map(owner -> new NewOwner(owner.getId(), owner.getFirstName(), owner.getLastName()))
            .toList());
  }

  /** Who may take over each chat, and who takes part in it, by chat id. */
  private record EligibleOwners(
      Map<Long, List<Consultant>> byChat, Map<Long, List<GroupChatParticipant>> rosters) {

    private List<Consultant> of(Chat chat) {
      return byChat.getOrDefault(chat.getId(), List.of());
    }

    private List<GroupChatParticipant> rosterOf(Chat chat) {
      return rosters.getOrDefault(chat.getId(), List.of());
    }

    private boolean needDecision(Chat chat) {
      if (chat.isDeletionPending()) {
        return false;
      }
      return isCircle(chat) || (isTeamChat(chat) && (!chat.isMembersOnly() || !of(chat).isEmpty()));
    }
  }

  /**
   * Active counsellors of each circle's own counselling centres; for a members-only team chat, the
   * active colleagues who take part in it. An agency admin only sees and picks colleagues of the
   * centres they administer. The rows of all chats are read together, but every chat is decided
   * from its own centres or participants only.
   */
  private EligibleOwners eligibleOwnersOf(List<Chat> owned) {
    var open =
        owned.stream()
            .filter(chat -> !chat.isDeletionPending())
            .filter(chat -> isCircle(chat) || isTeamChat(chat))
            .toList();
    if (open.isEmpty()) {
      return new EligibleOwners(Map.of(), Map.of());
    }
    var ownCentres =
        adminScope.current() instanceof AdminScope.Agencies own ? Set.copyOf(own.ids()) : null;
    var rosters =
        participantRepository.findBySeriesIdInOrderById(idsOf(open)).stream()
            .collect(Collectors.groupingBy(GroupChatParticipant::getSeriesId));
    var candidates = colleaguesAt(open.stream().filter(chat -> !isPrivate(chat)), ownCentres);
    candidates.putAll(
        participantsOf(open.stream().filter(StaffCircleService::isPrivate), rosters, ownCentres));
    var byChat = new HashMap<Long, List<Consultant>>();
    open.forEach(
        chat ->
            byChat.put(
                chat.getId(),
                eligibleAmong(candidates.getOrDefault(chat.getId(), List.of()), chat)));
    return new EligibleOwners(byChat, rosters);
  }

  private static List<Consultant> eligibleAmong(List<ConsultantAgency> candidates, Chat circle) {
    var leaving = circle.getChatOwner();
    return candidates.stream()
        .map(ConsultantAgency::getConsultant)
        .filter(candidate -> !candidate.getId().equals(leaving.getId()))
        .filter(candidate -> Objects.equals(candidate.getTenantId(), leaving.getTenantId()))
        .filter(StaffCircleService::isActive)
        .collect(
            Collectors.toMap(
                Consultant::getId, candidate -> candidate, (a, same) -> a, LinkedHashMap::new))
        .values()
        .stream()
        .sorted(
            Comparator.comparing(
                    Consultant::getFirstName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(
                    Consultant::getLastName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(Consultant::getId))
        .toList();
  }

  /**
   * @param ownCentres the centres an agency admin administers; null for everybody else
   */
  private Map<Long, List<ConsultantAgency>> participantsOf(
      Stream<Chat> privateChats,
      Map<Long, List<GroupChatParticipant>> rosters,
      Set<Long> ownCentres) {
    var memberIds = new HashMap<Long, Set<String>>();
    privateChats.forEach(
        chat ->
            memberIds.put(
                chat.getId(),
                rosters.getOrDefault(chat.getId(), List.of()).stream()
                    .map(GroupChatParticipant::getConsultantId)
                    .collect(Collectors.toSet())));
    var everyone = memberIds.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
    if (everyone.isEmpty()) {
      return Map.of();
    }
    var relations =
        consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(everyone).stream()
            .filter(relation -> ownCentres == null || ownCentres.contains(relation.getAgencyId()))
            .collect(Collectors.groupingBy(relation -> relation.getConsultant().getId()));
    return relationsByChat(memberIds, relations);
  }

  private Map<Long, List<ConsultantAgency>> colleaguesAt(
      Stream<Chat> openChats, Set<Long> ownCentres) {
    var chatIds = idsOf(openChats.toList());
    if (chatIds.isEmpty()) {
      return new HashMap<>();
    }
    var centres = new HashMap<Long, Set<Long>>();
    chatAgencyRepository.findAgencyIdsByChatIds(chatIds).stream()
        .filter(row -> ownCentres == null || ownCentres.contains(row.agencyId()))
        .forEach(
            row ->
                centres.computeIfAbsent(row.chatId(), id -> new HashSet<>()).add(row.agencyId()));
    var everyCentre = centres.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
    if (everyCentre.isEmpty()) {
      return new HashMap<>();
    }
    var relations =
        consultantAgencyRepository.findByAgencyIdInAndDeleteDateIsNull(everyCentre).stream()
            .collect(Collectors.groupingBy(ConsultantAgency::getAgencyId));
    return relationsByChat(centres, relations);
  }

  private static <K> Map<Long, List<ConsultantAgency>> relationsByChat(
      Map<Long, Set<K>> keysByChat, Map<K, List<ConsultantAgency>> relations) {
    var byChat = new HashMap<Long, List<ConsultantAgency>>();
    keysByChat.forEach(
        (chatId, keys) ->
            byChat.put(
                chatId,
                keys.stream()
                    .flatMap(key -> relations.getOrDefault(key, List.of()).stream())
                    .toList()));
    return byChat;
  }

  private static List<Long> idsOf(List<Chat> chats) {
    return chats.stream().map(Chat::getId).toList();
  }

  private static boolean isActive(Consultant candidate) {
    return candidate.getDeleteDate() == null
        && !candidate.isManagedPaused()
        && candidate.getStatus() != ConsultantStatus.IN_DELETION
        && candidate.getStatus() != ConsultantStatus.ERROR;
  }

  /** The deleting admin where eligible, else who already moderates the circle, else the first. */
  private String proposalFor(List<Consultant> eligible, List<GroupChatParticipant> roster) {
    var ids = eligible.stream().map(Consultant::getId).toList();
    var admin = authenticatedUser.getUserId();
    if (ids.contains(admin)) {
      return admin;
    }
    return roster.stream()
        .filter(member -> member.getRole() != ParticipantRole.PARTICIPANT)
        .filter(member -> ids.contains(member.getConsultantId()))
        .min(
            Comparator.comparing(
                    (GroupChatParticipant member) ->
                        member.getRole() == ParticipantRole.OWNER ? 0 : 1)
                .thenComparing(GroupChatParticipant::getId))
        .map(GroupChatParticipant::getConsultantId)
        .orElseGet(() -> ids.isEmpty() ? null : ids.getFirst());
  }

  private Map<Long, List<ChatOccurrenceException>> exceptionsOf(List<Chat> chats) {
    var dated = chats.stream().filter(Chat::hasDates).toList();
    return dated.isEmpty()
        ? Map.of()
        : occurrenceExceptions.findBySeries_IdIn(idsOf(dated)).stream()
            .collect(Collectors.groupingBy(exception -> exception.getSeries().getId()));
  }

  private LocalDateTime nextDateOf(Chat circle, List<ChatOccurrenceException> exceptions) {
    if (!circle.hasDates()) {
      return null;
    }
    var now = LocalDateTime.now(clock);
    return projector.project(circle, exceptions, now, now.plusYears(DATE_HORIZON_YEARS), 1).stream()
        .map(ChatOccurrence::start)
        .findFirst()
        .orElse(null);
  }

  private void moveTechnicalSession(Chat circle, Consultant newOwner) {
    if (circle.getMatrixRoomId() == null || circle.getMatrixRoomId().isBlank()) {
      return;
    }
    sessionRepository
        .findByMatrixRoomId(circle.getMatrixRoomId())
        .filter(GroupChatSystemAccounts::isTechnicalSession)
        .ifPresent(
            session -> {
              session.setConsultant(newOwner);
              sessionRepository.save(session);
            });
  }

  /** A self-help circle: no group of colleagues, and no room of a single appointment. */
  public static boolean isCircle(Chat chat) {
    return !chat.isAppointmentRoom()
        && ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP;
  }

  /** An internal team chat: colleagues only, and no room of a single appointment. */
  public static boolean isTeamChat(Chat chat) {
    return !chat.isAppointmentRoom()
        && ChatConverter.conversationTypeOf(chat) == ConversationType.INTERNAL_GROUP;
  }

  private static CircleKind kindOf(Chat chat) {
    return isCircle(chat) ? CircleKind.CIRCLE : CircleKind.TEAM_CHAT;
  }

  private static boolean isPrivate(Chat chat) {
    return isTeamChat(chat) && chat.isMembersOnly();
  }

  private static boolean isArchivedCircle(Chat chat) {
    return isCircle(chat) && chat.isDeletionPending();
  }

  private static CustomValidationHttpStatusException conflict(HttpStatusExceptionReason reason) {
    return new CustomValidationHttpStatusException(reason, HttpStatus.CONFLICT);
  }

  private static LocalDateTime lastDueDateOf(List<Chat> archived) {
    return archived.stream()
        .map(Chat::getDeletionDueAt)
        .max(Comparator.naturalOrder())
        .orElse(null);
  }
}
