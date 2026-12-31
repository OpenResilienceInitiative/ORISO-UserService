package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.admin.service.agency.CentreTenants;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
import de.caritas.cob.userservice.api.service.tenant.TenantDeletionFinishClient;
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
 * (ORISO-Frontend#3066). Deleting the owner's Träger, or the owner without the delete dialog, must
 * not take them from that centre. Where the platform setting asks for a takeover they go to a
 * counsellor of the centre; where nobody can take one over, it is kept and reported, and the
 * account row stays with it until somebody can. A centre AgencyService does not return counts as
 * possibly another Träger's. With one Träger only, nothing changes.
 *
 * <p>"Always delete" is about deleting an account: it still applies to one counsellor's deletion,
 * not to the deletion of the owner's whole Träger. That one is handled as above, and while
 * TenantService cannot say whether the Träger is going, the group is kept. A decision taken in the
 * delete dialog stands.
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
  private final TenantDeletionFinishClient tenantDeletions;

  /** What becomes of the leaving counsellor's groups at another Träger's centre. */
  private enum Elsewhere {
    HAND_OVER,
    KEEP,
    DELETE
  }

  /**
   * Whether the technical session next to a group chat stays when its owner is marked for deletion,
   * because the chat is to be handed over later. In doubt it stays.
   */
  public boolean keepsTechnicalSession(Session session, Consultant leaving) {
    if (!GroupChatSystemAccounts.isTechnicalSession(session) || session.getMatrixRoomId() == null) {
      return false;
    }
    var chat =
        chatRepository
            .findByMatrixRoomId(session.getMatrixRoomId())
            .filter(found -> isOwnedBy(found, leaving))
            .filter(GroupsAtOtherCentres::isHandedOverKind);
    if (chat.isEmpty() || elsewhereFor(leaving) == Elsewhere.DELETE) {
      return false;
    }
    try {
      var centres = centresOf(List.of(chat.get()));
      return isElsewhere(
          centres.getOrDefault(chat.get().getId(), List.of()), tenantsOf(centres), leaving);
    } catch (RuntimeException failure) {
      log.warn(
          "Could not tell whose centre group chat {} is at ({})",
          chat.get().getId(),
          failure.getClass().getSimpleName());
      return true;
    }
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
    if (owned.stream().noneMatch(GroupsAtOtherCentres::isHandedOverKind)) {
      return List.of();
    }
    var fate = elsewhereFor(leaving);
    if (fate == Elsewhere.DELETE) {
      return List.of();
    }
    var candidates = owned.stream().filter(GroupsAtOtherCentres::isHandedOverKind).toList();
    Map<Long, List<Long>> centres;
    Map<Long, Long> tenantByCentre;
    try {
      centres = centresOf(candidates);
      tenantByCentre = tenantsOf(centres);
    } catch (RuntimeException failure) {
      // Nothing is known, so none of them is destroyed in this run.
      candidates.forEach(
          chat -> errors.add(kept(chat, "Unable to look up the centres of a group chat")));
      return candidates;
    }
    var stays = new ArrayList<Chat>();
    for (var chat : candidates) {
      var at = centres.getOrDefault(chat.getId(), List.of());
      if (!isElsewhere(at, tenantByCentre, leaving)) {
        continue;
      }
      var handedOver = false;
      try {
        var roster = participantRepository.findBySeriesIdInOrderById(List.of(chat.getId()));
        // A private chat nobody else takes part in has nobody it could be taken from.
        if (chat.isMembersOnly()
            && roster.stream().allMatch(row -> leaving.getId().equals(row.getConsultantId()))) {
          continue;
        }
        if (!runStillOwned.getAsBoolean()) {
          stays.add(chat);
          continue;
        }
        handedOver =
            fate == Elsewhere.HAND_OVER
                && handOver(chat, leaving, eligible(chat, leaving, at, tenantByCentre, roster));
      } catch (RuntimeException failure) {
        log.warn(
            "Could not tell who may take group chat {} over ({})",
            chat.getId(),
            failure.getClass().getSimpleName());
      }
      if (!handedOver) {
        errors.add(kept(chat, "Group chat of another Träger could not be handed over; kept"));
        stays.add(chat);
      }
    }
    return stays;
  }

  private Elsewhere elsewhereFor(Consultant leaving) {
    // No tenant context means there is one Träger only.
    if (TenantContext.getCurrentTenant() == null || leaving.getTenantId() == null) {
      return Elsewhere.DELETE;
    }
    if (deletionSettingsService.circleRuleForStaffDeletion() != StaffCircleRule.ALWAYS_DELETE) {
      return Elsewhere.HAND_OVER;
    }
    // Deleted in the dialog: the admin decided about this account and its groups.
    if (leaving.isDeletionImmediate()) {
      return Elsewhere.DELETE;
    }
    try {
      // TenantService marks a Träger before anything in it is marked, and keeps it until the last
      // account is gone.
      return tenantDeletions.findTenantsMarkedForDeletion().contains(leaving.getTenantId())
          ? Elsewhere.HAND_OVER
          : Elsewhere.DELETE;
    } catch (RuntimeException failure) {
      log.warn(
          "Could not tell whether Träger {} is being deleted ({})",
          leaving.getTenantId(),
          failure.getClass().getSimpleName());
      return Elsewhere.KEEP;
    }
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
      List<Long> centres, Map<Long, Long> tenantByCentre, Consultant leaving) {
    return centres.stream()
        .anyMatch(
            centre ->
                !leaving
                    .getTenantId()
                    .equals(tenantByCentre.getOrDefault(centre, CentreTenants.UNKNOWN)));
  }

  /**
   * Counsellors of the centre's Träger whom {@link GroupChatConsultantAccess#mayAccess} admits to
   * the chat: nobody gets a group by deletion whom the platform would refuse it. Members come
   * first, those who lead or moderate the chat before the others.
   */
  private List<Consultant> eligible(
      Chat chat,
      Consultant leaving,
      List<Long> centres,
      Map<Long, Long> tenantByCentre,
      List<GroupChatParticipant> roster) {
    var others =
        centres.stream()
            .filter(
                centre -> {
                  var tenant = tenantByCentre.getOrDefault(centre, CentreTenants.UNKNOWN);
                  return !CentreTenants.UNKNOWN.equals(tenant)
                      && !leaving.getTenantId().equals(tenant);
                })
            .collect(Collectors.toSet());
    if (others.isEmpty()) {
      return List.of();
    }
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
            .filter(member -> tenants.contains(member.getTenantId()))
            .filter(StaffCircleService::isActive);
    var byId = new LinkedHashMap<String, Consultant>();
    Stream.concat(members, consultantsAt(others, tenantByCentre))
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

  private boolean handOver(Chat chat, Consultant leaving, List<Consultant> candidates) {
    for (var candidate : candidates) {
      try {
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var takenOver =
            TenantContext.supplyAcrossTenants(
                () ->
                    transaction.execute(
                        status -> takeOver(chat.getId(), leaving, candidate.getId())));
        takeoverNotifications.notifyNewOwner(takenOver, leaving.getId());
        return true;
      } catch (TransientDataAccessException
          | DataAccessResourceFailureException
          | CannotCreateTransactionException
          | ResourceAccessException failure) {
        // Not about this candidate: the next one would fail alike. The next run tries again.
        log.warn(
            "Group chat {} could not be handed over for now ({})",
            chat.getId(),
            failure.getClass().getSimpleName());
        return false;
      } catch (RuntimeException failure) {
        log.warn(
            "Group chat {} could not be handed to a counsellor ({})",
            chat.getId(),
            failure.getClass().getSimpleName());
      }
    }
    return false;
  }

  private StaffCircleService.HandedOver takeOver(
      Long chatId, Consultant leaving, String newOwnerId) {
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
    if (!consultantAccess.mayAccess(chat, newOwner)) {
      throw new IllegalStateException("The counsellor may no longer take part in the group chat");
    }
    var room = chat.getMatrixRoomId();
    var technical =
        room == null
            ? null
            : sessionRepository
                .findByMatrixRoomId(room)
                .filter(GroupChatSystemAccounts::isTechnicalSession)
                .orElse(null);
    if (technical != null) {
      rehome(technical, newOwner);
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

  private static DeletionWorkflowError kept(Chat chat, String reason) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(CONSULTANT)
        .deletionTargetType(DeletionTargetType.DATABASE)
        .identifier(String.valueOf(chat.getId()))
        .reason(reason)
        .timestamp(nowInUtc())
        .build();
  }
}
