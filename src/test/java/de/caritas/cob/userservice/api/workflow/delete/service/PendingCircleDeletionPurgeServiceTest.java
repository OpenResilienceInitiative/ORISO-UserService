package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.EventType;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.Status;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupAppointmentMailOutboxRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** ORISO-Frontend#2730, ADR-049: a circle is deleted from the archive, whole or not at all. */
@ExtendWith(MockitoExtension.class)
class PendingCircleDeletionPurgeServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
  private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
  private static final List<Status> UNSENT = List.of(Status.PENDING, Status.SENDING);

  @Mock ChatRepository chatRepository;
  @Mock ChatMatrixRoomRepository roomRepository;
  @Mock SessionRepository sessionRepository;
  @Mock GroupAppointmentMailOutboxRepository mailOutbox;
  @Mock ChatService chatService;
  @Mock SessionDeleteService sessionDeleteService;
  @Mock GroupChatMatrixCleanupService matrixCleanup;
  @Mock DeletionAuditService deletionAuditService;
  @Mock PlatformTransactionManager transactionManager;
  @Mock de.caritas.cob.userservice.api.port.out.DraftMessageRepository drafts;

  private Chat circle;
  private PendingCircleDeletionPurgeService service;

  @BeforeEach
  void setUp() {
    var owner = new Consultant();
    owner.setId("owner");
    owner.setTenantId(7L);
    circle =
        Chat.builder()
            .id(42L)
            .topic("Circle")
            .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
            .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
            .chatOwner(owner)
            .build();
    circle.setMatrixRoomId("!now");
    circle.setDeletionDueAt(NOW_UTC);
    lenient()
        .when(transactionManager.getTransaction(any()))
        .thenReturn(new SimpleTransactionStatus());
    lenient().when(chatRepository.findById(42L)).thenReturn(Optional.of(circle));
    lenient().when(chatRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(circle));
    lenient().when(matrixCleanup.purgeUnjournaledRoom(any())).thenReturn(true);
    service =
        new PendingCircleDeletionPurgeService(
            chatRepository,
            roomRepository,
            sessionRepository,
            mailOutbox,
            chatService,
            sessionDeleteService,
            matrixCleanup,
            deletionAuditService,
            transactionManager,
            drafts,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void purge_deletesTheRecords_theTechnicalSession_andEveryRoomEverUsed() {
    var earlier = room("!earlier");
    var current = room("!now");
    when(roomRepository.findBySeries_IdOrderByOccurrenceIndexAsc(42L))
        .thenReturn(List.of(earlier, current));
    var technical = session("group-chat-system-7");
    when(sessionRepository.findByMatrixRoomId("!now")).thenReturn(Optional.of(technical));

    assertThat(service.purge(42L)).isTrue();

    verify(chatService).deleteChatRecords(circle);
    verify(sessionDeleteService).deleteTechnicalSession(technical);
    verify(matrixCleanup).purgeUnjournaledRoom("!earlier");
    verify(matrixCleanup).purgeUnjournaledRoom("!now");
    verify(deletionAuditService)
        .recordAsSystem(
            DeletionAuditTargetType.GROUP_CHAT, "42", 7L, DeletionAuditOutcome.EXECUTED);
  }

  @Test
  void purge_keepsThePersonalCaseOfAnAdviceSeeker() {
    when(sessionRepository.findByMatrixRoomId("!now")).thenReturn(Optional.of(session("seeker")));

    service.purge(42L);

    verifyNoInteractions(sessionDeleteService);
  }

  @Test
  void purge_rollsBack_whenARoomCannotBePurged() {
    when(matrixCleanup.purgeUnjournaledRoom("!now")).thenReturn(false);

    assertThat(service.purge(42L)).isFalse();

    verify(transactionManager).rollback(any());
    verify(transactionManager, never()).commit(any());
    verifyNoInteractions(deletionAuditService);
  }

  @Test
  void purge_readsTheDateAgainUnderTheLock() {
    circle.setDeletionDueAt(NOW_UTC.plusSeconds(1));

    assertThat(service.purge(42L)).isFalse();

    verifyNothingDeleted();
  }

  @Test
  void purge_neverDeletesACircleNobodyDeleted() {
    circle.setDeletionDueAt(null);

    assertThat(service.purge(42L)).isFalse();

    verifyNothingDeleted();
  }

  /** The notices are written from the circle's rows; but not for ever, like the mails. */
  @Test
  void purge_waitsForTheCancellationNotices_forAnHour() {
    circle.setCancellationNoticeOwedSince(NOW_UTC);
    assertThat(service.purge(42L)).isFalse();

    circle.setDeletionDueAt(NOW_UTC.minusHours(1));
    assertThat(service.purge(42L)).isTrue();
  }

  @Test
  void purge_waitsForTheCancellationMails() {
    when(mailOutbox.existsBySeriesIdAndEventTypeAndStatusIn(42L, EventType.CANCELLED, UNSENT))
        .thenReturn(true);

    assertThat(service.purge(42L)).isFalse();

    verifyNothingDeleted();
  }

  @Test
  void purge_doesNotWaitForeverForAMailServerThatIsDown() {
    circle.setDeletionDueAt(NOW_UTC.minus(PendingCircleDeletionPurgeService.MAIL_GRACE));
    lenient()
        .when(mailOutbox.existsBySeriesIdAndEventTypeAndStatusIn(42L, EventType.CANCELLED, UNSENT))
        .thenReturn(true);

    assertThat(service.purge(42L)).isTrue();
  }

  @Test
  void purge_ofACircleThatIsGone_doesNothing() {
    when(chatRepository.findById(42L)).thenReturn(Optional.empty());

    assertThat(service.purge(42L)).isFalse();

    verifyNothingDeleted();
  }

  @Test
  void purge_deletesTheDraftsOfEveryRoomTheCircleUsed() {
    var earlier = room("!earlier");
    when(roomRepository.findBySeries_IdOrderByOccurrenceIndexAsc(42L)).thenReturn(List.of(earlier));
    var technical = session("group-chat-system-7");
    technical.setId(99L);
    when(sessionRepository.findByMatrixRoomId("!now")).thenReturn(Optional.of(technical));

    assertThat(service.purge(42L)).isTrue();

    verify(drafts).deleteLegacyDraftsOfSession(99L, "!now");
    verify(drafts).deleteLegacyDraftsOfSession(99L, "!earlier");
  }

  private void verifyNothingDeleted() {
    verifyNoInteractions(chatService, sessionDeleteService, deletionAuditService);
    verify(matrixCleanup, never()).purgeUnjournaledRoom(any());
  }

  private static ChatMatrixRoom room(String id) {
    var room = Mockito.mock(ChatMatrixRoom.class);
    when(room.getRoomId()).thenReturn(id);
    return room;
  }

  private static Session session(String userId) {
    var user = new User();
    user.setUserId(userId);
    var session = new Session();
    session.setUser(user);
    return session;
  }
}
