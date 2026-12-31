package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static org.apache.commons.collections4.CollectionUtils.isNotEmpty;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Action to delete chats owned by a {@link Consultant}. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteChatAction implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private static final String MATRIX_ROOM_ERROR_REASON = "Unable to delete Matrix room";

  private final @NonNull ChatRepository chatRepository;
  private final @NonNull ChatMatrixRoomRepository chatMatrixRoomRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull de.caritas.cob.userservice.api.service.ChatService chatService;
  private final @NonNull de.caritas.cob.userservice.api.service.matrixgroup
          .GroupMatrixLifecycleCleanup
      participationHistory;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull SessionDeleteService sessionDeleteService;
  private final @NonNull PlatformTransactionManager transactionManager;

  /**
   * Purges the Matrix rooms of all chats and deletes the chats in the database. Only the chat's
   * rows know its rooms: a chat with a room that cannot be purged stays, keeps the account row with
   * it, and the next run tries again (ORISO-Frontend#2974). Chats that {@link
   * HandOverGroupsAtOtherCentresAction} kept are left alone.
   *
   * @param actionTarget the {@link ConsultantDeletionWorkflowDTO} containing the {@link Consultant}
   */
  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    var chatsByChatOwner =
        this.chatRepository.findByChatOwner(actionTarget.getConsultant()).stream()
            .filter(chat -> !actionTarget.getKeptChatIds().contains(chat.getId()))
            .toList();

    try {
      for (var chat : chatsByChatOwner) participationHistory.deleteSeries(chat);
    } catch (RuntimeException failure) {
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(CONSULTANT)
                  .deletionTargetType(DeletionTargetType.MATRIX)
                  .identifier(actionTarget.getConsultant().getId())
                  .reason("Unable to clear group participation receipts")
                  .timestamp(nowInUtc())
                  .build());
      return;
    }
    var workflowErrors = new ArrayList<DeletionWorkflowError>();
    var chatsWithoutRooms = new ArrayList<Chat>();
    var runStillOwned = actionTarget.getRunStillOwned();
    var recordedRooms = recordedRoomsOf(chatsByChatOwner);
    for (var chat : chatsByChatOwner) {
      // Every room is tried: one that cannot be purged must not keep the others readable.
      var unpurged = new ArrayList<String>();
      for (var room : roomsOf(chat, recordedRooms.getOrDefault(chat.getId(), List.of()))) {
        if (!runStillOwned.getAsBoolean()) {
          // Another run took over: it finds the chats again, and a purged room counts as gone.
          return;
        }
        if (!isPurged(room)) {
          unpurged.add(room);
        }
      }
      if (unpurged.isEmpty()) {
        chatsWithoutRooms.add(chat);
      }
      unpurged.forEach(room -> workflowErrors.add(roomError(room)));
    }

    deleteDatabaseChat(chatsWithoutRooms, workflowErrors, runStillOwned);
    actionTarget.getDeletionWorkflowErrors().addAll(workflowErrors);
  }

  /** One read for all chats: the recorded rooms of earlier and prepared dates, by chat id. */
  private java.util.Map<Long, List<String>> recordedRoomsOf(List<Chat> chats) {
    var ids = chats.stream().map(Chat::getId).filter(java.util.Objects::nonNull).toList();
    var byChat = new java.util.HashMap<Long, List<String>>();
    if (ids.isEmpty()) {
      return byChat;
    }
    for (var room : chatMatrixRoomRepository.findBySeries_IdInOrderByOccurrenceIndexAsc(ids)) {
      byChat
          .computeIfAbsent(room.getSeries().getId(), id -> new ArrayList<>())
          .add(room.getRoomId());
    }
    return byChat;
  }

  /** The current room and those of earlier and prepared dates. */
  private static Set<String> roomsOf(Chat chat, List<String> recorded) {
    var rooms = new LinkedHashSet<String>();
    rooms.add(chat.getMatrixRoomId());
    rooms.addAll(recorded);
    rooms.removeIf(StringUtils::isBlank);
    return rooms;
  }

  private boolean isPurged(String matrixRoomId) {
    try {
      if (matrixSynapseService.purgeRoom(matrixRoomId)) {
        return true;
      }
      log.error("UserService delete workflow error: Unable to purge Matrix room {}", matrixRoomId);
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
    }
    return false;
  }

  private static DeletionWorkflowError roomError(String matrixRoomId) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(CONSULTANT)
        .deletionTargetType(DeletionTargetType.MATRIX)
        .identifier(matrixRoomId)
        .reason(MATRIX_ROOM_ERROR_REASON)
        .timestamp(nowInUtc())
        .build();
  }

  private void deleteDatabaseChat(
      List<Chat> chatsByChatOwner,
      List<DeletionWorkflowError> workflowErrors,
      BooleanSupplier runStillOwned) {
    if (isNotEmpty(chatsByChatOwner)) {
      try {
        // The delete of a stopped group chat (ORISO-Admin#1523): a plain row delete was blocked by
        // its participants and moved dates, and the chat then blocked the counsellor's row.
        for (var chat : chatsByChatOwner) {
          if (!runStillOwned.getAsBoolean()) {
            return;
          }
          new TransactionTemplate(transactionManager)
              .executeWithoutResult(status -> deleteWithTechnicalSession(chat));
        }
      } catch (Exception e) {
        log.error("UserService delete workflow error: ", e);
        workflowErrors.add(
            DeletionWorkflowError.builder()
                .deletionSourceType(CONSULTANT)
                .deletionTargetType(DeletionTargetType.DATABASE)
                .identifier(chatsByChatOwner.iterator().next().getChatOwner().getId())
                .reason("Unable to delete chats in database")
                .timestamp(nowInUtc())
                .build());
      }
    }
  }

  /**
   * Marking the account deletes the technical session of a group chat already, unless the chat was
   * to be handed over (ORISO-Frontend#3066). Without its chat nothing would ever delete it. The
   * session of a members-only chat is closed with the chat's records.
   */
  private void deleteWithTechnicalSession(Chat chat) {
    chatService.deleteChatRecords(chat);
    if (chat.isMembersOnly()) {
      return;
    }
    Optional.ofNullable(chat.getMatrixRoomId())
        .flatMap(sessionRepository::findByMatrixRoomId)
        .filter(GroupChatSystemAccounts::isTechnicalSession)
        .ifPresent(sessionDeleteService::deleteTechnicalSession);
  }
}
