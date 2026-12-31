package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.DeleteMatrixUserAction;
import de.caritas.cob.userservice.api.workflow.delete.action.MatrixAccountUse;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

/** Action to delete a Matrix user account and associated counselling rooms. */
@Slf4j
@Component
public class DeleteMatrixConsultantAction extends DeleteMatrixUserAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull ChatRepository chatRepository;
  private final @NonNull GroupChatParticipantRepository participantRepository;
  private final @NonNull ChatMatrixRoomHistory roomHistory;

  public DeleteMatrixConsultantAction(
      @NonNull MatrixSynapseService matrixSynapseService,
      @NonNull SessionRepository sessionRepository,
      @NonNull ConsultantRepository consultantRepository,
      @NonNull UserRepository userRepository,
      @NonNull ChatRepository chatRepository,
      @NonNull GroupChatParticipantRepository participantRepository,
      @NonNull ChatMatrixRoomHistory roomHistory) {
    super(matrixSynapseService);
    this.matrixSynapseService = matrixSynapseService;
    this.sessionRepository = sessionRepository;
    this.consultantRepository = consultantRepository;
    this.userRepository = userRepository;
    this.chatRepository = chatRepository;
    this.participantRepository = participantRepository;
    this.roomHistory = roomHistory;
  }

  /**
   * Deletes the given {@link ConsultantDeletionWorkflowDTO}s consultant related Matrix account and
   * purges associated Matrix rooms.
   *
   * @param actionTarget the {@link ConsultantDeletionWorkflowDTO}
   */
  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    try {
      Consultant consultant = actionTarget.getConsultant();
      var sessionRooms = lockingOutOnFailure(consultant, () -> roomsOfSessionsHeldBy(consultant));
      // Read before anything is purged: when this fails, the next run tries again.
      var groupRooms =
          lockingOutOnFailure(
              consultant, () -> roomsOfGroupsThatOutlive(actionTarget, sessionRooms));
      sessionRooms.stream()
          .filter(room -> !groupRooms.contains(room))
          .forEach(this::purgeMatrixRoom);
      if (usernameAlreadyReleased(consultant)) {
        // An earlier run deactivated this account and released the name. A new counsellor may have
        // taken the name and reactivated the account since, and they may themselves be in a
        // cancellable deletion, so this row never touches the account again (#1489).
        return;
      }
      if (MatrixAccountUse.isUsedByAnotherPerson(
          consultantRepository, userRepository, consultant.getMatrixUserId(), consultant.getId())) {
        // Two accounts share this Matrix id, or the row survived an earlier failed run and somebody
        // took the released name, which reactivated the account for them (#1489).
        return;
      }
      lockingOutOnFailure(
          consultant,
          () -> {
            keepRoomsOwned(groupRooms, consultant.getMatrixUserId());
            return null;
          });
      deactivateMatrixUser(consultant.getMatrixUserId());
    } catch (Exception e) {
      appendErrorsForSourceType(
          actionTarget.getDeletionWorkflowErrors(),
          CONSULTANT,
          actionTarget.getConsultant().getMatrixUserId(),
          e);
    }
  }

  /**
   * The same preparation for a counsellor who was deleted at once, whose account is closed ahead of
   * the final deletion: closing takes it out of its rooms just as finally. Which of their own group
   * chats go is not decided yet, so each one that is not being deleted counts as staying.
   *
   * @throws RuntimeException if a room could not be looked up or prepared; the account must then
   *     stay open, and the person is locked out of it
   */
  public void keepRoomsOwnedBeforeClosing(Consultant leaving) {
    lockingOutOnFailure(
        leaving,
        () -> {
          prepareRoomsOfOneDeletedAtOnce(leaving);
          return null;
        });
  }

  private void prepareRoomsOfOneDeletedAtOnce(Consultant leaving) {
    var target = new ConsultantDeletionWorkflowDTO(leaving, new ArrayList<>());
    var sessionRooms =
        TenantContext.supplyAcrossTenants(
            () -> {
              chatRepository.findByChatOwnerId(leaving.getId()).stream()
                  .filter(chat -> !chat.isDeletionPending())
                  .forEach(chat -> target.getKeptChatIds().add(chat.getId()));
              return roomsOfSessionsHeldBy(leaving);
            });
    keepRoomsOwned(roomsOfGroupsThatOutlive(target, sessionRooms), leaving.getMatrixUserId());
  }

  /**
   * While the rooms cannot be prepared, the account has to stay open for the next run, but the
   * deleted person must not use it until then. Each failed run locks them out again.
   */
  private <T> T lockingOutOnFailure(Consultant leaving, Supplier<T> preparation) {
    try {
      return preparation.get();
    } catch (RuntimeException failure) {
      lockOut(leaving);
      throw failure;
    }
  }

  /**
   * Resets the password and ends all logins, without leaving a room or deactivating. Only for a
   * deleted counsellor, and under the same guards as the deactivation: never an account that may be
   * somebody else's by now. Never throws, so that the preparation's own failure is reported.
   */
  private void lockOut(Consultant leaving) {
    var matrixUserId = leaving.getMatrixUserId();
    try {
      if (isBlank(matrixUserId)
          || leaving.getDeleteDate() == null
          || leaving.isMatrixAccountClosed()
          || usernameAlreadyReleased(leaving)
          || MatrixAccountUse.isUsedByAnotherPerson(
              consultantRepository, userRepository, matrixUserId, leaving.getId())) {
        return;
      }
      if (!matrixSynapseService.resetPasswordAndLogOut(matrixUserId)) {
        log.error(
            "Could not lock deleted counsellor {} out of their Matrix account; the next run tries"
                + " again",
            leaving.getId());
      }
    } catch (RuntimeException exception) {
      log.error(
          "Could not lock deleted counsellor {} out of their Matrix account",
          leaving.getId(),
          exception);
    }
  }

  private List<String> roomsOfSessionsHeldBy(Consultant consultant) {
    return sessionRepository.findByConsultantId(consultant.getId(), Pageable.unpaged()).stream()
        .map(Session::getMatrixRoomId)
        .toList();
  }

  /**
   * The rooms of the group chats that stay when this account goes: those kept because nobody could
   * take them over, and those somebody else owns by now, where the person still takes part or still
   * holds the session next to the chat (after a transfer of primary ownership). Each with the
   * already prepared room of its next date.
   */
  private Set<String> roomsOfGroupsThatOutlive(
      ConsultantDeletionWorkflowDTO actionTarget, List<String> sessionRooms) {
    var leaving = actionTarget.getConsultant().getId();
    return TenantContext.supplyAcrossTenants(
        () -> {
          var chats = new ArrayList<Chat>();
          chatRepository.findAllById(actionTarget.getKeptChatIds()).forEach(chats::add);
          var takesPartIn =
              participantRepository.findByConsultantId(leaving).stream()
                  .map(GroupChatParticipant::getSeriesId)
                  .filter(Objects::nonNull)
                  .collect(Collectors.toSet());
          var others = new ArrayList<Chat>();
          chatRepository.findAllById(takesPartIn).forEach(others::add);
          var held = sessionRooms.stream().filter(Objects::nonNull).collect(Collectors.toSet());
          if (!held.isEmpty()) {
            others.addAll(chatRepository.findByMatrixRoomIdIn(held));
          }
          others.stream()
              .filter(chat -> !chat.isDeletionPending() && isOwnedBySomebodyElse(chat, leaving))
              .forEach(chats::add);

          var rooms = new LinkedHashSet<>(actionTarget.getKeptRoomIds());
          for (var chat : chats) {
            if (chat.getMatrixRoomId() != null) {
              rooms.add(chat.getMatrixRoomId());
              rooms.addAll(roomHistory.recordedNextRooms(chat));
            }
          }
          return rooms;
        });
  }

  private static boolean isOwnedBySomebodyElse(Chat chat, String consultantId) {
    return chat.getChatOwner() != null && !consultantId.equals(chat.getChatOwner().getId());
  }

  /**
   * Deactivating the account takes it out of its rooms. Where it is the only one holding the
   * owner's level in a group chat that stays, the technical admin gets that level first, or nobody
   * could ever raise a new owner.
   *
   * @throws IllegalStateException if a room could not be prepared; the account then stays
   */
  private void keepRoomsOwned(Set<String> roomIds, String matrixUserId) {
    if (isBlank(matrixUserId)) {
      return;
    }
    for (var roomId : roomIds) {
      if (!matrixSynapseService.keepRoomOwnedWithout(roomId, matrixUserId)) {
        throw new IllegalStateException(ERROR_REASON);
      }
    }
  }

  /**
   * Reads the row again instead of trusting the workflow's snapshot: a run that outlived its hard
   * delete claim may hold a copy from before another run released the name.
   */
  private boolean usernameAlreadyReleased(Consultant consultant) {
    if (DeleteDatabaseConsultantAction.hasReleasedUsername(consultant)) {
      return true;
    }
    return TenantContext.supplyAcrossTenants(
            () -> consultantRepository.findById(consultant.getId()))
        .map(DeleteDatabaseConsultantAction::hasReleasedUsername)
        .orElse(false);
  }
}
