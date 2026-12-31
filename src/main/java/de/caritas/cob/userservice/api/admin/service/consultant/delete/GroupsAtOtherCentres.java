package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.agency.CentreTenants;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixLogScrubber;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;

/**
 * Self-help circles and internal team chats at a centre of another Träger than their owner's
 * (ORISO-Frontend#3066). Deleting the owner's Träger or centre, or the owner without the delete
 * dialog, must not take them from that centre. They go to a counsellor of the centre; where nobody
 * can take one over, it is kept and reported, and the account row stays with it until somebody can.
 * With one Träger only, nothing changes.
 *
 * <p>The platform setting "delete with account" is about deleting an account: it still applies to
 * one counsellor's deletion, not to an account that goes with its centre or Träger. Which of the
 * two it is, is known when the account is marked, and recorded there. A decision taken in the
 * delete dialog stands.
 *
 * <p>A centre AgencyService does not return is mostly purged, and nobody works there any more. Its
 * group goes to a member from another Träger, stays while people of another Träger belong to it,
 * and otherwise goes with its owner, see {@link GoneCentreTies}: nobody would ever take it over,
 * and the account and its Träger would wait for that for good.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GroupsAtOtherCentres {

  private final ChatRepository chatRepository;
  private final ChatAgencyRepository chatAgencyRepository;
  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final GroupChatParticipantRepository participantRepository;
  private final SessionRepository sessionRepository;
  private final UserRepository userRepository;
  private final CentreTenants centreTenants;
  private final DeletionSettingsService deletionSettingsService;
  private final CircleTakeoverService circleTakeoverService;
  private final CircleTakeoverNotificationService takeoverNotifications;
  private final GroupChatMatrixCleanupService matrixCleanup;
  private final ConsultantPictureStore consultantRows;
  private final PlatformTransactionManager transactionManager;
  private final GroupChatConsultantAccess consultantAccess;
  private final ConsultantRepository consultantRepository;
  private final GoneCentreTies goneCentreTies;
  private final MatrixLogScrubber logScrubber;

  /**
   * What is decided about a counsellor's groups before the account is marked for deletion.
   *
   * @param handsOver whether groups at another Träger's centre are handed over, not deleted
   * @param ownGroups the groups known to be at centres of the counsellor's own Träger only, and
   *     without a counsellor of another Träger, who would get the group once its centre is purged
   */
  public record Decision(boolean handsOver, Set<Long> ownGroups) {}

  /** Why a group stays with its leaving owner. */
  @RequiredArgsConstructor
  private enum Kept {
    /** Nothing failed: another run goes on with it. */
    RUN_ENDED(null),
    LOOKUP_FAILED("Unable to look up the centres of a group chat; kept"),
    MEMBERS_UNREADABLE("Unable to read who may take a group chat over; kept"),
    NOBODY("Group chat of another Träger kept: nobody eligible to take it over"),
    TAKEOVER_FAILED("Group chat of another Träger kept: handing it over failed"),
    CENTRE_GONE(
        "Group chat with members of another Träger kept: its centre is gone and nobody eligible"
            + " to take it over"),
    CENTRE_UNKNOWN(
        "Group chat kept: whose centre it was is not on record, and people of another Träger"
            + " belong to it");

    private final String reason;
  }

  /**
   * To be asked before the counsellor's row is locked: AgencyService answers whose the centres are.
   *
   * @param withItsUnit the account goes because its centre or its Träger is deleted; "delete with
   *     account" then says nothing about the groups of another Träger's centre
   */
  public Decision decide(String leavingId, boolean withItsUnit) {
    // A read in the caller's transaction would fix what it sees before it holds the row.
    var reading = new TransactionTemplate(transactionManager);
    reading.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    reading.setReadOnly(true);
    var found = reading.execute(status -> find(leavingId, withItsUnit));
    if (found.centres().isEmpty()) {
      return new Decision(found.handsOver(), Set.of());
    }
    try {
      var tenantByCentre = tenantsOf(found.centres());
      return new Decision(
          found.handsOver(),
          found.centres().entrySet().stream()
              .filter(group -> !isElsewhere(group.getValue(), tenantByCentre, found.ownTenant()))
              .map(Map.Entry::getKey)
              .filter(group -> !found.withOthers().contains(group))
              .collect(Collectors.toSet()));
    } catch (RuntimeException failure) {
      log.warn(
          "Could not tell whose centres the group chats of counsellor {} are at; their technical"
              + " sessions stay until the account is deleted ({})",
          leavingId,
          describe(failure));
      return new Decision(found.handsOver(), Set.of());
    }
  }

  /**
   * The counsellor's groups that may be handed over, each with its centres.
   *
   * @param withOthers those a counsellor of another Träger belongs to
   */
  private record Found(
      boolean handsOver, Long ownTenant, Map<Long, List<Long>> centres, Set<Long> withOthers) {}

  private Found find(String leavingId, boolean withItsUnit) {
    var handsOver =
        withItsUnit
            || deletionSettingsService.circleRuleForStaffDeletion()
                != StaffCircleRule.ALWAYS_DELETE;
    var owned =
        handsOver && TenantContext.getCurrentTenant() != null
            ? chatRepository.findByChatOwnerId(leavingId).stream()
                .filter(GroupsAtOtherCentres::isHandedOverKind)
                .toList()
            : List.<Chat>of();
    var ownTenant = owned.isEmpty() ? null : owned.getFirst().getChatOwner().getTenantId();
    if (ownTenant == null) {
      return new Found(handsOver, null, Map.of(), Set.of());
    }
    var centres = centresOf(owned);
    return new Found(
        handsOver,
        ownTenant,
        owned.stream()
            .collect(
                Collectors.toMap(
                    Chat::getId, group -> centres.getOrDefault(group.getId(), List.of()))),
        withCounsellorsOfOthers(owned, ownTenant));
  }

  /**
   * The centre may be purged before the account is deleted; these groups are then handed over. An
   * account marked for deletion counts too, it may be restored. The case of a private chat goes to
   * a remaining participant as soon as its owner is marked, see {@code MembersOnlyRevocation}.
   */
  private Set<Long> withCounsellorsOfOthers(List<Chat> owned, Long ownTenant) {
    var groups = owned.stream().filter(group -> !group.isMembersOnly()).map(Chat::getId).toList();
    if (groups.isEmpty()) {
      return Set.of();
    }
    var roster = participantRepository.findBySeriesIdInOrderById(groups);
    var members =
        roster.stream().map(GroupChatParticipant::getConsultantId).collect(Collectors.toSet());
    // A Träger admin may be the one who deletes, and does not see another Träger's counsellors.
    var others =
        TenantContext.supplyAcrossTenants(() -> consultantRepository.findAllById(members)).stream()
            .filter(
                member -> member.getTenantId() != null && !ownTenant.equals(member.getTenantId()))
            .map(Consultant::getId)
            .collect(Collectors.toSet());
    return roster.stream()
        .filter(row -> others.contains(row.getConsultantId()))
        .map(GroupChatParticipant::getSeriesId)
        .collect(Collectors.toSet());
  }

  /**
   * Whether the technical session next to a group chat stays when its owner is marked for deletion,
   * because the chat is to be handed over later. In doubt it stays.
   */
  public boolean keepsTechnicalSession(Session session, Consultant leaving, Decision decision) {
    if (!decision.handsOver()
        || hasNoOtherTraeger(leaving)
        || !GroupChatSystemAccounts.isTechnicalSession(session)
        || session.getMatrixRoomId() == null) {
      return false;
    }
    return chatRepository
        .findByMatrixRoomId(session.getMatrixRoomId())
        .filter(found -> isOwnedBy(found, leaving))
        .filter(GroupsAtOtherCentres::isHandedOverKind)
        .filter(found -> !decision.ownGroups().contains(found.getId()))
        .isPresent();
  }

  /**
   * Hands the chats at other centres over. Runs before the owner's Matrix account goes: that step
   * purges the rooms of the sessions still held by the owner, the technical session of a group chat
   * among them.
   *
   * @return the chats that stay with the owner because nobody could take them over; neither their
   *     rooms nor their rows may be deleted
   */
  public List<Chat> handOverOrKeep(
      List<Chat> owned,
      Consultant leaving,
      BooleanSupplier runStillOwned,
      List<DeletionWorkflowError> errors) {
    var candidates = owned.stream().filter(GroupsAtOtherCentres::isHandedOverKind).toList();
    if (candidates.isEmpty() || !handsOver(leaving)) {
      return List.of();
    }
    Map<Long, List<Long>> centres;
    Map<Long, Long> tenantByCentre;
    try {
      centres = centresOf(candidates);
      tenantByCentre = tenantsOf(centres);
    } catch (RuntimeException failure) {
      // Nothing is known, so none of them is destroyed in this run.
      log.warn(
          "Group chats {} stay with counsellor {} until AgencyService says whose centres they are"
              + " at ({})",
          candidates.stream().map(Chat::getId).toList(),
          leaving.getId(),
          describe(failure));
      candidates.forEach(chat -> errors.add(kept(chat, Kept.LOOKUP_FAILED)));
      return candidates;
    }
    var stays = new ArrayList<Chat>();
    for (var chat : candidates) {
      var at = centres.getOrDefault(chat.getId(), List.of());
      if (!isElsewhere(at, tenantByCentre, leaving.getTenantId())) {
        continue;
      }
      var why = settle(chat, leaving, at, tenantByCentre, runStillOwned);
      why.ifPresent(
          kept -> {
            stays.add(chat);
            if (kept.reason != null) {
              errors.add(kept(chat, kept));
            }
          });
    }
    return stays;
  }

  /** Hands the chat over; else why it stays, or nothing when it goes with its owner. */
  private Optional<Kept> settle(
      Chat chat,
      Consultant leaving,
      List<Long> centres,
      Map<Long, Long> tenantByCentre,
      BooleanSupplier runStillOwned) {
    try {
      var roster = participantRepository.findBySeriesIdInOrderById(List.of(chat.getId()));
      // A private chat nobody else takes part in has nobody it could be taken from.
      if (chat.isMembersOnly()
          && roster.stream().allMatch(row -> leaving.getId().equals(row.getConsultantId()))) {
        return Optional.empty();
      }
      if (!runStillOwned.getAsBoolean()) {
        return Optional.of(Kept.RUN_ENDED);
      }
      var others = centresOfAnotherTraeger(centres, tenantByCentre, leaving);
      var candidates = eligible(chat, leaving, others, tenantByCentre, roster);
      if (!candidates.isEmpty()) {
        return handOver(chat, leaving, candidates, centres, tenantByCentre)
            ? Optional.empty()
            : Optional.of(Kept.TAKEOVER_FAILED);
      }
      if (!others.isEmpty()) {
        log.warn(
            "Group chat {} at centres {} of another Träger stays with counsellor {}, whose deletion"
                + " waits for it: no active counsellor of that Träger may take it over. The next"
                + " run hands it over once one is a member of it",
            chat.getId(),
            others,
            leaving.getId());
        return Optional.of(Kept.NOBODY);
      }
      return settleWithoutCentre(chat, leaving, centres, tenantByCentre, roster);
    } catch (RuntimeException failure) {
      log.warn(
          "Could not tell who may take group chat {} over ({})", chat.getId(), describe(failure));
      return Optional.of(Kept.MEMBERS_UNREADABLE);
    }
  }

  /** The group's centres are gone or the owner's own, and no member could take it over. */
  private Optional<Kept> settleWithoutCentre(
      Chat chat,
      Consultant leaving,
      List<Long> centres,
      Map<Long, Long> tenantByCentre,
      List<GroupChatParticipant> roster) {
    var gone = centres.stream().filter(centre -> isGone(centre, tenantByCentre)).toList();
    return switch (goneCentreTies.of(chat, leaving, gone, roster)) {
      case NONE -> {
        log.info(
            "Group chat {} goes with counsellor {}: AgencyService no longer returns its centres {},"
                + " and nobody of another Träger belongs to it",
            chat.getId(),
            leaving.getId(),
            gone);
        yield Optional.empty();
      }
      case MEMBER -> {
        log.warn(
            "Group chat {} stays with counsellor {}, whose deletion waits for it: its centres {} are"
                + " gone, and its members of another Träger may not take it over. The next run"
                + " hands it over once one of them is active, and deletes it once they have left",
            chat.getId(),
            leaving.getId(),
            gone);
        yield Optional.of(Kept.CENTRE_GONE);
      }
      case UNPROVEN -> {
        log.warn(
            "Group chat {} stays with counsellor {}, whose deletion waits for it: AgencyService does"
                + " not return its centres {}, the deletion log does not say that they were Träger"
                + " {}'s, and people of another Träger belong to it. Only if they were, a platform"
                + " admin records it for each of them (POST /users/deletion-audit-logs with"
                + " targetType AGENCY, targetId the centre, tenantId {}, outcome SCHEDULED) and the"
                + " next run deletes the group. If they were not, or nobody knows, record nothing:"
                + " the group stays while people of another Träger belong to it. Do not repeat a"
                + " centre's deletion for this: that also marks accounts for deletion, another"
                + " Träger's counsellors among them",
            chat.getId(),
            leaving.getId(),
            gone,
            leaving.getTenantId(),
            leaving.getTenantId());
        yield Optional.of(Kept.CENTRE_UNKNOWN);
      }
    };
  }

  private boolean handsOver(Consultant leaving) {
    if (hasNoOtherTraeger(leaving)) {
      return false;
    }
    if (leaving.getHandOverGroupsElsewhere() != null) {
      return leaving.getHandOverGroupsElsewhere();
    }
    // Marked before the decision was recorded: only the delete dialog shows that somebody chose to
    // delete the groups.
    return !leaving.isDeletionImmediate()
        || deletionSettingsService.circleRuleForStaffDeletion() != StaffCircleRule.ALWAYS_DELETE;
  }

  /** No tenant context means there is one Träger only. */
  private static boolean hasNoOtherTraeger(Consultant leaving) {
    return TenantContext.getCurrentTenant() == null || leaving.getTenantId() == null;
  }

  private static boolean isHandedOverKind(Chat chat) {
    return !chat.isDeletionPending()
        && (StaffCircleService.isCircle(chat) || StaffCircleService.isTeamChat(chat));
  }

  private static boolean isOwnedBy(Chat chat, Consultant consultant) {
    return chat.getChatOwner() != null && consultant.getId().equals(chat.getChatOwner().getId());
  }

  private Map<Long, List<Long>> centresOf(List<Chat> chats) {
    return chatAgencyRepository
        .findAgencyIdsByChatIds(chats.stream().map(Chat::getId).toList())
        .stream()
        .collect(
            Collectors.groupingBy(
                ChatAgencyRow::chatId,
                Collectors.mapping(ChatAgencyRow::agencyId, Collectors.toList())));
  }

  private Map<Long, Long> tenantsOf(Map<Long, List<Long>> centres) {
    return centreTenants.of(centres.values().stream().flatMap(List::stream).distinct().toList());
  }

  private static boolean isElsewhere(
      List<Long> centres, Map<Long, Long> tenantByCentre, Long ownTenant) {
    return centres.stream().anyMatch(centre -> !ownTenant.equals(tenantByCentre.get(centre)));
  }

  private static boolean isGone(Long centre, Map<Long, Long> tenantByCentre) {
    return CentreTenants.UNKNOWN.equals(tenantByCentre.getOrDefault(centre, CentreTenants.UNKNOWN));
  }

  /** The centres that still exist and are not the leaving counsellor's Träger's. */
  private static Set<Long> centresOfAnotherTraeger(
      List<Long> centres, Map<Long, Long> tenantByCentre, Consultant leaving) {
    return centres.stream()
        .filter(centre -> !isGone(centre, tenantByCentre))
        .filter(centre -> !leaving.getTenantId().equals(tenantByCentre.get(centre)))
        .collect(Collectors.toSet());
  }

  /**
   * Counsellors of the centre's Träger whom {@link GroupChatConsultantAccess#mayAccess} admits to
   * the chat: nobody gets a group by deletion whom the platform would refuse it. Members come
   * first, those who lead or moderate the chat before the others. Where no centre of another Träger
   * is left, members of any other Träger.
   */
  private List<Consultant> eligible(
      Chat chat,
      Consultant leaving,
      Set<Long> others,
      Map<Long, Long> tenantByCentre,
      List<GroupChatParticipant> roster) {
    var tenants = others.stream().map(tenantByCentre::get).collect(Collectors.toSet());
    var rank =
        roster.stream()
            .collect(
                Collectors.toMap(
                    GroupChatParticipant::getConsultantId,
                    row -> row.getRole() == ParticipantRole.PARTICIPANT ? 1 : 0,
                    Math::min));
    // A member need not work at the centre itself.
    var members =
        rank.keySet().stream()
            .map(consultantRepository::findByIdAndDeleteDateIsNull)
            .flatMap(Optional::stream)
            .filter(
                member ->
                    tenants.isEmpty()
                        ? member.getTenantId() != null
                            && !leaving.getTenantId().equals(member.getTenantId())
                        : tenants.contains(member.getTenantId()))
            .filter(StaffCircleService::isActive);
    var byId = new LinkedHashMap<String, Consultant>();
    Stream.concat(
            members, others.isEmpty() ? Stream.empty() : consultantsAt(others, tenantByCentre))
        .forEach(candidate -> byId.putIfAbsent(candidate.getId(), candidate));
    return byId.values().stream()
        .filter(candidate -> !candidate.getId().equals(leaving.getId()))
        .filter(candidate -> consultantAccess.mayAccess(chat, candidate))
        .sorted(
            Comparator.comparing((Consultant candidate) -> rank.getOrDefault(candidate.getId(), 2))
                .thenComparing(Consultant::getId))
        .toList();
  }

  private Stream<Consultant> consultantsAt(Set<Long> centres, Map<Long, Long> tenantByCentre) {
    return consultantAgencyRepository.findByAgencyIdInAndDeleteDateIsNull(centres).stream()
        .filter(
            relation ->
                Objects.equals(
                    relation.getConsultant().getTenantId(),
                    tenantByCentre.get(relation.getAgencyId())))
        .map(ConsultantAgency::getConsultant)
        .filter(StaffCircleService::isActive);
  }

  private boolean handOver(
      Chat chat,
      Consultant leaving,
      List<Consultant> candidates,
      List<Long> centres,
      Map<Long, Long> tenantByCentre) {
    for (var candidate : candidates) {
      var centre =
          centres.stream()
              .filter(at -> Objects.equals(candidate.getTenantId(), tenantByCentre.get(at)))
              .findFirst()
              .orElse(centres.getFirst());
      try {
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var takenOver =
            TenantContext.supplyAcrossTenants(
                () ->
                    transaction.execute(
                        status -> takeOver(chat.getId(), leaving, candidate.getId(), centre)));
        takeoverNotifications.notifyNewOwner(takenOver, leaving.getId());
        return true;
      } catch (TransientDataAccessException
          | DataAccessResourceFailureException
          | CannotCreateTransactionException
          | ResourceAccessException failure) {
        // Not about this candidate: the next one would fail alike. The next run tries again.
        log.warn(
            "Group chat {} could not be handed over for now ({})", chat.getId(), describe(failure));
        return false;
      } catch (RuntimeException failure) {
        log.warn(
            "Group chat {} could not be handed to counsellor {} ({})",
            chat.getId(),
            candidate.getId(),
            describe(failure));
      }
    }
    return false;
  }

  private StaffCircleService.HandedOver takeOver(
      Long chatId, Consultant leaving, String newOwnerId, Long centre) {
    // Counsellor rows before the chat, in the order every other group writer keeps.
    Consultant newOwner;
    if (leaving.getId().compareTo(newOwnerId) < 0) {
      matrixCleanup.lockOwner(leaving);
      newOwner = consultantRows.lockActiveConsultant(newOwnerId);
    } else {
      newOwner = consultantRows.lockActiveConsultant(newOwnerId);
      matrixCleanup.lockOwner(leaving);
    }
    var chat =
        chatRepository
            .findByIdForUpdate(chatId)
            .filter(found -> isOwnedBy(found, leaving) && !found.isDeletionPending())
            .orElseThrow(() -> new IllegalStateException("The group chat changed meanwhile"));
    // Asked again on the locked rows: the candidate may have been paused or removed since.
    if (!StaffCircleService.isActive(newOwner) || !consultantAccess.mayAccess(chat, newOwner)) {
      throw new IllegalStateException("The counsellor may no longer take part in the group chat");
    }
    var room = chat.getMatrixRoomId();
    if (room != null) {
      var inRoom = sessionRepository.findByMatrixRoomId(room);
      inRoom
          .filter(GroupChatSystemAccounts::isTechnicalSession)
          .ifPresent(technical -> rehome(technical, newOwner));
      // The case of a private chat was passed on or closed when its owner was marked.
      if (inRoom.isEmpty() && !chat.isMembersOnly()) {
        replaceTechnicalSession(chat, newOwner, centre);
      }
    }
    var kind =
        StaffCircleService.isCircle(chat)
            ? StaffCircleService.CircleKind.CIRCLE
            : StaffCircleService.CircleKind.TEAM_CHAT;
    var taken = circleTakeoverService.takeOver(chatId, leaving, newOwnerId);
    return new StaffCircleService.HandedOver(
        taken.getId(), kind, taken.getMatrixRoomId(), newOwnerId);
  }

  /**
   * The session moves to the new owner's Träger with its technical user: the old Träger's technical
   * users are deleted with all their sessions when the Träger goes.
   */
  private void rehome(Session session, Consultant newOwner) {
    session.setConsultant(newOwner);
    session.setTenantId(newOwner.getTenantId());
    session.setUser(
        GroupChatSystemAccounts.resolveOrCreate(userRepository, newOwner.getTenantId()));
    sessionRepository.save(session);
  }

  /**
   * The marking deleted the technical session of a group nobody of another Träger could get then.
   * Somebody may have joined or changed the Träger since, or the account was marked before {@link
   * #decide} knew of such groups. The values are those of a new group, see {@code
   * CreateChatFacade}.
   */
  private void replaceTechnicalSession(Chat chat, Consultant newOwner, Long centre) {
    var session = new Session();
    session.setConsultant(newOwner);
    session.setTenantId(newOwner.getTenantId());
    session.setUser(
        GroupChatSystemAccounts.resolveOrCreate(userRepository, newOwner.getTenantId()));
    session.setMatrixRoomId(chat.getMatrixRoomId());
    session.setAgencyId(centre);
    session.setConsultingTypeId(Objects.requireNonNullElse(chat.getConsultingTypeId(), 0));
    session.setConversationType(ChatConverter.conversationTypeOf(chat));
    session.setPostcode("00000");
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setTeamSession(true);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setCreateDate(nowInUtc());
    session.setUpdateDate(nowInUtc());
    var sessionId = sessionRepository.save(session).getId();
    // The members' rows name the session by its id.
    var roster = participantRepository.findBySeriesIdForUpdate(chat.getId());
    roster.forEach(row -> row.setChatId(sessionId));
    participantRepository.saveAll(roster);
  }

  /** A message from the takeover can name a Matrix account, which names a person. */
  private String describe(RuntimeException failure) {
    return failure.getClass().getSimpleName() + ": " + logScrubber.scrub(failure.getMessage());
  }

  private static DeletionWorkflowError kept(Chat chat, Kept why) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(CONSULTANT)
        .deletionTargetType(DeletionTargetType.DATABASE)
        .identifier(String.valueOf(chat.getId()))
        .reason(why.reason)
        .timestamp(nowInUtc())
        .build();
  }
}
