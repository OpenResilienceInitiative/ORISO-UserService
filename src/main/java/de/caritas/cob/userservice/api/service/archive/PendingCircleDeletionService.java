package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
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
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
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
  private final DeletedChatRooms deletedChatRooms;
  private final ChatMatrixRoomHistory roomHistory;
  private final GroupAppointmentSeriesEventProducer appointmentEvents;
  private final CircleEndService circleCalls;
  private final CircleCancellationNotices cancellationNotices;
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
    return delete(
        chatId,
        caller,
        Set.of(ConversationType.SELF_HELP),
        deletionSettingsService.readWindowForAdviceSeekerDeletion(ConversationType.SELF_HELP));
  }

  /**
   * ORISO-Frontend#2974: an admin deletes the circle, or the internal team chat, on purpose
   * together with its owner's account. The same path, so everybody in it gets the cancellation
   * mail, but without a read window: the next minute run deletes it once the mails are out.
   */
  @Transactional
  public Optional<Chat> deleteWithOwnerAccount(Long chatId, Consultant owner) {
    return delete(
        chatId,
        owner,
        Set.of(ConversationType.SELF_HELP, ConversationType.INTERNAL_GROUP),
        Duration.ZERO);
  }

  private Optional<Chat> delete(
      Long chatId, Consultant caller, Set<ConversationType> deletable, Duration readWindow) {
    var circle = lockedCircle(chatId, caller, deletable);
    if (circle.isDeletionPending()) {
      return Optional.empty();
    }
    appointmentEvents.recordSeriesDeleted(circle);
    var due = LocalDateTime.now(clock).plus(readWindow);
    chatRepository.markDeletionPending(chatId, due);
    // An internal team chat has no dates to cancel, so nobody gets a notice about it.
    if (ChatConverter.conversationTypeOf(circle) == ConversationType.SELF_HELP) {
      cancellationNotices.owe(chatId, caller.getId());
    }
    entityManager.refresh(circle);
    if (StringUtils.isNotBlank(circle.getMatrixRoomId())) {
      archiveTechnicalSession(circle.getMatrixRoomId());
      var rooms = roomsOf(circle);
      rooms.forEach(deletedChatRooms::close);
      rooms.forEach(circleCalls::endCallsOf);
    }
    deletionAuditService.recordAsCurrentActor(
        DeletionAuditTargetType.GROUP_CHAT,
        String.valueOf(chatId),
        circle.getChatOwner().getTenantId(),
        DeletionAuditOutcome.SCHEDULED);
    return Optional.of(circle);
  }

  /** The members are already in the room of the next date when a stop failed half-way. */
  private List<String> roomsOf(Chat circle) {
    return Stream.concat(
            Stream.of(circle.getMatrixRoomId()), roomHistory.preparedNextRoom(circle).stream())
        .distinct()
        .toList();
  }

  /** Owner row before the circle's, as every other group writer; then the latest committed row. */
  private Chat lockedCircle(Long chatId, Consultant caller, Set<ConversationType> deletable) {
    var observed = chatRepository.findById(chatId).orElseThrow(() -> notFound(chatId));
    requireOwnCircle(observed, caller, deletable);
    matrixCleanup.lockOwner(observed.getChatOwner());
    var circle = chatRepository.findByIdForUpdate(chatId).orElseThrow(() -> notFound(chatId));
    entityManager.refresh(circle, LockModeType.PESSIMISTIC_WRITE);
    if (!isOwner(circle, caller)) {
      throw new ConflictException("The circle changed its owner meanwhile");
    }
    return circle;
  }

  private static void requireOwnCircle(
      Chat chat, Consultant caller, Set<ConversationType> deletable) {
    if (!isOwner(chat, caller)) {
      throw new ForbiddenException("Only the owner can delete circle %s", chat.getId());
    }
    if (chat.isAppointmentRoom() || !deletable.contains(ChatConverter.conversationTypeOf(chat))) {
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

  private static NotFoundException notFound(Long chatId) {
    return new NotFoundException("Chat with id %s not found", chatId);
  }
}
