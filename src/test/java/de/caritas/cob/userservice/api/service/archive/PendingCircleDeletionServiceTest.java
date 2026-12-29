package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

/** ORISO-Frontend#2730, ADR-049: a deleted circle goes into the archive first. */
@ExtendWith(MockitoExtension.class)
class PendingCircleDeletionServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
  private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
  private static final String ROOM = "!circle:matrix";
  private static final String NEXT_ROOM = "!next:matrix";

  @Mock ChatRepository chatRepository;
  @Mock SessionRepository sessionRepository;
  @Mock GroupChatMatrixCleanupService matrixCleanup;
  @Mock GroupAppointmentSeriesEventProducer appointmentEvents;
  @Mock CircleEndService circleCalls;
  @Mock CircleCancellationNotices cancellationNotices;
  @Mock DeletionSettingsService deletionSettingsService;
  @Mock DeletionAuditService deletionAuditService;
  @Mock EntityManager entityManager;
  @Mock DeletedChatRooms deletedChatRooms;
  @Mock ChatMatrixRoomHistory roomHistory;

  private final Consultant owner = consultant("owner");
  private Chat circle;
  private PendingCircleDeletionService service;

  @BeforeEach
  void setUp() {
    circle =
        Chat.builder()
            .id(42L)
            .topic("Circle")
            .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
            .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
            .conversationType(ConversationType.SELF_HELP)
            .chatOwner(owner)
            .active(true)
            .build();
    circle.setMatrixRoomId(ROOM);
    lenient().when(chatRepository.findById(42L)).thenReturn(Optional.of(circle));
    lenient().when(chatRepository.findByIdForUpdate(42L)).thenReturn(Optional.of(circle));
    lenient()
        .when(deletionSettingsService.readWindowForAdviceSeekerDeletion(ConversationType.SELF_HELP))
        .thenReturn(Duration.ofDays(14));
    lenient().when(roomHistory.preparedNextRoom(circle)).thenReturn(Optional.empty());
    service =
        new PendingCircleDeletionService(
            chatRepository,
            sessionRepository,
            matrixCleanup,
            deletedChatRooms,
            roomHistory,
            appointmentEvents,
            circleCalls,
            cancellationNotices,
            deletionSettingsService,
            deletionAuditService,
            entityManager,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  /** ORISO-Frontend#2974: the same mails and the same closed chat, but no read window. */
  @Test
  void deleteWithOwnerAccount_isDueAtOnce() {
    assertThat(service.deleteWithOwnerAccount(42L, owner)).contains(circle);

    verify(appointmentEvents).recordSeriesDeleted(circle);
    verify(chatRepository).markDeletionPending(42L, NOW_UTC);
    verify(deletedChatRooms).close(ROOM);
  }

  /** ORISO-Frontend#2974: an admin may also delete an internal team chat with its owner. */
  @Test
  void deleteWithOwnerAccount_closesATeamChatToo() {
    circle.setConversationType(ConversationType.INTERNAL_GROUP);

    assertThat(service.deleteWithOwnerAccount(42L, owner)).contains(circle);

    verify(cancellationNotices, never()).owe(any(), any());

    verify(chatRepository).markDeletionPending(42L, NOW_UTC);
    verify(deletedChatRooms).close(ROOM);
  }

  @Test
  void deleteWithOwnerAccount_isRefusedForTheRoomOfAnAppointment() {
    circle.setAppointmentRoom(true);

    assertThatThrownBy(() -> service.deleteWithOwnerAccount(42L, owner))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void schedule_cancelsTheDates_closesTheChat_andFixesTheDeletionDate() {
    assertThat(service.schedule(42L, owner)).contains(circle);

    verify(cancellationNotices).owe(42L, "owner");
    var order = inOrder(matrixCleanup, chatRepository, appointmentEvents, deletedChatRooms);
    order.verify(matrixCleanup).lockOwner(owner);
    order.verify(chatRepository).findByIdForUpdate(42L);
    order.verify(appointmentEvents).recordSeriesDeleted(circle);
    order.verify(chatRepository).markDeletionPending(42L, NOW_UTC.plusDays(14));
    order.verify(deletedChatRooms).close(ROOM);
    verify(circleCalls).endCallsOf(ROOM);
    verify(deletionAuditService)
        .recordAsCurrentActor(
            DeletionAuditTargetType.GROUP_CHAT, "42", 7L, DeletionAuditOutcome.SCHEDULED);
  }

  @Test
  void schedule_withAnImmediateWindow_isDueAtOnce() {
    when(deletionSettingsService.readWindowForAdviceSeekerDeletion(ConversationType.SELF_HELP))
        .thenReturn(Duration.ZERO);

    service.schedule(42L, owner);

    verify(chatRepository).markDeletionPending(42L, NOW_UTC);
  }

  @Test
  void schedule_archivesOnlyTheTechnicalSessionOfTheRoom() {
    var technical = session("group-chat-system-7");
    when(sessionRepository.findByMatrixRoomId(ROOM)).thenReturn(Optional.of(technical));

    service.schedule(42L, owner);

    assertThat(technical.getStatus()).isEqualTo(SessionStatus.IN_ARCHIVE);
    // The circle carries the date; a date here would let the session purge run on its own.
    assertThat(technical.getDeletionDueAt()).isNull();
  }

  @Test
  void schedule_neverTouchesThePersonalCaseOfAnAdviceSeeker() {
    var personal = session("seeker");
    when(sessionRepository.findByMatrixRoomId(ROOM)).thenReturn(Optional.of(personal));

    service.schedule(42L, owner);

    assertThat(personal.getStatus()).isEqualTo(SessionStatus.IN_PROGRESS);
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void schedule_isRefusedForEverybodyButTheOwner() {
    var member = consultant("member");

    assertThatThrownBy(() -> service.schedule(42L, member)).isInstanceOf(ForbiddenException.class);

    verifyNothingHappened();
  }

  @Test
  void schedule_isRefusedForAnyOtherGroup() {
    circle.setConversationType(ConversationType.INTERNAL_GROUP);

    assertThatThrownBy(() -> service.schedule(42L, owner)).isInstanceOf(BadRequestException.class);

    verifyNothingHappened();
  }

  @Test
  void schedule_ofAnUnknownCircle_isNotFound() {
    when(chatRepository.findById(42L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.schedule(42L, owner)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void schedule_twice_changesAndAnnouncesNothing() {
    circle.setDeletionDueAt(NOW_UTC.plusDays(3));

    assertThat(service.schedule(42L, owner)).isEmpty();

    verifyNothingHappened();
  }

  @Test
  void schedule_failsWhenTheRoomStaysOpen() {
    doThrow(
            new CustomValidationHttpStatusException(
                HttpStatusExceptionReason.MATRIX_ROOM_NOT_CLOSED, HttpStatus.BAD_GATEWAY))
        .when(deletedChatRooms)
        .close(ROOM);

    assertThatThrownBy(() -> service.schedule(42L, owner))
        .isInstanceOf(CustomValidationHttpStatusException.class);

    verifyNoInteractions(circleCalls, deletionAuditService);
  }

  /**
   * A stop that failed half-way leaves the room of the next date behind, with everybody already in
   * it. It is part of the circle, so it is read-only as well.
   */
  @Test
  void schedule_alsoClosesTheRoomPreparedForTheNextDate() {
    when(roomHistory.preparedNextRoom(circle)).thenReturn(Optional.of(NEXT_ROOM));

    service.schedule(42L, owner);

    verify(deletedChatRooms).close(ROOM);
    verify(deletedChatRooms).close(NEXT_ROOM);
    verify(circleCalls).endCallsOf(NEXT_ROOM);
  }

  @Test
  void schedule_failsWhenTheRoomPreparedForTheNextDateStaysOpen() {
    when(roomHistory.preparedNextRoom(circle)).thenReturn(Optional.of(NEXT_ROOM));
    lenient()
        .doThrow(
            new CustomValidationHttpStatusException(
                HttpStatusExceptionReason.MATRIX_ROOM_NOT_CLOSED, HttpStatus.BAD_GATEWAY))
        .when(deletedChatRooms)
        .close(NEXT_ROOM);

    assertThatThrownBy(() -> service.schedule(42L, owner))
        .isInstanceOf(CustomValidationHttpStatusException.class);

    verifyNoInteractions(circleCalls, deletionAuditService);
  }

  private void verifyNothingHappened() {
    verify(chatRepository, never()).markDeletionPending(anyLong(), any());
    verifyNoInteractions(appointmentEvents, deletedChatRooms, circleCalls, deletionAuditService);
  }

  private static Session session(String userId) {
    var user = new User();
    user.setUserId(userId);
    var session = new Session();
    session.setUser(user);
    session.setStatus(SessionStatus.IN_PROGRESS);
    return session;
  }

  private static Consultant consultant(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(7L);
    consultant.setMatrixUserId("@" + id);
    return consultant;
  }
}
