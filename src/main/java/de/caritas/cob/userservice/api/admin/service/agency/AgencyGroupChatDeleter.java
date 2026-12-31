package de.caritas.cob.userservice.api.admin.service.agency;

import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes the group chats of a Beratungsstelle that is being deleted (ORISO-Admin#1524) for good:
 * scheduled chats that have not started yet, running ones, and whole recurring series. Unlike a
 * stop, nothing is carried on: no next occurrence and no next Matrix room is created.
 *
 * <p>Each chat goes in its own transaction, under the owner and chat locks every other group writer
 * takes. Its records are deleted first; then its current room and the room already prepared for its
 * next occurrence are purged strictly. A room that cannot be purged rolls the deletion back, so the
 * chat is reported, kept, and deleted again on the next call. A room Synapse no longer knows counts
 * as purged, so that next call succeeds after a half-finished one.
 *
 * <p>A group chat belongs to its centres, not to its owner, who may have changed the Träger since
 * (ORISO-Frontend#3066). One that also has a centre of the same Träger loses only the deleted one
 * and stays there. One that also has a centre of another Träger, or of one that is not known, is
 * left as it is and reported.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgencyGroupChatDeleter {

  /** How many chats were deleted, and the ids of those that could not be. */
  public record Deleted(int count, List<Long> failedChatIds) {}

  /**
   * The group chats at the centres of a Träger, and those centres. {@code unknownCentres} are
   * centres of group chats of this Träger's people that AgencyService does not return.
   */
  public record TenantChats(List<Chat> chats, Set<Long> centres, Set<Long> unknownCentres) {}

  private final @NonNull ChatRepository chatRepository;
  private final @NonNull ChatAgencyRepository chatAgencyRepository;
  private final @NonNull CentreTenants centreTenants;
  private final @NonNull ChatService chatService;
  private final @NonNull ChatMatrixRoomHistory roomHistory;
  private final @NonNull GroupChatMatrixCleanupService matrixCleanup;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull SessionDeleteService sessionDeleteService;

  /** The group chats that go with the Beratungsstelle: those with another centre do not. */
  public long countChatsOf(Long agencyId) {
    var chats = chatRepository.findByAgencyIds(Set.of(agencyId));
    var shared =
        centresOf(chats).stream()
            .filter(centre -> !agencyId.equals(centre.agencyId()))
            .map(ChatAgencyRow::chatId)
            .collect(Collectors.toSet());
    return chats.stream().filter(chat -> !shared.contains(chat.getId())).count();
  }

  public Deleted deleteChatsOf(Long agencyId) {
    var failed = new ArrayList<Long>();
    int deleted = 0;
    var candidates = chatRepository.findByAgencyIds(Set.of(agencyId));
    var tenantByCentre = tenantsWhenShared(agencyId, candidates);
    for (Chat candidate : candidates) {
      try {
        if (inNewTransaction(() -> deleteOrLeave(candidate, agencyId, tenantByCentre))) {
          deleted++;
        }
      } catch (RuntimeException e) {
        log.warn(
            "Could not delete group chat {} of deleted agency {} ({})",
            candidate.getId(),
            agencyId,
            e.getClass().getSimpleName());
        failed.add(candidate.getId());
      }
    }
    return new Deleted(deleted, failed);
  }

  /**
   * The group chats left at the centres of a Träger, marked centres included. A centre that is
   * already purged has no Träger any more: its chats count for the Träger of their owner or of the
   * session next to them, so that they are reported and not passed over.
   */
  public TenantChats findChatsOfTenant(Long tenantId) {
    var tenantByCentre = centreTenants.of(chatRepository.findCentresWithGroupChats());
    var centres = centresOfTenant(tenantByCentre, tenantId);
    var unknown = centresOfTenant(tenantByCentre, CentreTenants.UNKNOWN);
    var orphaned =
        unknown.isEmpty()
            ? Set.<Long>of()
            : centresOf(
                    chatRepository.findByAgencyIds(unknown).stream()
                        .filter(chat -> isOfTenant(chat, tenantId))
                        .toList())
                .stream()
                .map(ChatAgencyRow::agencyId)
                .filter(unknown::contains)
                .collect(Collectors.toSet());
    return new TenantChats(
        centres.isEmpty() ? List.of() : chatRepository.findByAgencyIds(centres), centres, orphaned);
  }

  private static Set<Long> centresOfTenant(Map<Long, Long> tenantByCentre, Long tenantId) {
    return tenantByCentre.entrySet().stream()
        .filter(centre -> tenantId.equals(centre.getValue()))
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  private boolean isOfTenant(Chat chat, Long tenantId) {
    return tenantId.equals(chat.getChatOwner().getTenantId())
        || StringUtils.isNotBlank(chat.getMatrixRoomId())
            && sessionRepository
                .findByMatrixRoomId(chat.getMatrixRoomId())
                .filter(session -> tenantId.equals(session.getTenantId()))
                .isPresent();
  }

  /**
   * Deletes one group chat with its rooms.
   *
   * @param going the centres that are being deleted; the chat goes only if it has no other
   * @return whether it was still there
   * @throws RuntimeException when it was not deleted; it is kept and reported again on the next
   *     call
   */
  public boolean deleteChat(Chat candidate, Set<Long> going) {
    return inNewTransaction(
        () ->
            lock(candidate)
                .map(
                    chat -> {
                      if (!going.containsAll(centresOf(chat))) {
                        throw new AlsoAtAnotherTenantException(chat.getId());
                      }
                      return delete(chat);
                    })
                .orElse(false));
  }

  private boolean deleteOrLeave(Chat candidate, Long agencyId, Map<Long, Long> tenantByCentre) {
    var locked = lock(candidate);
    if (locked.isEmpty()) {
      return false; // Deleted since it was listed.
    }
    var chat = locked.get();
    var others = centresOf(chat).stream().filter(centre -> !agencyId.equals(centre)).toList();
    if (others.isEmpty()) {
      return delete(chat);
    }
    if (!others.stream().allMatch(other -> isSameTenant(agencyId, other, tenantByCentre))) {
      throw new AlsoAtAnotherTenantException(chat.getId());
    }
    chatAgencyRepository.removeCentre(chat.getId(), agencyId);
    log.info("Group chat {} stays at {} without deleted agency {}", chat.getId(), others, agencyId);
    return false;
  }

  private static boolean isSameTenant(Long centre, Long other, Map<Long, Long> tenantByCentre) {
    if (TenantContext.getCurrentTenant() == null) {
      return true; // There are not several Träger.
    }
    var tenant = tenantByCentre.getOrDefault(centre, CentreTenants.UNKNOWN);
    return !CentreTenants.UNKNOWN.equals(tenant) && tenant.equals(tenantByCentre.get(other));
  }

  /** Asked before any row is locked, and only if a chat has another centre at all. */
  private Map<Long, Long> tenantsWhenShared(Long agencyId, List<Chat> chats) {
    var centres = centresOf(chats).stream().map(ChatAgencyRow::agencyId).distinct().toList();
    return centres.stream().allMatch(agencyId::equals) || TenantContext.getCurrentTenant() == null
        ? Map.of()
        : centreTenants.of(centres);
  }

  private List<ChatAgencyRow> centresOf(List<Chat> chats) {
    return chats.isEmpty()
        ? List.of()
        : chatAgencyRepository.findAgencyIdsByChatIds(chats.stream().map(Chat::getId).toList());
  }

  private Set<Long> centresOf(Chat chat) {
    return centresOf(List.of(chat)).stream()
        .map(ChatAgencyRow::agencyId)
        .collect(Collectors.toSet());
  }

  private boolean inNewTransaction(BooleanSupplier step) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return Boolean.TRUE.equals(transaction.execute(status -> step.getAsBoolean()));
  }

  private Optional<Chat> lock(Chat candidate) {
    matrixCleanup.lockOwner(candidate.getChatOwner());
    return chatRepository.findByIdForUpdate(candidate.getId());
  }

  private boolean delete(Chat chat) {
    // Read before the records go: the prepared room is only known through the room history.
    var rooms = new LinkedHashSet<String>();
    if (StringUtils.isNotBlank(chat.getMatrixRoomId())) {
      rooms.add(chat.getMatrixRoomId());
    }
    roomHistory.preparedNextRoom(chat).ifPresent(rooms::add);
    chatService.deleteChatRecords(chat);
    deleteTechnicalSession(chat);
    // Last, inside this transaction: a room that stays open rolls the deletion back.
    rooms.forEach(room -> purgeStrictly(chat.getId(), room));
    return true;
  }

  /**
   * Marking the owner leaves the technical session where the chat may be handed over later. Without
   * its chat nothing would ever delete it. A members-only chat closes its case with its records.
   */
  private void deleteTechnicalSession(Chat chat) {
    if (chat.isMembersOnly() || StringUtils.isBlank(chat.getMatrixRoomId())) {
      return;
    }
    // It may be another Träger's by now, which the admin of this one does not see. The deletion
    // reads the row once more: outside this context it would find nothing and not fail either.
    TenantContext.runIn(
        TenantContext.TECHNICAL_TENANT_ID,
        () ->
            sessionRepository
                .findByMatrixRoomId(chat.getMatrixRoomId())
                .filter(GroupChatSystemAccounts::isTechnicalSession)
                .ifPresent(sessionDeleteService::deleteTechnicalSession));
  }

  private void purgeStrictly(Long chatId, String room) {
    if (!matrixCleanup.purgeUnjournaledRoom(room)) {
      throw new RoomNotPurgedException(chatId);
    }
  }

  /** The chat has a centre that is not being deleted; destroying it would take it from there. */
  static class AlsoAtAnotherTenantException extends RuntimeException {
    AlsoAtAnotherTenantException(Long chatId) {
      super("Group chat " + chatId + " also belongs to a centre of another Träger");
    }
  }

  /** A room of the chat may still be open; the chat is kept for the next call. */
  static class RoomNotPurgedException extends RuntimeException {
    RoomNotPurgedException(Long chatId) {
      super("A Matrix room of group chat " + chatId + " could not be purged");
    }
  }
}
