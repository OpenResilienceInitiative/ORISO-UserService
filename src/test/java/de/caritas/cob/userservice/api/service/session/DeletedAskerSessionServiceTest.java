package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.DeletedAskerSession;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.DeletedAskerSessionRepository;
import de.caritas.cob.userservice.api.port.out.EventNotificationRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkChatType;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** ORISO-Frontend#1159: placeholder for a deleted advice-seeker chat. */
@ExtendWith(MockitoExtension.class)
class DeletedAskerSessionServiceTest {

  @InjectMocks private DeletedAskerSessionService underTest;
  @Mock private DeletedAskerSessionRepository repository;
  @Mock private EventNotificationRepository notifications;
  @Mock private EventNotificationService eventNotificationService;
  @Mock private PlatformTransactionManager transactionManager;
  @Mock private SessionRepository sessionRepository;

  @BeforeEach
  void setUp() {
    setField(underTest, "retentionDays", 30);
  }

  private static Session assignedSession() {
    var consultant = new Consultant();
    consultant.setId("consultant-1");
    var session = new Session();
    session.setId(77L);
    session.setConsultant(consultant);
    session.setAgencyId(5L);
    session.setTenantId(3L);
    return session;
  }

  @Test
  void recordDeletion_savesAPlaceholderWithoutPersonalDataAndOneTimelineEntry() {
    var captor = ArgumentCaptor.forClass(DeletedAskerSession.class);

    underTest.recordDeletion(placeholder());

    verify(repository).save(captor.capture());
    var saved = captor.getValue();
    assertThat(saved.getConsultantId()).isEqualTo("consultant-1");
    assertThat(saved.getFormerSessionId()).isEqualTo(77L);
    assertThat(saved.getAgencyId()).isEqualTo(5L);
    assertThat(saved.getTenantId()).isEqualTo(3L);
    assertThat(saved.getDeletedAt()).isNotNull();
    verify(eventNotificationService)
        .createEventOnce(
            eq("session.asker_deleted:77"),
            eq("consultant-1"),
            eq("session.asker_deleted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            anyString(),
            anyString(),
            isNull(),
            eq("/sessions/consultant/sessionView/deleted/77"),
            isNull(),
            eq(3L));
  }

  private static DeletedAskerSessionService.Placeholder placeholder() {
    return DeletedAskerSessionService.Placeholder.of(assignedSession()).orElseThrow();
  }

  @Test
  void placeholder_capturesOnlyCounsellorCentreTenantAndFormerId() {
    assertThat(placeholder())
        .isEqualTo(new DeletedAskerSessionService.Placeholder("consultant-1", 77L, 5L, 3L));
  }

  @Test
  void placeholder_isEmpty_When_noCounsellorHadAcceptedTheCase() {
    var session = assignedSession();
    session.setConsultant(null);

    assertThat(DeletedAskerSessionService.Placeholder.of(session)).isEmpty();
    assertThat(DeletedAskerSessionService.Placeholder.of(null)).isEmpty();
  }

  @Test
  void recordDeletion_addsNoSecondPlaceholder_When_theDeletionIsRetried() {
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.of(DeletedAskerSession.builder().formerSessionId(77L).build()));

    underTest.recordDeletion(placeholder());

    verify(repository, never()).save(any());
  }

  @Test
  void recordDeletion_addsNoTimelineEntry_When_theCounsellorArchivedTheChatBeforehand() {
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(
            Optional.of(
                DeletedAskerSession.builder()
                    .formerSessionId(77L)
                    .archivedAt(LocalDateTime.now(ZoneOffset.UTC))
                    .build()));

    underTest.recordDeletion(placeholder());

    verify(repository, never()).save(any());
    // The date in "still readable until …" has passed, but nothing new is announced.
    verify(eventNotificationService).removeDeletionScheduledNotification("consultant-1", 77L);
    org.mockito.Mockito.verifyNoMoreInteractions(eventNotificationService);
  }

  @Test
  void archive_leavesAnArchivedPlaceholder_When_theAdviceSeekerIsOnlyMarkedForDeletion() {
    var session = assignedSession();
    var user = new User();
    user.setDeleteDate(LocalDateTime.now());
    session.setUser(user);
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.empty());
    when(sessionRepository.findById(77L)).thenReturn(Optional.of(session));
    var captor = ArgumentCaptor.forClass(DeletedAskerSession.class);

    assertThat(underTest.archive("consultant-1", 77L)).isTrue();

    verify(repository).save(captor.capture());
    assertThat(captor.getValue().getArchivedAt()).isNotNull();
    assertThat(captor.getValue().getAgencyId()).isEqualTo(5L);
  }

  /**
   * A deleted direct-link guest keeps no delete date; only its temporary account is marked deleted.
   * The list shows the chat as deleted, so the counsellor must be able to archive it (Frank,
   * 2026-12-01).
   */
  @Test
  void archive_leavesAnArchivedPlaceholder_When_theDirectLinkGuestWasDeleted() {
    var session = assignedSession();
    var guest = new User();
    guest.setTemporaryAccount(true);
    guest.setTemporaryAccountSnapshot(
        TemporaryAccountSnapshot.builder()
            .medium(InviteLinkChatType.CHAT)
            .deletedAt(LocalDateTime.now())
            .build());
    session.setUser(guest);
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.empty());
    when(sessionRepository.findById(77L)).thenReturn(Optional.of(session));
    var captor = ArgumentCaptor.forClass(DeletedAskerSession.class);

    assertThat(underTest.archive("consultant-1", 77L)).isTrue();

    verify(repository).save(captor.capture());
    assertThat(captor.getValue().getArchivedAt()).isNotNull();
  }

  @Test
  void archive_refuses_When_theDirectLinkGuestIsStillActive() {
    var session = assignedSession();
    var guest = new User();
    guest.setTemporaryAccount(true);
    guest.setTemporaryAccountSnapshot(
        TemporaryAccountSnapshot.builder().medium(InviteLinkChatType.CHAT).build());
    session.setUser(guest);
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.empty());
    when(sessionRepository.findById(77L)).thenReturn(Optional.of(session));

    assertThat(underTest.archive("consultant-1", 77L)).isFalse();
    verify(repository, never()).save(any());
  }

  @Test
  void archive_refuses_When_theAdviceSeekerIsNotMarkedForDeletion() {
    var session = assignedSession();
    session.setUser(new User());
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.empty());
    when(sessionRepository.findById(77L)).thenReturn(Optional.of(session));

    assertThat(underTest.archive("consultant-1", 77L)).isFalse();
    verify(repository, never()).save(any());
  }

  @Test
  void archive_refuses_When_theMarkedChatBelongsToAnotherCounsellor() {
    var session = assignedSession();
    var user = new User();
    user.setDeleteDate(LocalDateTime.now());
    session.setUser(user);
    when(repository.findByConsultantIdAndFormerSessionId("consultant-2", 77L))
        .thenReturn(Optional.empty());
    when(sessionRepository.findById(77L)).thenReturn(Optional.of(session));

    assertThat(underTest.archive("consultant-2", 77L)).isFalse();
    verify(repository, never()).save(any());
  }

  @Test
  void recordDeletion_stillCreatesTheTimelineEntry_When_savingThePlaceholderFails() {
    when(repository.findByConsultantIdAndFormerSessionId(any(), any()))
        .thenThrow(new RuntimeException("db down"));

    assertDoesNotThrow(() -> underTest.recordDeletion(placeholder()));
    assertIndependentTransactions();
    verify(eventNotificationService)
        .createEventOnce(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void recordDeletion_keepsThePlaceholder_When_theTimelineEntryFails() {
    org.mockito.Mockito.doThrow(new RuntimeException("feed down"))
        .when(eventNotificationService)
        .createEventOnce(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

    assertDoesNotThrow(() -> underTest.recordDeletion(placeholder()));
    assertIndependentTransactions();
    verify(repository).save(any());
  }

  private void assertIndependentTransactions() {
    var definitions =
        ArgumentCaptor.forClass(org.springframework.transaction.TransactionDefinition.class);
    verify(transactionManager, org.mockito.Mockito.times(2)).getTransaction(definitions.capture());
    assertThat(definitions.getAllValues())
        .allMatch(
            definition ->
                definition.getPropagationBehavior()
                    == org.springframework.transaction.TransactionDefinition
                        .PROPAGATION_REQUIRES_NEW);
  }

  @Test
  void recordDeletionAfterCommit_waitsForTheDeletionToCommit() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      underTest.recordDeletionAfterCommit(placeholder());

      verifyNoInteractions(repository, eventNotificationService);

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(TransactionSynchronization::afterCommit);

      verify(repository).save(any());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void recordDeletionAfterCommit_recordsNothing_When_theDeletionRollsBack() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      underTest.recordDeletionAfterCommit(placeholder());

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

      verifyNoInteractions(repository, eventNotificationService);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void findForConsultant_readsOnlyActivePlaceholdersInsideTheRetentionWindow() {
    var cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    when(repository.findByConsultantIdAndArchivedAtIsNullAndDeletedAtAfterOrderByDeletedAtDesc(
            eq("consultant-1"), cutoff.capture()))
        .thenReturn(List.of());

    underTest.findForConsultant("consultant-1", false);

    var expected = LocalDateTime.now(ZoneOffset.UTC).minusDays(30);
    assertThat(cutoff.getValue()).isBetween(expected.minusMinutes(1), expected.plusMinutes(1));
  }

  @Test
  void findForConsultant_readsTheArchivedPlaceholders_When_askedForTheArchive() {
    var archived =
        DeletedAskerSession.builder()
            .consultantId("consultant-1")
            .formerSessionId(77L)
            .deletedAt(LocalDateTime.now(ZoneOffset.UTC))
            .archivedAt(LocalDateTime.now(ZoneOffset.UTC))
            .build();
    when(repository.findByConsultantIdAndArchivedAtIsNotNullAndDeletedAtAfterOrderByDeletedAtDesc(
            eq("consultant-1"), any(LocalDateTime.class)))
        .thenReturn(List.of(archived));

    assertThat(underTest.findForConsultant("consultant-1", true)).containsExactly(archived);
  }

  @Test
  void findForConsultant_returnsNothingWithoutAConsultant() {
    assertThat(underTest.findForConsultant(" ", false)).isEmpty();
    verifyNoInteractions(repository);
  }

  @Test
  void archive_marksThePlaceholderArchivedAndRemovesItsTimelineEntry() {
    var row =
        DeletedAskerSession.builder()
            .consultantId("consultant-1")
            .formerSessionId(77L)
            .deletedAt(LocalDateTime.now(ZoneOffset.UTC))
            .build();
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.of(row));

    assertThat(underTest.archive("consultant-1", 77L)).isTrue();

    assertThat(row.getArchivedAt()).isNotNull();
    verify(repository).save(row);
    verify(notifications)
        .deleteByRecipientUserIdAndDeduplicationKey("consultant-1", "session.asker_deleted:77");
  }

  @Test
  void archive_keepsTheFirstArchiveDate_When_repeated() {
    var first = LocalDateTime.of(2026, 11, 1, 8, 0);
    var row =
        DeletedAskerSession.builder()
            .consultantId("consultant-1")
            .formerSessionId(77L)
            .deletedAt(first.minusDays(1))
            .archivedAt(first)
            .build();
    when(repository.findByConsultantIdAndFormerSessionId("consultant-1", 77L))
        .thenReturn(Optional.of(row));

    assertThat(underTest.archive("consultant-1", 77L)).isTrue();

    assertThat(row.getArchivedAt()).isEqualTo(first);
    verify(repository, never()).save(any());
  }

  @Test
  void archive_findsNothing_When_thePlaceholderIsNotTheCounsellorsOwn() {
    when(repository.findByConsultantIdAndFormerSessionId("consultant-2", 77L))
        .thenReturn(Optional.empty());

    assertThat(underTest.archive("consultant-2", 77L)).isFalse();
    verifyNoInteractions(notifications);
  }

  @Test
  void purgeExpired_isDisabledByANonPositiveSetting() {
    setField(underTest, "retentionDays", 0);

    assertThat(underTest.purgeExpired()).isZero();
    verifyNoInteractions(repository, notifications);
  }

  @Test
  void purgeExpired_deletesPlaceholdersOlderThanTheRetention() {
    var cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    when(repository.deleteDeletedBefore(cutoff.capture())).thenReturn(2);

    assertThat(underTest.purgeExpired()).isEqualTo(2);
    var expected = LocalDateTime.now(ZoneOffset.UTC).minusDays(30);
    assertThat(cutoff.getValue()).isBetween(expected.minusMinutes(1), expected.plusMinutes(1));
    var eventCutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(notifications)
        .deleteByEventTypeCreatedBefore(eq("session.asker_deleted"), eventCutoff.capture());
    var localExpected = LocalDateTime.now().minusDays(30);
    assertThat(eventCutoff.getValue())
        .isBetween(localExpected.minusMinutes(1), localExpected.plusMinutes(1));
  }

  @Test
  void purgeExpiredUsesUtcForPlaceholdersAndLocalClockForEvents() {
    var original = java.util.TimeZone.getDefault();
    try {
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
      var placeholderCutoff = ArgumentCaptor.forClass(LocalDateTime.class);
      var eventCutoff = ArgumentCaptor.forClass(LocalDateTime.class);
      underTest.purgeExpired();
      verify(repository).deleteDeletedBefore(placeholderCutoff.capture());
      verify(notifications)
          .deleteByEventTypeCreatedBefore(eq("session.asker_deleted"), eventCutoff.capture());
      assertThat(
              java.time.Duration.between(placeholderCutoff.getValue(), eventCutoff.getValue())
                  .toHours())
          .isEqualTo(9);
    } finally {
      java.util.TimeZone.setDefault(original);
    }
  }
}
