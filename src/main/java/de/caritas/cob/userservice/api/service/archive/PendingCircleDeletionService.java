package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.matrix.CircleEndService;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#2730, ADR-049 (Frank, 22 Dec 2026): a self-help circle its owner deletes goes into
 * the archive first. Its dates are cancelled at once, with a mail to everybody in it; the chat
 * stays read-only for everybody until the group-chat read window ({@code
 * deletion.chatType.GROUP_CHAT.readWindow}) has passed. {@code PendingCircleDeletionPurgeService}
 * then deletes it.
 *
 * <p>The window is fixed on the circle when it is deleted, so a later change of the setting never
 * moves a date that was already shown (D2). There is no way back: the cancellations are sent.
 */
@Service
@RequiredArgsConstructor
public class PendingCircleDeletionService {

  private final ChatRepository chatRepository;
  private final SessionRepository sessionRepository;
  private final GroupChatMatrixCleanupService matrixCleanup;
  private final MatrixSynapseService matrixSynapseService;
  private final GroupAppointmentSeriesEventProducer appointmentEvents;
  private final CircleEndService circleCalls;
  private final DeletionSettingsService deletionSettingsService;
  private final DeletionAuditService deletionAuditService;
  private final EntityManager entityManager;
  private final Clock clock;

  /**
   * Everything or nothing: a Matrix room that cannot be made read-only answers 502 and leaves the
   * circle, its dates and its mails as they were.
   *
   * @return the circle that was deleted now; empty when it already was, so nobody is told twice
   */
  @Transactional
  public Optional<Chat> schedule(Long chatId, Consultant caller) {
    var circle = lockedCircle(chatId, caller);
    if (circle.isDeletionPending()) {
      return Optional.empty();
    }
    appointmentEvents.recordSeriesDeleted(circle);
    var due =
        LocalDateTime.now(clock)
            .plus(
                deletionSettingsService.readWindowForAdviceSeekerDeletion(
                    ConversationType.SELF_HELP));
    chatRepository.markDeletionPending(chatId, due);
    entityManager.refresh(circle);
    if (StringUtils.isNotBlank(circle.getMatrixRoomId())) {
      archiveTechnicalSession(circle.getMatrixRoomId());
      makeReadOnly(circle);
      circleCalls.endCallsOf(circle.getMatrixRoomId());
    }
    deletionAuditService.recordAsCurrentActor(
        DeletionAuditTargetType.GROUP_CHAT,
        String.valueOf(chatId),
        circle.getChatOwner().getTenantId(),
        DeletionAuditOutcome.SCHEDULED);
    return Optional.of(circle);
  }

  /** Owner row before the circle's, as every other group writer; then the latest committed row. */
  private Chat lockedCircle(Long chatId, Consultant caller) {
    var observed = chatRepository.findById(chatId).orElseThrow(() -> notFound(chatId));
    requireOwnCircle(observed, caller);
    matrixCleanup.lockOwner(observed.getChatOwner());
    var circle = chatRepository.findByIdForUpdate(chatId).orElseThrow(() -> notFound(chatId));
    entityManager.refresh(circle, LockModeType.PESSIMISTIC_WRITE);
    if (!isOwner(circle, caller)) {
      throw new ConflictException("The circle changed its owner meanwhile");
    }
    return circle;
  }

  private static void requireOwnCircle(Chat chat, Consultant caller) {
    if (!isOwner(chat, caller)) {
      throw new ForbiddenException("Only the owner can delete circle %s", chat.getId());
    }
    if (chat.isAppointmentRoom()
        || ChatConverter.conversationTypeOf(chat) != ConversationType.SELF_HELP) {
      throw new BadRequestException("Only a self-help circle is deleted through the archive");
    }
  }

  private static boolean isOwner(Chat chat, Consultant caller) {
    return chat.getChatOwner() != null
        && Objects.equals(chat.getChatOwner().getId(), caller.getId());
  }

  /** The session every group chat has next to it leaves the open lists together with the circle. */
  private void archiveTechnicalSession(String roomId) {
    sessionRepository
        .findByMatrixRoomId(roomId)
        .filter(GroupChatSystemAccounts::isTechnicalSession)
        .ifPresent(
            session -> {
              session.setStatus(SessionStatus.IN_ARCHIVE);
              sessionRepository.save(session);
            });
  }

  private void makeReadOnly(Chat circle) {
    var room = circle.getMatrixRoomId();
    if (!matrixSynapseService.makeGroupRoomReadOnly(room, circle.getChatOwner().getMatrixUserId())
        // Nothing is left to write into; the circle must still be deletable.
        && !matrixSynapseService.isRoomConfirmedGone(room)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.MATRIX_ROOM_NOT_CLOSED, HttpStatus.BAD_GATEWAY);
    }
  }

  private static NotFoundException notFound(Long chatId) {
    return new NotFoundException("Chat with id %s not found", chatId);
  }
}
