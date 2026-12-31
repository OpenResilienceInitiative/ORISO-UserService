package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** ORISO-Frontend#3064: the counsellor learns of the deletion and until when they can read. */
@ExtendWith(MockitoExtension.class)
class DeletionNoticeServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
  private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

  @Mock EventNotificationService notifications;
  @Mock SessionRepository sessionRepository;

  private DeletionNoticeService service;

  @BeforeEach
  void setUp() {
    service =
        new DeletionNoticeService(
            notifications, sessionRepository, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @AfterEach
  void tearDown() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void aDeletedChat_isAnnouncedWithItsDate_replacingAnEarlierNotice() {
    var session = session(7L, ConversationType.AGENCY_COUNSELLING);
    session.setDeletionDueAt(NOW_UTC.plusDays(14));

    service.chatDeletionScheduled(session);

    var inOrder = inOrder(notifications);
    inOrder.verify(notifications).removeDeletionScheduledNotification("consultant-1", 7L);
    inOrder
        .verify(notifications)
        .createDeletionScheduledNotification(session, NOW_UTC.plusDays(14));
  }

  @Test
  void aDeletedAccount_isAnnouncedForEveryChatExceptLiveChats() {
    var user = user(NOW_UTC.plusHours(48));
    var mail = session(7L, ConversationType.AGENCY_COUNSELLING);
    var live = session(8L, ConversationType.LIVE_CHAT);
    when(sessionRepository.findByUserUserId("asker-1")).thenReturn(List.of(mail, live));

    service.accountDeletionScheduled(user);

    verify(notifications).createDeletionScheduledNotification(mail, NOW_UTC.plusHours(48));
    verify(notifications, never()).createDeletionScheduledNotification(eq(live), any());
  }

  /** ORISO-Frontend#3066: the chats may belong to other Träger than the acting admin's. */
  @Test
  void aDeletedOrReactivatedAccount_isLookedUpAcrossAllTenants() {
    var tenantsOfTheLookup = new ArrayList<Long>();
    when(sessionRepository.findByUserUserId("asker-1"))
        .thenAnswer(
            i -> {
              tenantsOfTheLookup.add(TenantContext.getCurrentTenant());
              return List.of();
            });

    TenantContext.runIn(
        5L,
        () -> {
          service.accountDeletionScheduled(user(NOW_UTC.plusHours(48)));
          service.accountDeletionCancelled(user(null));
          assertThat(TenantContext.getCurrentTenant()).isEqualTo(5L);
        });

    assertThat(tenantsOfTheLookup)
        .containsExactly(TenantContext.TECHNICAL_TENANT_ID, TenantContext.TECHNICAL_TENANT_ID);
  }

  @Test
  void insideATransaction_theAccountIsLookedUpAcrossAllTenantsAfterTheCommit() {
    var tenantsOfTheLookup = new ArrayList<Long>();
    when(sessionRepository.findByUserUserId("asker-1"))
        .thenAnswer(
            i -> {
              tenantsOfTheLookup.add(TenantContext.getCurrentTenant());
              return List.of();
            });
    TransactionSynchronizationManager.initSynchronization();

    TenantContext.runIn(
        5L,
        () -> {
          service.accountDeletionScheduled(user(NOW_UTC.plusHours(48)));
          service.accountDeletionCancelled(user(null));
          assertThat(tenantsOfTheLookup).isEmpty();

          TransactionSynchronizationManager.getSynchronizations()
              .forEach(TransactionSynchronization::afterCommit);
          assertThat(TenantContext.getCurrentTenant()).isEqualTo(5L);
        });

    assertThat(tenantsOfTheLookup)
        .containsExactly(TenantContext.TECHNICAL_TENANT_ID, TenantContext.TECHNICAL_TENANT_ID);
  }

  @Test
  void aChatDueBeforeItsDeletedAccount_keepsTheEarlierDate() {
    var chat = session(7L, ConversationType.AGENCY_COUNSELLING);
    chat.setDeletionDueAt(NOW_UTC.plusHours(3));
    when(sessionRepository.findByUserUserId("asker-1")).thenReturn(List.of(chat));

    service.accountDeletionScheduled(user(NOW_UTC.plusHours(48)));

    verify(notifications).createDeletionScheduledNotification(chat, NOW_UTC.plusHours(3));
  }

  @Test
  void withoutAReadPeriod_nothingIsAnnounced() {
    var session = session(7L, ConversationType.AGENCY_COUNSELLING);
    session.setDeletionDueAt(NOW_UTC);

    service.chatDeletionScheduled(session);

    verify(notifications, never()).createDeletionScheduledNotification(any(), any());
  }

  @Test
  void aReactivatedAccount_takesTheNoticeBack_butKeepsTheOneOfAChatDeletedOnItsOwn() {
    var user = user(null);
    var kept = session(7L, ConversationType.AGENCY_COUNSELLING);
    var deleted = session(9L, ConversationType.AGENCY_COUNSELLING);
    deleted.setDeletionDueAt(NOW_UTC.plusDays(3));
    when(sessionRepository.findByUserUserId("asker-1")).thenReturn(List.of(kept, deleted));

    service.accountDeletionCancelled(user);

    verify(notifications).removeDeletionScheduledNotification("consultant-1", 7L);
    verify(notifications, never()).createDeletionScheduledNotification(eq(kept), any());
    verify(notifications).createDeletionScheduledNotification(deleted, NOW_UTC.plusDays(3));
  }

  @Test
  void insideATransaction_theNoticeWaitsForTheCommit() {
    TransactionSynchronizationManager.initSynchronization();
    var session = session(7L, ConversationType.AGENCY_COUNSELLING);
    session.setDeletionDueAt(NOW_UTC.plusDays(14));

    service.chatDeletionScheduled(session);
    verifyNoInteractions(notifications);

    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    verify(notifications).createDeletionScheduledNotification(session, NOW_UTC.plusDays(14));
  }

  @Test
  void aFailedNotice_neverStopsTheDeletion() {
    var session = session(7L, ConversationType.AGENCY_COUNSELLING);
    session.setDeletionDueAt(NOW_UTC.plusDays(14));
    doThrow(new IllegalStateException("db"))
        .when(notifications)
        .createDeletionScheduledNotification(any(), any());

    assertThatCode(() -> service.chatDeletionScheduled(session)).doesNotThrowAnyException();
  }

  @Test
  void aChatNobodyHadAccepted_hasNoOneToTell() {
    var session = session(7L, ConversationType.AGENCY_COUNSELLING);
    session.setConsultant(null);

    service.chatDeletionCancelled(session);

    verifyNoInteractions(notifications);
  }

  private static User user(LocalDateTime readableUntil) {
    var user = new User();
    user.setUserId("asker-1");
    user.setDeletionReadOnlyUntil(readableUntil);
    return user;
  }

  private static Session session(Long id, ConversationType type) {
    var consultant = new Consultant();
    consultant.setId("consultant-1");
    var session = new Session();
    session.setId(id);
    session.setConversationType(type);
    session.setConsultant(consultant);
    return session;
  }
}
