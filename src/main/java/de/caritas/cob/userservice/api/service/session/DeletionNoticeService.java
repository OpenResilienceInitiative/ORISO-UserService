package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.function.Consumer;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * ORISO-Frontend#3064, ADR-049 D1: tells the assigned counsellor that an advice seeker deleted a
 * chat or their whole account, and until when the chat can still be read. One notice per chat; a
 * later deletion replaces it, and it goes when the deletion is called off or carried out.
 *
 * <p>Best effort and only after the commit: a notice must never stop a deletion, which is a
 * data-protection obligation, and a deletion that rolls back must not announce itself.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeletionNoticeService {

  private final @NonNull EventNotificationService eventNotificationService;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull Clock clock;

  /** The advice seeker deleted this one chat ({@link Session#getDeletionDueAt()} is set). */
  public void chatDeletionScheduled(Session session) {
    var readableUntil = session.getDeletionDueAt();
    afterCommit(session.getId(), () -> replace(session, readableUntil));
  }

  /** The advice seeker took the deletion of this chat back. */
  public void chatDeletionCancelled(Session session) {
    afterCommit(session.getId(), () -> remove(session));
  }

  /**
   * The advice seeker's account is deleted, and all their chats with it once the account's own
   * period ends. A live chat is left out: it goes with the live-chat clean-up, whose date the
   * counsellor already sees on the ended chat.
   */
  public void accountDeletionScheduled(User user) {
    var readableUntil = user.getDeletionReadOnlyUntil();
    afterCommit(
        user.getUserId(),
        () ->
            forEveryChatOf(
                user,
                session -> {
                  if (!LiveChatRetention.isLiveChat(session)) {
                    replace(session, earlier(session.getDeletionDueAt(), readableUntil));
                  }
                }));
  }

  /**
   * The account was reactivated. A chat the advice seeker had deleted on its own keeps its date, so
   * its notice comes back with it.
   */
  public void accountDeletionCancelled(User user) {
    afterCommit(
        user.getUserId(),
        () -> forEveryChatOf(user, session -> replace(session, session.getDeletionDueAt())));
  }

  /**
   * An advice seeker may counsel with several Träger (ORISO-Frontend#3066), and the account goes
   * with all their chats. So the counsellors at another Träger than the acting admin's are told as
   * well; every notice belongs to the Träger of its chat.
   */
  private void forEveryChatOf(User user, Consumer<Session> work) {
    TenantContext.runIn(
        TenantContext.TECHNICAL_TENANT_ID,
        () ->
            sessionRepository
                .findByUserUserId(user.getUserId())
                .forEach(session -> bestEffort(session.getId(), () -> work.accept(session))));
  }

  /** A chat already due before the account goes at its own, earlier time. */
  private static LocalDateTime earlier(LocalDateTime chatDueAt, LocalDateTime accountUntil) {
    return chatDueAt != null && accountUntil != null && chatDueAt.isBefore(accountUntil)
        ? chatDueAt
        : accountUntil;
  }

  private void replace(Session session, LocalDateTime readableUntil) {
    remove(session);
    // Without a period there is nothing left to read; "session.asker_deleted" follows at once.
    if (readableUntil == null || !readableUntil.isAfter(LocalDateTime.now(clock))) {
      return;
    }
    eventNotificationService.createDeletionScheduledNotification(session, readableUntil);
  }

  private void remove(Session session) {
    if (session.getConsultant() != null) {
      eventNotificationService.removeDeletionScheduledNotification(
          session.getConsultant().getId(), session.getId());
    }
  }

  private void afterCommit(Object subject, Runnable work) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      bestEffort(subject, work);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            bestEffort(subject, work);
          }
        });
  }

  private void bestEffort(Object subject, Runnable work) {
    try {
      work.run();
    } catch (RuntimeException ex) {
      log.warn("Could not update the deletion notice for {}", subject, ex);
    }
  }
}
