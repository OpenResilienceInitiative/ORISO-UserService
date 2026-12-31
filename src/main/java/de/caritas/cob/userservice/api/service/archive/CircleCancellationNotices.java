package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.service.notification.GroupChatLifecycleNotificationService;
import de.caritas.cob.userservice.api.service.notification.GroupChatNotificationRecipientService;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The notices in the app that a circle was deleted (ORISO-Frontend#2730, ORISO-Frontend#2974). The
 * deletion records on the circle, in its own transaction, that they are owed; they are written once
 * it has committed, so nobody reads of a cancellation that was rolled back. What could not be
 * written then is tried again by the minute run. A notice that a person already has is not written
 * twice.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CircleCancellationNotices {

  private static final int CIRCLES_PER_RUN = 20;

  /** A notice that still fails after a day no longer helps anybody. */
  private static final Duration GIVE_UP_AFTER = Duration.ofDays(1);

  private final ChatRepository chats;
  private final GroupChatNotificationRecipientService recipients;
  private final GroupChatLifecycleNotificationService notifications;
  private final Clock clock;

  /** Called in the transaction that deletes the circle. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void owe(Long chatId, String deletedById) {
    chats.oweCancellationNotice(chatId, deletedById, LocalDateTime.now(clock));
  }

  /** Newest first, so that circles which keep failing never hold up a new one. */
  public List<Long> owedCircles() {
    return chats.findIdsOwingCancellationNoticeSince(
        LocalDateTime.now(clock).minus(GIVE_UP_AFTER), PageRequest.of(0, CIRCLES_PER_RUN));
  }

  /** Never throws. Each notice commits on its own, whatever transaction the caller has. */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void publishOwed(Long chatId) {
    try {
      chats
          .findById(chatId)
          .filter(Chat::owesCancellationNotice)
          .ifPresent(circle -> publish(circle, circle.getCancellationNoticeOwedBy()));
    } catch (RuntimeException exception) {
      logFailure(chatId, exception);
    }
  }

  /**
   * One notice per person for the whole circle; whoever deleted it needs none (FE#1211). Never
   * throws: the circle is deleted and the mails are queued, and a missing notice must not undo
   * that.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void publish(Chat circle, String deletedById) {
    try {
      var everyoneTold =
          notifications.createCancelledNotifications(
              circle.getId(),
              null,
              null,
              circle.getMatrixRoomId(),
              null,
              circle.getChatModality() == Chat.ChatModality.VIDEO,
              recipients.resolveRecipientIds(circle).stream()
                  .filter(recipientId -> !recipientId.equals(deletedById))
                  .toList());
      if (everyoneTold) {
        chats.settleCancellationNotice(circle.getId());
      }
    } catch (RuntimeException exception) {
      logFailure(circle.getId(), exception);
    }
  }

  private static void logFailure(Long chatId, RuntimeException exception) {
    log.warn(
        "The cancellation notices of circle {} are not all written; the next run tries again",
        chatId,
        exception);
  }
}
