package de.caritas.cob.userservice.api.service.agencyinvitelink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest.DeclineReply;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest.Status;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest.Via;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.GroupChatJoinRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.CounsellorCall;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.Outcome;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DirectCallKnockServiceTest {

  private static final long SESSION_ID = 500L;
  private static final long TENANT = 7L;

  @Mock private GroupChatJoinRequestRepository repository;
  @Mock private SessionRepository sessionRepository;

  @Mock
  private de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository inviteLinkRepository;

  @Mock private de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository callBindings;

  @Mock private de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService callGuests;
  @Mock private de.caritas.cob.userservice.api.port.out.UserRepository users;
  @Mock private de.caritas.cob.userservice.api.port.out.ConsultantRepository consultants;

  @Mock
  private de.caritas.cob.userservice.api.service.notification.EventNotificationService
      eventNotifications;

  @org.mockito.Mock private DirectInvitePolicy directInvitePolicy;

  @Mock private de.caritas.cob.userservice.api.service.chat.GroupWaitingRoomService waitingRooms;

  private DirectCallKnockService service;
  private Consultant counsellor;
  private User asker;
  private Session session;

  @BeforeEach
  void setUp() {
    service =
        new DirectCallKnockService(
            repository,
            sessionRepository,
            inviteLinkRepository,
            callBindings,
            callGuests,
            users,
            consultants,
            eventNotifications,
            directInvitePolicy,
            waitingRooms,
            org.mockito.Mockito.mock(
                org.springframework.transaction.PlatformTransactionManager.class));
    counsellor = consultant("counsellor-1");
    when(callBindings.findById(3L)).thenReturn(Optional.of(binding()));
    asker = new User();
    asker.setUserId("asker-1");
    session = new Session();
    session.setId(SESSION_ID);
    session.setConsultant(counsellor);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(sessionRepository.lockFresh(SESSION_ID)).thenReturn(Optional.of(session));
    when(sessionRepository.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(session));
    when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
    when(repository.findSessionIdById(any())).thenReturn(Optional.of(SESSION_ID));
  }

  @Test
  void knock_Should_CreatePendingDirectLinkKnock() {
    var knock = service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

    assertThat(knock.getVia()).isEqualTo(Via.DIRECT_LINK);
    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
    assertThat(knock.getSessionId()).isEqualTo(SESSION_ID);
    assertThat(knock.getUserId()).isEqualTo("asker-1");
    assertThat(knock.getInviteLinkId()).isEqualTo(9L);
    assertThat(knock.getMedium()).isEqualTo("VIDEO");
    // Never part of the Matrix admission path of the self-help groups.
    assertThat(knock.getSeriesId()).isNull();
    assertThat(knock.getAdmissionRequestedAt()).isNull();
  }

  /** FE#1952: a knock nobody hears is a knock nobody answers. */
  @Test
  void knock_Should_TellTheCounsellor_When_ANewKnockOpens() {
    var knock = service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

    verify(eventNotifications).createCallKnockRequestedNotification(session, knock);
  }

  /**
   * The entry is written in its own transaction. Written before the knock commits, a rolled-back
   * knock would still ring the counsellor for a person who is not waiting.
   */
  @Test
  void knock_Should_TellTheCounsellorOnlyAfterTheKnockCommits() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      var knock = service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

      verify(eventNotifications, never()).createCallKnockRequestedNotification(any(), any());
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(TransactionSynchronization::afterCommit);
      verify(eventNotifications).createCallKnockRequestedNotification(session, knock);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void knock_Should_NotTellTheCounsellor_When_TheKnockRollsBack() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
      verify(eventNotifications, never()).createCallKnockRequestedNotification(any(), any());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void knock_Should_KeepTheKnock_When_TheNotificationFails() {
    org.mockito.Mockito.doThrow(new IllegalStateException("feed down"))
        .when(eventNotifications)
        .createCallKnockRequestedNotification(any(), any());
    TransactionSynchronizationManager.initSynchronization();
    try {
      var knock = service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

      assertThatCode(
              () ->
                  TransactionSynchronizationManager.getSynchronizations()
                      .forEach(TransactionSynchronization::afterCommit))
          .doesNotThrowAnyException();
      verify(eventNotifications).createCallKnockRequestedNotification(session, knock);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  /** ORISO-Frontend#2252: "Anklopfen" switched off while the person was still waiting. */
  @Test
  void admitWithoutKnock_Should_CloseTheWaitingKnock_When_ThePersonIsLetIn() {
    var open = pending(1L, LocalDateTime.now().minusMinutes(1));
    when(repository.findPendingCallKnocksForUpdate(SESSION_ID, "asker-1", Via.DIRECT_LINK))
        .thenReturn(List.of(open));

    var admission = service.admitWithoutKnock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

    assertThat(admission.getStatus()).isEqualTo(Status.ADMITTED);
    assertThat(open.getStatus()).isEqualTo(Status.CANCELLED);
    assertThat(open.getDecidedAt()).isNotNull();
    verify(repository).save(open);
  }

  @Test
  void knock_Should_NotTellTheCounsellorAgain_When_ThePersonKnocksAgain() {
    var open = pending(1L, LocalDateTime.now().minusMinutes(5));
    when(repository.findPendingCallKnocksForUpdate(SESSION_ID, "asker-1", Via.DIRECT_LINK))
        .thenReturn(List.of(open));

    service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.AUDIO);

    verify(eventNotifications, never()).createCallKnockRequestedNotification(any(), any());
  }

  @Test
  void knock_Should_NotTellTheCounsellor_When_ThePersonWasLetInBefore() {
    var admitted = pending(1L, LocalDateTime.now().minusDays(3));
    admitted.setStatus(Status.ADMITTED);
    when(repository.findFirstBySessionIdAndUserIdAndViaAndStatusOrderByIdDesc(
            SESSION_ID, "asker-1", Via.DIRECT_LINK, Status.ADMITTED))
        .thenReturn(Optional.of(admitted));

    service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

    verify(eventNotifications, never()).createCallKnockRequestedNotification(any(), any());
  }

  @Test
  void knock_Should_LockTheConversationBeforeLookingForAnOpenKnock() {
    service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

    var order = inOrder(sessionRepository, repository);
    order.verify(sessionRepository).findByIdForUpdate(SESSION_ID);
    order.verify(repository).findPendingCallKnocksForUpdate(SESSION_ID, "asker-1", Via.DIRECT_LINK);
  }

  @Test
  void knock_Should_ReturnOpenKnock_When_PersonKnocksAgain() {
    var open = pending(1L, LocalDateTime.now().minusMinutes(5));
    when(repository.findPendingCallKnocksForUpdate(SESSION_ID, "asker-1", Via.DIRECT_LINK))
        .thenReturn(List.of(open));

    open.setWaitingSeenAt(LocalDateTime.now().minusMinutes(5));

    assertThat(service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.AUDIO)).isSameAs(open);
    // Knocking again says "still here" (FE#2357), but opens no second knock and rings nobody.
    assertThat(open.getWaitingSeenAt()).isAfter(LocalDateTime.now().minusSeconds(5));
    verify(repository, org.mockito.Mockito.times(1)).save(any());
    verify(repository).save(open);
    verify(eventNotifications, never()).createCallKnockRequestedNotification(any(), any());
  }

  @Test
  void knock_Should_StartAfresh_When_TheOpenKnockIsStale() {
    var stale = pending(1L, LocalDateTime.now().minusHours(3));
    when(repository.findPendingCallKnocksForUpdate(SESSION_ID, "asker-1", Via.DIRECT_LINK))
        .thenReturn(List.of(stale));

    var knock = service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.AUDIO);

    assertThat(knock.getId()).isNull();
    // Superseded: an old waiting-room view can no longer admit it, so the policy and the
    // conversation endpoints always judge the same, latest knock.
    assertThat(stale.getStatus()).isEqualTo(Status.CANCELLED);
    verify(repository, org.mockito.Mockito.times(2)).save(any());
    // The fresh knock is a new knock: the counsellor hears it.
    verify(eventNotifications).createCallKnockRequestedNotification(session, knock);
  }

  @Test
  void knock_Should_ReturnTheAdmission_When_ThePersonWasLetInBefore() {
    var admitted = pending(1L, LocalDateTime.now().minusDays(3));
    admitted.setStatus(Status.ADMITTED);
    when(repository.findFirstBySessionIdAndUserIdAndViaAndStatusOrderByIdDesc(
            SESSION_ID, "asker-1", Via.DIRECT_LINK, Status.ADMITTED))
        .thenReturn(Optional.of(admitted));

    // Let in once holds for the conversation, also long after the waiting window.
    assertThat(service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO)).isSameAs(admitted);
    verify(repository, never()).save(any());
  }

  @Test
  void knock_Should_OpenANewKnock_When_TheLastOneWasDeclined() {
    when(repository.findFirstBySessionIdAndUserIdAndViaAndStatusOrderByIdDesc(
            any(), any(), any(), any()))
        .thenReturn(Optional.empty());

    var knock = service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO);

    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
    verify(repository).save(any());
  }

  @Test
  void ownFor_Should_PreferTheAdmission_ThenTheLatestKnock() {
    var admitted = pending(1L, LocalDateTime.now());
    admitted.setStatus(Status.ADMITTED);
    var latest = pending(2L, LocalDateTime.now());
    when(repository.findFirstBySessionIdAndUserIdAndViaOrderByIdDesc(
            SESSION_ID, "asker-1", Via.DIRECT_LINK))
        .thenReturn(Optional.of(latest));

    assertThat(service.ownFor(SESSION_ID, asker)).isSameAs(latest);

    when(repository.findFirstBySessionIdAndUserIdAndViaAndStatusOrderByIdDesc(
            SESSION_ID, "asker-1", Via.DIRECT_LINK, Status.ADMITTED))
        .thenReturn(Optional.of(admitted));
    assertThat(service.ownFor(SESSION_ID, asker)).isSameAs(admitted);

    var stranger = new User();
    stranger.setUserId("asker-2");
    assertThatThrownBy(() -> service.ownFor(SESSION_ID, stranger))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void admit_And_Decline_Should_BeTheConversationsCounsellorsDecision() {
    var knock = pending(1L, LocalDateTime.now());
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));

    var admitted = service.admit(1L, counsellor);

    assertThat(admitted.getStatus()).isEqualTo(Status.ADMITTED);
    assertThat(admitted.getDecidedBy()).isEqualTo("counsellor-1");
    assertThat(admitted.getDecidedAt()).isNotNull();
    // Idempotent.
    assertThat(service.admit(1L, counsellor).getStatus()).isEqualTo(Status.ADMITTED);
    assertThatThrownBy(() -> service.decline(1L, counsellor)).isInstanceOf(ConflictException.class);
  }

  /**
   * Same lock order as knock (conversation, then knock): an admission can never slip between
   * knock's admission check and its pending lookup and leave a newer pending knock behind.
   */
  @Test
  void decideAndAdmitAll_Should_LockTheConversationBeforeTheKnocks() {
    when(repository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(pending(1L, LocalDateTime.now())));

    service.admit(1L, counsellor);
    var order = inOrder(sessionRepository, repository);
    order.verify(sessionRepository).lockFresh(SESSION_ID);
    order.verify(repository).findByIdForUpdate(1L);
    // The knock entity is not loaded unlocked first, so no stale copy can be decided.
    verify(repository, never()).findById(any());

    service.admitAll(counsellor, SESSION_ID, null);
    order.verify(sessionRepository).lockFresh(SESSION_ID);
    order
        .verify(repository)
        .findCallKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(SESSION_ID));
  }

  // ORISO-Frontend#2356: counsellors who knock through a direct invitation's link

  @Test
  void staffKnock_Should_BeTheConversationsCounsellorsDecision() {
    when(repository.findByIdForUpdate(3L)).thenReturn(Optional.of(staffKnock(3L)));

    assertThatThrownBy(() -> service.admit(3L, consultant("someone-else")))
        .isInstanceOf(NotFoundException.class);
    var admitted = service.admit(3L, counsellor);

    assertThat(admitted.getStatus()).isEqualTo(Status.ADMITTED);
    assertThat(admitted.getDecidedBy()).isEqualTo("counsellor-1");
  }

  @Test
  void declineAfterAdmit_Should_TakeTheCounsellorGuestsSeatBack() {
    var knock = staffKnock(3L);
    knock.setStatus(Status.ADMITTED);
    when(repository.findByIdForUpdate(3L)).thenReturn(Optional.of(knock));
    when(repository.save(any(GroupChatJoinRequest.class))).thenAnswer(i -> i.getArgument(0));
    var guest = new Consultant();
    guest.setId("colleague-9");
    guest.setMatrixUserId("@colleague-9:m.test");
    when(consultants.findByIdAndDeleteDateIsNull("colleague-9")).thenReturn(Optional.of(guest));
    counsellor.setMatrixUserId("@counsellor-1:m.test");
    when(consultants.findByIdAndDeleteDateIsNull("counsellor-1"))
        .thenReturn(Optional.of(counsellor));
    var running =
        de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
            .id(1L)
            .sessionId(SESSION_ID)
            .invitedAt(System.currentTimeMillis() - 60_000)
            .inviteExpiresAt(System.currentTimeMillis() + 60_000)
            .build();
    var ended =
        de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
            .id(2L)
            .sessionId(SESSION_ID)
            .invitedAt(System.currentTimeMillis() - 7_200_000)
            .inviteExpiresAt(System.currentTimeMillis() - 3_600_000)
            .build();
    when(callBindings.findBySessionIdIn(List.of(SESSION_ID))).thenReturn(List.of(running, ended));

    var declined = service.decline(3L, counsellor);

    assertThat(declined.getStatus()).isEqualTo(Status.DECLINED);
    assertThat(declined.getDecidedBy()).isEqualTo("counsellor-1");
    verify(callGuests).revokeSeat(running, "@colleague-9:m.test", "@counsellor-1:m.test");
    verify(callGuests, org.mockito.Mockito.never()).revokeSeat(eq(ended), any(), any());
  }

  @Test
  void declineAfterAdmit_Should_RevokeOnlyTheSeatOfTheCallTheAdmissionWasFor() {
    var knock = staffKnock(3L);
    knock.setStatus(Status.ADMITTED);
    knock.setRequestedAt(LocalDateTime.now().minusMinutes(30));
    when(repository.findByIdForUpdate(3L)).thenReturn(Optional.of(knock));
    when(repository.save(any(GroupChatJoinRequest.class))).thenAnswer(i -> i.getArgument(0));
    var guest = new Consultant();
    guest.setId("colleague-9");
    guest.setMatrixUserId("@colleague-9:m.test");
    when(consultants.findByIdAndDeleteDateIsNull("colleague-9")).thenReturn(Optional.of(guest));
    long now = System.currentTimeMillis();
    var callOfTheAdmission =
        de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
            .id(1L)
            .sessionId(SESSION_ID)
            .invitedAt(now - 40 * 60_000)
            .inviteExpiresAt(now + 60_000)
            .build();
    var laterCall =
        de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
            .id(2L)
            .sessionId(SESSION_ID)
            .invitedAt(now - 60_000)
            .inviteExpiresAt(now + 60_000)
            .build();
    when(callBindings.findBySessionIdIn(List.of(SESSION_ID)))
        .thenReturn(List.of(callOfTheAdmission, laterCall));

    service.decline(3L, counsellor);

    verify(callGuests).revokeSeat(eq(callOfTheAdmission), eq("@colleague-9:m.test"), any());
    verify(callGuests, org.mockito.Mockito.never()).revokeSeat(eq(laterCall), any(), any());
  }

  @Test
  void cancelWaitingStaffKnocks_Should_ReadUnderLock_AndCancelOnlyWhatIsStillOpen() {
    var open = staffKnock(3L);
    when(repository.findPendingKnocksOfLinkForUpdate(9L, "colleague-9", Via.STAFF_LINK))
        .thenReturn(List.of(open));

    assertThat(service.cancelWaitingStaffKnocks(9L, "colleague-9")).isEqualTo(1);

    assertThat(open.getStatus()).isEqualTo(Status.CANCELLED);
    verify(repository, org.mockito.Mockito.never())
        .findByInviteLinkIdAndUserIdAndVia(any(), any(), any());
  }

  @Test
  void openStaffKnock_Should_RingTheCounsellor_AndEndAnEarlierOpenKnock() {
    var earlier = staffKnock(3L);
    when(repository.findPendingCallKnocksForUpdate(SESSION_ID, "colleague-9", Via.STAFF_LINK))
        .thenReturn(List.of(earlier));
    when(repository.save(any(GroupChatJoinRequest.class))).thenAnswer(i -> i.getArgument(0));

    var knock = service.openStaffKnock(session, "colleague-9", 9L, InviteLinkChatType.VIDEO);

    assertThat(knock.getVia()).isEqualTo(Via.STAFF_LINK);
    assertThat(knock.getUserId()).isEqualTo("colleague-9");
    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
    assertThat(earlier.getStatus()).isEqualTo(Status.CANCELLED);
    verify(eventNotifications).createCallKnockRequestedNotification(any(), eq(knock));
  }

  @Test
  void pendingFor_Should_ListAStaffKnockOnlyWhileItsCallRuns() {
    var knock = staffKnock(3L);
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.STAFF_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(knock));
    var running =
        de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
            .id(1L)
            .sessionId(SESSION_ID)
            .invitedAt(System.currentTimeMillis() - 60_000)
            .inviteExpiresAt(System.currentTimeMillis() + 60_000)
            .build();
    when(callBindings.findBySessionIdIn(List.of(SESSION_ID))).thenReturn(List.of(running));

    assertThat(service.pendingFor(counsellor, null, null)).contains(knock);

    when(callBindings.findBySessionIdIn(List.of(SESSION_ID))).thenReturn(List.of());
    assertThat(service.pendingFor(counsellor, null, null)).doesNotContain(knock);
  }

  private GroupChatJoinRequest staffKnock(Long id) {
    return GroupChatJoinRequest.builder()
        .id(id)
        .via(Via.STAFF_LINK)
        .sessionId(SESSION_ID)
        .userId("colleague-9")
        .inviteLinkId(9L)
        .medium("VIDEO")
        .status(Status.PENDING)
        .requestedAt(LocalDateTime.now())
        .waitingSeenAt(LocalDateTime.now())
        .build();
  }

  @Test
  void admit_Should_Return404_ForAnotherCounsellor_AndForSeriesKnocks() {
    when(repository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(pending(1L, LocalDateTime.now())));
    assertThatThrownBy(() -> service.admit(1L, consultant("someone-else")))
        .isInstanceOf(NotFoundException.class);

    var seriesKnock =
        GroupChatJoinRequest.builder()
            .id(2L)
            .via(Via.INVITE_LINK)
            .seriesId(77L)
            .consultantId("c")
            .status(Status.PENDING)
            .requestedAt(LocalDateTime.now())
            .build();
    when(repository.findByIdForUpdate(2L)).thenReturn(Optional.of(seriesKnock));
    assertThatThrownBy(() -> service.admit(2L, counsellor)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void admitAll_Should_LetEveryoneWaitingIn() {
    var first = pending(1L, LocalDateTime.now().minusMinutes(2));
    var second = pending(2L, LocalDateTime.now().minusMinutes(1));
    when(repository.findCallKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(SESSION_ID)))
        .thenReturn(List.of(first, second));

    var admitted = service.admitAll(counsellor, SESSION_ID, null);

    assertThat(admitted)
        .extracting(GroupChatJoinRequest::getStatus)
        .containsExactly(Status.ADMITTED, Status.ADMITTED);
  }

  /** ORISO-Frontend#2584: the counsellor says why, and when they call back. */
  @Test
  void declineWithReply_Should_StoreTheReplyAndTheCallBackTimeInUtc() {
    when(repository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(pending(1L, LocalDateTime.now())));
    var callBackAt =
        java.time.OffsetDateTime.now(java.time.ZoneOffset.ofHours(2))
            .plusHours(1)
            .truncatedTo(java.time.temporal.ChronoUnit.MINUTES);

    var declined = service.decline(1L, counsellor, DeclineReply.IN_MEETING, callBackAt);

    assertThat(declined.getStatus()).isEqualTo(Status.DECLINED);
    assertThat(declined.getDeclineReply()).isEqualTo(DeclineReply.IN_MEETING);
    assertThat(declined.getCallBackAt().atOffset(java.time.ZoneOffset.UTC).toInstant())
        .isEqualTo(callBackAt.toInstant());
  }

  /** A second click must not change what the caller has already read. */
  @Test
  void declineAgain_Should_KeepTheFirstReply() {
    var knock = pending(1L, LocalDateTime.now());
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));

    service.decline(1L, counsellor, DeclineReply.CANNOT_TALK, null);
    service.decline(1L, counsellor, DeclineReply.CALL_LATER, null);

    assertThat(knock.getDeclineReply()).isEqualTo(DeclineReply.CANNOT_TALK);
  }

  @Test
  void declineWithReply_Should_RefuseATimeWithoutReplyOrInThePast() {
    var now = java.time.OffsetDateTime.now();

    assertThatThrownBy(() -> service.decline(1L, counsellor, null, now.plusHours(1)))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(
            () -> service.decline(1L, counsellor, DeclineReply.CALL_LATER, now.minusHours(1)))
        .isInstanceOf(BadRequestException.class);
    verify(repository, never()).save(any());
  }

  /** "Direkteinladung erlauben" withdrawn: a queued knock cannot be admitted, only declined. */
  @Test
  void withdrawnPermission_Should_NotAdmitAQueuedKnock() {
    var knock = pending(1L, LocalDateTime.now());
    knock.setInviteLinkId(9L);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));
    when(inviteLinkRepository.findById(9L))
        .thenReturn(
            Optional.of(
                de.caritas.cob.userservice.api.model.AgencyInviteLink.builder()
                    .id(9L)
                    .tenantId(TENANT)
                    .agencyId(99L)
                    .chatType("VIDEO")
                    .build()));
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);
    when(repository.findCallKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(SESSION_ID)))
        .thenReturn(List.of(knock));

    assertThatThrownBy(() -> service.admit(1L, counsellor))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    assertThatThrownBy(() -> service.admitAll(counsellor, SESSION_ID, null))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
    verify(repository, never()).save(any());

    assertThat(service.decline(1L, counsellor).getStatus()).isEqualTo(Status.DECLINED);
  }

  @Test
  void admitAll_Should_RefuseWithoutTheCurrentCall() {
    assertThatThrownBy(() -> service.admitAll(counsellor, null, null))
        .isInstanceOf(BadRequestException.class);
    verify(repository, never())
        .findCallKnocksForConsultantForUpdate(any(), any(), any(), any(), any());
  }

  @Test
  void pendingFor_Should_ScopeToTheCallRoom_And_KeepTheUnscopedList() {
    var session = new Session();
    session.setId(SESSION_ID);
    when(sessionRepository.findByMatrixRoomId("!room:oriso")).thenReturn(Optional.of(session));

    service.pendingFor(counsellor, null, "!room:oriso");
    verify(repository)
        .findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(SESSION_ID));

    service.pendingFor(counsellor, null, null);
    verify(repository)
        .findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(null));
  }

  @Test
  void scope_Should_RejectAContradictionAndAnUnknownRoom() {
    var other = new Session();
    other.setId(SESSION_ID + 1);
    when(sessionRepository.findByMatrixRoomId("!other:oriso")).thenReturn(Optional.of(other));

    assertThatThrownBy(() -> service.pendingFor(counsellor, SESSION_ID, "!other:oriso"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.pendingFor(counsellor, null, "!unknown:oriso"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void ownKnock_Should_BeReadableAndCancellableOnlyByThePerson() {
    var knock = pending(1L, LocalDateTime.now());
    when(repository.findById(1L)).thenReturn(Optional.of(knock));
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));

    assertThat(service.getOwn(1L, asker)).isSameAs(knock);
    assertThat(service.cancelOwn(1L, asker).getStatus()).isEqualTo(Status.CANCELLED);
    // Idempotent; a decided knock stays as it is.
    assertThat(service.cancelOwn(1L, asker).getStatus()).isEqualTo(Status.CANCELLED);

    var stranger = new User();
    stranger.setUserId("asker-2");
    assertThatThrownBy(() -> service.getOwn(1L, stranger)).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.cancelOwn(1L, stranger)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void cancelOwn_Should_ReadTheKnockUnderLock_AndKeepAnAdmission() {
    var admitted = pending(1L, LocalDateTime.now());
    admitted.setStatus(Status.ADMITTED);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(admitted));

    assertThat(service.cancelOwn(1L, asker).getStatus()).isEqualTo(Status.ADMITTED);
    verify(repository, never()).findById(any());
    verify(repository, never()).save(any());
  }

  // Call share links (#1487)

  @Test
  void knockOnCallLink_Should_CreateACallLinkKnock_OnTheLinkNotTheConversation() {
    var knock = service.knockOnCallLink(5L, asker, "AUDIO");

    assertThat(knock.getVia()).isEqualTo(Via.CALL_LINK);
    assertThat(knock.getInviteLinkId()).isEqualTo(5L);
    assertThat(knock.getUserId()).isEqualTo("asker-1");
    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
    assertThat(knock.getMedium()).isEqualTo("AUDIO");
    // The guest must not learn the conversation of the call (security review, #1487).
    assertThat(knock.getSessionId()).isNull();
  }

  @Test
  void knockOnCallLink_Should_ReturnTheOpenKnock_When_TheGuestKnocksAgain() {
    var open = callLinkKnock(1L, Status.PENDING);
    when(repository.findFirstByInviteLinkIdAndUserIdAndViaAndStatusOrderByIdDesc(
            5L, "asker-1", Via.CALL_LINK, Status.PENDING))
        .thenReturn(Optional.of(open));

    open.setWaitingSeenAt(LocalDateTime.now().minusMinutes(5));

    assertThat(service.knockOnCallLink(5L, asker, "AUDIO")).isSameAs(open);
    assertThat(open.getWaitingSeenAt()).isAfter(LocalDateTime.now().minusSeconds(5));
    verify(repository, org.mockito.Mockito.times(1)).save(any());
    verify(repository).save(open);
  }

  /** Seating and a counsellor's decline serialise on the admission row (#1487 review). */
  @Test
  void callLinkAdmission_Should_LockTheAdmission() {
    var admitted = callLinkKnock(1L, Status.ADMITTED);
    when(repository.findCallLinkKnocksForUpdate(
            5L, "asker-1", Via.CALL_LINK, Status.ADMITTED, PageRequest.of(0, 1)))
        .thenReturn(java.util.List.of(admitted));

    assertThat(service.callLinkAdmission(5L, asker)).containsSame(admitted);
    verify(repository, never())
        .findFirstByInviteLinkIdAndUserIdAndViaAndStatusOrderByIdDesc(any(), any(), any(), any());
  }

  @Test
  void admit_Should_LetTheLinkOwnerDecideACallLinkKnock() {
    var knock = callLinkKnock(1L, Status.PENDING);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);

    assertThat(service.admit(1L, counsellor).getStatus()).isEqualTo(Status.ADMITTED);
  }

  @Test
  void admit_Should_Return404_ForACallLinkKnock_When_TheCounsellorIsNotInTheCall() {
    var knock = callLinkKnock(1L, Status.PENDING);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("someone-else")));
    inCall(counsellor, Outcome.NOT_FOUND);

    assertThatThrownBy(() -> service.admit(1L, counsellor)).isInstanceOf(NotFoundException.class);
    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
  }

  @Test
  void admit_Should_Return404_ForACallLinkKnockOfAnExpiredLink() {
    var knock = callLinkKnock(1L, Status.PENDING);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));
    var expired = callLink("counsellor-1");
    expired.setStatus("EXPIRED");
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(expired));
    inCall(counsellor, Outcome.ADMITTED);

    assertThatThrownBy(() -> service.admit(1L, counsellor)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void decline_Should_RevokeAnAdmittedCallLinkGuest_AndTakeTheSeatBack() {
    var knock = callLinkKnock(1L, Status.ADMITTED);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));
    var link = callLink("counsellor-1");
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(link));
    var binding = binding();
    when(callBindings.findById(3L)).thenReturn(Optional.of(binding));
    inCall(counsellor, Outcome.ADMITTED);
    asker.setMatrixUserId("@asker:example");
    when(users.findByUserIdAndDeleteDateIsNull("asker-1")).thenReturn(Optional.of(asker));
    counsellor.setMatrixUserId("@counsellor:example");
    when(consultants.findByIdAndDeleteDateIsNull("counsellor-1"))
        .thenReturn(Optional.of(counsellor));

    assertThat(service.decline(1L, counsellor).getStatus()).isEqualTo(Status.DECLINED);
    verify(callGuests).revokeSeat(binding, "@asker:example", "@counsellor:example");
  }

  /** "Anklopfen" switched off lets everybody in: not while the permission is withdrawn. */
  @Test
  void admitWaitingOnCallLink_Should_Refuse_WhileTheMediumIsSwitchedOff_ButWaitingCanEnd() {
    var waiting = callLinkKnock(1L, Status.PENDING);
    when(repository.findByInviteLinkIdAndViaAndStatus(5L, Via.CALL_LINK, Status.PENDING))
        .thenReturn(List.of(waiting));
    var link = callLink("counsellor-1");
    link.setAgencyId(99L);
    link.setChatType("VIDEO");
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(link));
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.admitWaitingOnCallLink(5L, "counsellor-1"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    assertThat(waiting.getStatus()).isEqualTo(Status.PENDING);
    verify(repository, never()).save(any());

    // The call ending still closes the queue: no permission is needed to stop waiting.
    service.cancelWaitingOnCallLink(5L);
    assertThat(waiting.getStatus()).isEqualTo(Status.CANCELLED);
  }

  @Test
  void cancelAdmissionsOnCallLink_Should_EndEarlierAdmissionsForRejoins() {
    var admitted = callLinkKnock(1L, Status.ADMITTED);
    when(repository.findByInviteLinkIdAndViaAndStatus(5L, Via.CALL_LINK, Status.ADMITTED))
        .thenReturn(List.of(admitted));

    service.cancelAdmissionsOnCallLink(5L);
    assertThat(admitted.getStatus()).isEqualTo(Status.CANCELLED);
    verify(callGuests, never()).revokeSeat(any(), any(), any());
  }

  @Test
  void declineGuestOnCallLink_Should_DeclineOpenAndGrantedKnocksOfThatGuest() {
    var pending = callLinkKnock(1L, Status.PENDING);
    var admitted = callLinkKnock(2L, Status.ADMITTED);
    var cancelled = callLinkKnock(3L, Status.CANCELLED);
    when(repository.findByInviteLinkIdAndUserIdAndVia(5L, "asker-1", Via.CALL_LINK))
        .thenReturn(List.of(pending, admitted, cancelled));

    service.declineGuestOnCallLink(5L, "asker-1", "counsellor-1");

    assertThat(pending.getStatus()).isEqualTo(Status.DECLINED);
    assertThat(admitted.getStatus()).isEqualTo(Status.DECLINED);
    assertThat(cancelled.getStatus()).isEqualTo(Status.CANCELLED);
  }

  @Test
  void pendingFor_Should_ListDirectAndCallLinkKnocksInTheOrderTheyCameIn() {
    var direct = pending(1L, LocalDateTime.now().minusMinutes(2));
    var viaLink = callLinkKnock(2L, Status.PENDING);
    viaLink.setRequestedAt(LocalDateTime.now().minusMinutes(5));
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(direct));
    when(repository.findCallLinkKnocksForConsultant(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(viaLink));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);

    assertThat(service.pendingFor(counsellor, null, null)).containsExactly(viaLink, direct);
  }

  @Test
  void pendingFor_Should_FindCallLinkKnocksOfTheFilteredCall() {
    var session = new Session();
    session.setId(SESSION_ID);
    session.setMatrixRoomId("!room:oriso");
    when(sessionRepository.findByMatrixRoomId("!room:oriso")).thenReturn(Optional.of(session));
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    var viaLink = callLinkKnock(2L, Status.PENDING);
    when(repository.findCallLinkKnocksForConsultant(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(viaLink));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);

    assertThat(service.pendingFor(counsellor, null, "!room:oriso")).containsExactly(viaLink);
    assertThat(service.pendingFor(counsellor, SESSION_ID, null)).containsExactly(viaLink);
  }

  @Test
  void pendingFor_Should_ScopeAGroupCallRoomToItsCallLinkKnocksOnly() {
    when(callBindings.existsBySourceRoomId("!group:oriso")).thenReturn(true);
    var viaLink = callLinkKnock(2L, Status.PENDING);
    when(repository.findCallLinkKnocksForConsultant(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!group:oriso")))
        .thenReturn(List.of(viaLink));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);

    assertThat(service.pendingFor(counsellor, null, "!group:oriso")).containsExactly(viaLink);
    verify(repository, never()).findCallKnocksForConsultant(any(), any(), any(), any(), any());
  }

  @Test
  void admitAll_Should_AdmitTheCallLinkKnocksOfTheCurrentCallOnly() {
    var session = new Session();
    session.setId(SESSION_ID);
    session.setMatrixRoomId("!room:oriso");
    when(sessionRepository.findByMatrixRoomId("!room:oriso")).thenReturn(Optional.of(session));
    var viaLink = callLinkKnock(2L, Status.PENDING);
    when(repository.findCallLinkKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(viaLink));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);
    when(callBindings.findIdsBySourceRoomId("!room:oriso")).thenReturn(List.of(3L));

    assertThat(service.admitAll(counsellor, null, "!room:oriso")).containsExactly(viaLink);
    assertThat(viaLink.getStatus()).isEqualTo(Status.ADMITTED);
    verify(repository, never())
        .findCallLinkKnocksForConsultantForUpdate(any(), any(), any(), any(), eq(null));
  }

  @Test
  void admitAll_Should_RetryWithTheCallLockedFirst_WhenItsBindingAppearedAfterTheLookup() {
    // FE#2209 round 5: a call, its link and a knock appear after admit-all looked the calls up.
    // Its binding must not be locked after the session (through the in-call check); admit-all
    // rolls back and retries once with that binding locked first.
    var session = new Session();
    session.setId(SESSION_ID);
    session.setMatrixRoomId("!room:oriso");
    when(sessionRepository.findByMatrixRoomId("!room:oriso")).thenReturn(Optional.of(session));
    when(callBindings.findIdsBySourceRoomId("!room:oriso")).thenReturn(List.of(), List.of(3L));
    var viaLink = callLinkKnock(2L, Status.PENDING);
    when(repository.findCallLinkKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(viaLink));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);

    assertThat(service.admitAll(counsellor, null, "!room:oriso")).containsExactly(viaLink);

    var order = org.mockito.Mockito.inOrder(callBindings, sessionRepository, callGuests);
    order.verify(callBindings).lockById(3L);
    order.verify(sessionRepository).lockFresh(SESSION_ID);
    order.verify(callGuests).counsellorCall(TENANT, "counsellor-1", "!room:oriso", "call-1");
    verify(callGuests, org.mockito.Mockito.times(1))
        .counsellorCall(TENANT, "counsellor-1", "!room:oriso", "call-1");
  }

  @Test
  void admitAll_Should_LeaveAKnockPending_WhenItsCallAppearsAgainAfterTheRetrysLookup() {
    var session = new Session();
    session.setId(SESSION_ID);
    session.setMatrixRoomId("!room:oriso");
    when(sessionRepository.findByMatrixRoomId("!room:oriso")).thenReturn(Optional.of(session));
    when(callBindings.findIdsBySourceRoomId("!room:oriso")).thenReturn(List.of());
    var viaLink = callLinkKnock(2L, Status.PENDING);
    when(repository.findCallLinkKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(viaLink));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);

    assertThat(service.admitAll(counsellor, null, "!room:oriso")).isEmpty();
    assertThat(viaLink.getStatus()).isEqualTo(Status.PENDING);
    verify(callGuests, never()).counsellorCall(any(), any(), any(), any());
  }

  // Frank 2026-10-28: a knock on a call share link reaches every counsellor in that call.

  @Test
  void pendingFor_Should_ShowACallLinkKnockToACoModeratorInTheCall() {
    var coModerator = consultant("co-moderator");
    when(callBindings.existsBySourceRoomId("!room:oriso")).thenReturn(true);
    var viaLink = callLinkKnock(2L, Status.PENDING);
    when(repository.findCallLinkKnocksForConsultant(
            eq("co-moderator"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(viaLink));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(coModerator, Outcome.ADMITTED);

    assertThat(service.pendingFor(coModerator, null, "!room:oriso")).containsExactly(viaLink);
  }

  @Test
  void pendingFor_Should_HideACallLinkKnock_FromACounsellorNotInTheCall_AndWhenMatrixIsDown() {
    var outsider = consultant("outsider");
    when(callBindings.existsBySourceRoomId("!room:oriso")).thenReturn(true);
    when(repository.findCallLinkKnocksForConsultant(
            eq("outsider"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(callLinkKnock(2L, Status.PENDING)));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));

    inCall(outsider, Outcome.NOT_FOUND);
    assertThat(service.pendingFor(outsider, null, "!room:oriso")).isEmpty();

    inCall(outsider, Outcome.MATRIX_UNAVAILABLE);
    assertThat(service.pendingFor(outsider, null, "!room:oriso")).isEmpty();
  }

  @Test
  void pendingFor_Should_HideAKnockOnALinkOfAnotherTraeger() {
    var coModerator = consultant("co-moderator");
    when(callBindings.existsBySourceRoomId("!room:oriso")).thenReturn(true);
    when(repository.findCallLinkKnocksForConsultant(
            eq("co-moderator"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(callLinkKnock(2L, Status.PENDING)));
    var foreign = callLink("counsellor-1");
    foreign.setTenantId(99L);
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(foreign));
    inCall(coModerator, Outcome.ADMITTED);

    assertThat(service.pendingFor(coModerator, null, "!room:oriso")).isEmpty();
  }

  @Test
  void admit_And_Decline_Should_LetACoModeratorInTheCallDecideACallLinkKnock() {
    var coModerator = consultant("co-moderator");
    var first = callLinkKnock(1L, Status.PENDING);
    var second = callLinkKnock(2L, Status.PENDING);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(first));
    when(repository.findByIdForUpdate(2L)).thenReturn(Optional.of(second));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(coModerator, Outcome.ADMITTED);

    var admitted = service.admit(1L, coModerator);
    var declined = service.decline(2L, coModerator);

    assertThat(admitted.getStatus()).isEqualTo(Status.ADMITTED);
    assertThat(admitted.getDecidedBy()).isEqualTo("co-moderator");
    assertThat(declined.getStatus()).isEqualTo(Status.DECLINED);
  }

  @Test
  void admit_Should_Return404_ForTheLinkOwner_When_TheyLeftTheCall() {
    var knock = callLinkKnock(1L, Status.PENDING);
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(knock));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.NOT_FOUND);

    assertThatThrownBy(() -> service.admit(1L, counsellor)).isInstanceOf(NotFoundException.class);
    assertThat(knock.getStatus()).isEqualTo(Status.PENDING);
  }

  @Test
  void admitAll_Should_LetACoModeratorAdmitOnlyTheKnocksOfCallsTheyAreIn() {
    var coModerator = consultant("co-moderator");
    when(callBindings.existsBySourceRoomId("!room:oriso")).thenReturn(true);
    var mine = callLinkKnock(2L, Status.PENDING);
    var other = callLinkKnock(3L, Status.PENDING);
    other.setInviteLinkId(6L);
    when(repository.findCallLinkKnocksForConsultantForUpdate(
            eq("co-moderator"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq("!room:oriso")))
        .thenReturn(List.of(mine, other));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    var otherLink = callLink("counsellor-1");
    otherLink.setId(6L);
    otherLink.setCallBindingId(4L);
    when(inviteLinkRepository.findById(6L)).thenReturn(Optional.of(otherLink));
    when(callBindings.findById(4L))
        .thenReturn(
            Optional.of(
                de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
                    .id(4L)
                    .sourceRoomId("!room:oriso")
                    .callId("call-2")
                    .build()));
    inCall(coModerator, Outcome.ADMITTED);
    when(callGuests.counsellorCall(TENANT, "co-moderator", "!room:oriso", "call-2"))
        .thenReturn(new CounsellorCall(Outcome.NOT_FOUND, null, null, null));
    when(callBindings.findIdsBySourceRoomId("!room:oriso")).thenReturn(List.of(3L, 4L));

    assertThat(service.admitAll(coModerator, null, "!room:oriso")).containsExactly(mine);
    assertThat(other.getStatus()).isEqualTo(Status.PENDING);
  }

  @Test
  void directLinkKnocks_Should_StayWithTheConversationsCounsellor_EvenForACallMember() {
    var coModerator = consultant("co-moderator");
    when(repository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(pending(1L, LocalDateTime.now())));
    inCall(coModerator, Outcome.ADMITTED);

    assertThatThrownBy(() -> service.admit(1L, coModerator)).isInstanceOf(NotFoundException.class);
    verify(callGuests, never()).counsellorCall(any(), any(), any(), any());
  }

  @Test
  void admitWaitingOnCallLink_Should_AdmitEveryPendingKnockOfTheLink() {
    var first = callLinkKnock(1L, Status.PENDING);
    var second = callLinkKnock(2L, Status.PENDING);
    when(repository.findByInviteLinkIdAndViaAndStatus(5L, Via.CALL_LINK, Status.PENDING))
        .thenReturn(List.of(first, second));

    assertThat(service.admitWaitingOnCallLink(5L, "counsellor-1")).hasSize(2);
    assertThat(first.getStatus()).isEqualTo(Status.ADMITTED);
    assertThat(second.getDecidedBy()).isEqualTo("counsellor-1");
  }

  @Test
  void cancelWaitingOnCallLink_Should_CancelEveryPendingKnockOfTheLink() {
    var waiting = callLinkKnock(1L, Status.PENDING);
    when(repository.findByInviteLinkIdAndViaAndStatus(5L, Via.CALL_LINK, Status.PENDING))
        .thenReturn(List.of(waiting));

    service.cancelWaitingOnCallLink(5L);
    assertThat(waiting.getStatus()).isEqualTo(Status.CANCELLED);
  }

  @Test
  void getOwn_Should_ReturnTheGuestsOwnCallLinkKnock() {
    var knock = callLinkKnock(1L, Status.PENDING);
    when(repository.findById(1L)).thenReturn(Optional.of(knock));

    assertThat(service.getOwn(1L, asker)).isSameAs(knock);
  }

  // ORISO-Frontend#2237: people in the group's waiting room join the call's knock list.
  @Test
  void pendingFor_Should_ListTheGroupsWaitingRoomInItsCall() {
    when(callBindings.existsBySourceRoomId("!group:oriso")).thenReturn(true);
    var waiting = waitingEntry(Status.PENDING);
    when(waitingRooms.waitingIn(counsellor, "!group:oriso")).thenReturn(List.of(waiting));

    assertThat(service.pendingFor(counsellor, null, "!group:oriso")).containsExactly(waiting);
  }

  @Test
  void pendingFor_Should_NotAskForAWaitingRoomWithoutARoom() {
    service.pendingFor(counsellor, SESSION_ID, null);

    verify(waitingRooms, never()).waitingIn(any(), any());
  }

  @Test
  void admit_Should_LetAWaitingPersonInWhenTheModeratorMay() {
    var waiting = waitingEntry(Status.PENDING);
    when(repository.findByIdForUpdate(77L)).thenReturn(Optional.of(waiting));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    when(waitingRooms.mayAdmit(waiting, counsellor)).thenReturn(true);

    assertThat(service.admit(77L, counsellor).getStatus()).isEqualTo(Status.ADMITTED);
    assertThat(waiting.getDecidedBy()).isEqualTo("counsellor-1");
  }

  @Test
  void admit_Should_RefuseAWaitingPersonToACounsellorWhoMayNotModerate() {
    var waiting = waitingEntry(Status.PENDING);
    when(repository.findByIdForUpdate(77L)).thenReturn(Optional.of(waiting));
    when(waitingRooms.mayAdmit(waiting, counsellor)).thenReturn(false);

    assertThatThrownBy(() -> service.admit(77L, counsellor)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void admitAll_Should_LetTheWholeWaitingRoomIn() {
    when(callBindings.existsBySourceRoomId("!group:oriso")).thenReturn(true);
    var waiting = waitingEntry(Status.PENDING);
    when(waitingRooms.waitingInForUpdate(counsellor, "!group:oriso")).thenReturn(List.of(waiting));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));

    assertThat(service.admitAll(counsellor, null, "!group:oriso")).containsExactly(waiting);
    verify(waitingRooms, never()).waitingIn(any(), any());
    assertThat(waiting.getStatus()).isEqualTo(Status.ADMITTED);
  }

  @Test
  void ownWaitingEntry_Should_BeReadableAndCancellableByThePerson() {
    var waiting = waitingEntry(Status.PENDING);
    when(repository.findById(77L)).thenReturn(Optional.of(waiting));
    when(repository.findByIdForUpdate(77L)).thenReturn(Optional.of(waiting));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));

    assertThat(service.getOwn(77L, asker)).isSameAs(waiting);
    assertThat(service.cancelOwn(77L, asker).getStatus()).isEqualTo(Status.CANCELLED);
  }

  // FE#2357: a person who closed the tab leaves the waiting list

  /** QA 8 Dec 2026: the guest closed the tab; the knock was listed and let in for 8+ minutes. */
  @Test
  void pendingFor_Should_HideAKnock_When_ItsPageStoppedAsking() {
    var left = pending(1L, LocalDateTime.now().minusMinutes(3));
    left.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));
    var stillThere = pending(2L, LocalDateTime.now().minusMinutes(1));
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(SESSION_ID)))
        .thenReturn(List.of(left, stillThere));

    assertThat(service.pendingFor(counsellor, SESSION_ID, null)).containsExactly(stillThere);
    // Hidden, not ended: a page that comes back says "still here" and is listed again.
    assertThat(left.getStatus()).isEqualTo(Status.PENDING);
  }

  /** The boundary: 80 s without a poll is still waiting (a background tab polls once a minute). */
  @Test
  void pendingFor_Should_KeepAKnock_SeenWithinTheLastNinetySeconds() {
    var backgroundTab = pending(1L, LocalDateTime.now().minusMinutes(5));
    backgroundTab.setWaitingSeenAt(LocalDateTime.now().minusSeconds(80));
    var gone = pending(2L, LocalDateTime.now().minusMinutes(5));
    gone.setWaitingSeenAt(LocalDateTime.now().minusSeconds(100));
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(backgroundTab, gone));

    assertThat(service.pendingFor(counsellor, null, null)).containsExactly(backgroundTab);
  }

  /** A page that comes back (reload, tab in front again) is listed and can be let in again. */
  @Test
  void aHiddenKnock_Should_BeListedAndAdmittable_AfterItsPageAsksAgain() {
    var back = pending(1L, LocalDateTime.now().minusMinutes(5));
    back.setWaitingSeenAt(LocalDateTime.now().minusMinutes(3));
    when(repository.findById(1L)).thenReturn(Optional.of(back));
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(back));
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(back));
    assertThat(service.pendingFor(counsellor, null, null)).isEmpty();

    service.getOwn(1L, asker);

    assertThat(service.pendingFor(counsellor, null, null)).containsExactly(back);
    assertThat(service.admit(1L, counsellor).getStatus()).isEqualTo(Status.ADMITTED);
  }

  /** A knock from before FE#2357 has never been seen: it counts as seen when it was made. */
  @Test
  void pendingFor_Should_HideAnOldKnockThatWasNeverSeen() {
    var ghost = pending(1L, LocalDateTime.now().minusMinutes(8));
    ghost.setWaitingSeenAt(null);
    var fresh = pending(2L, LocalDateTime.now().minusSeconds(10));
    fresh.setWaitingSeenAt(null);
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(ghost, fresh));

    assertThat(service.pendingFor(counsellor, null, null)).containsExactly(fresh);
  }

  @Test
  void pendingFor_Should_HideCallLinkAndStaffKnocks_When_TheirPageStoppedAsking() {
    var guest = callLinkKnock(2L, Status.PENDING);
    guest.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));
    when(repository.findCallLinkKnocksForConsultant(
            eq("counsellor-1"), eq(Via.CALL_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(guest));
    when(inviteLinkRepository.findById(5L)).thenReturn(Optional.of(callLink("counsellor-1")));
    inCall(counsellor, Outcome.ADMITTED);
    var colleague = staffKnock(3L);
    colleague.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));
    when(repository.findCallKnocksForConsultant(
            eq("counsellor-1"), eq(Via.STAFF_LINK), eq(Status.PENDING), any(), eq(null)))
        .thenReturn(List.of(colleague));
    when(callBindings.findBySessionIdIn(List.of(SESSION_ID)))
        .thenReturn(
            List.of(
                de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
                    .id(1L)
                    .sessionId(SESSION_ID)
                    .invitedAt(System.currentTimeMillis() - 600_000)
                    .inviteExpiresAt(System.currentTimeMillis() + 60_000)
                    .build()));

    assertThat(service.pendingFor(counsellor, null, null)).isEmpty();
  }

  /** "Alle einlassen" lets in only who is still there: the ghost is not admitted. */
  @Test
  void admitAll_Should_LeaveAKnockPending_When_ItsPageStoppedAsking() {
    var left = pending(1L, LocalDateTime.now().minusMinutes(3));
    left.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));
    var stillThere = pending(2L, LocalDateTime.now().minusMinutes(1));
    when(repository.findCallKnocksForConsultantForUpdate(
            eq("counsellor-1"), eq(Via.DIRECT_LINK), eq(Status.PENDING), any(), eq(SESSION_ID)))
        .thenReturn(List.of(left, stillThere));

    assertThat(service.admitAll(counsellor, SESSION_ID, null)).containsExactly(stillThere);
    assertThat(left.getStatus()).isEqualTo(Status.PENDING);
  }

  /** "Einlassen" on a list that still showed the ghost: refused, so nobody absent is let in. */
  @Test
  void admit_Should_Refuse_When_ThePageStoppedAsking_ButDeclineStillWorks() {
    var left = pending(1L, LocalDateTime.now().minusMinutes(3));
    left.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));
    when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(left));

    assertThatThrownBy(() -> service.admit(1L, counsellor))
        .isInstanceOfSatisfying(
            ConflictException.class,
            conflict ->
                assertThat(conflict.getReason())
                    .contains(
                        de.caritas.cob.userservice.api.exception.httpresponses.customheader
                            .HttpStatusExceptionReason.CALL_KNOCK_NOT_WAITING));
    assertThat(left.getStatus()).isEqualTo(Status.PENDING);
    assertThat(service.decline(1L, counsellor).getStatus()).isEqualTo(Status.DECLINED);
  }

  /** The waiting page asks for its knock every few seconds: that is its "still here". */
  @Test
  void getOwn_Should_MarkAPendingKnockAsStillWaiting() {
    var knock = pending(1L, LocalDateTime.now().minusMinutes(3));
    knock.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));
    when(repository.findById(1L)).thenReturn(Optional.of(knock));

    service.getOwn(1L, asker);

    assertThat(knock.getWaitingSeenAt()).isAfter(LocalDateTime.now().minusSeconds(5));
    verify(repository).save(knock);
  }

  @Test
  void getOwn_Should_LeaveADecidedKnockAsItIs() {
    var knock = pending(1L, LocalDateTime.now().minusMinutes(3));
    knock.setStatus(Status.ADMITTED);
    var seen = LocalDateTime.now().minusMinutes(2);
    knock.setWaitingSeenAt(seen);
    when(repository.findById(1L)).thenReturn(Optional.of(knock));

    service.getOwn(1L, asker);

    assertThat(knock.getWaitingSeenAt()).isEqualTo(seen);
    verify(repository, never()).save(any());
  }

  @Test
  void newKnocks_Should_StartAsSeen() {
    var since = LocalDateTime.now().minusSeconds(1);

    assertThat(service.knock(SESSION_ID, asker, 9L, InviteLinkChatType.VIDEO).getWaitingSeenAt())
        .isAfter(since);
    assertThat(service.knockOnCallLink(5L, asker, "AUDIO").getWaitingSeenAt()).isAfter(since);
    assertThat(
            service
                .openStaffKnock(session, "colleague-9", 9L, InviteLinkChatType.VIDEO)
                .getWaitingSeenAt())
        .isAfter(since);
  }

  /** The staff page asks again through staff-join; that visit is its "still here". */
  @Test
  void stillWaitingStaffKnock_Should_MarkTheKnockAsSeen() {
    var knock = staffKnock(3L);
    knock.setWaitingSeenAt(LocalDateTime.now().minusMinutes(2));

    assertThat(service.stillWaitingStaffKnock(knock)).isTrue();
    assertThat(knock.getWaitingSeenAt()).isAfter(LocalDateTime.now().minusSeconds(5));
  }

  private GroupChatJoinRequest waitingEntry(Status status) {
    return GroupChatJoinRequest.builder()
        .id(77L)
        .via(Via.WAITING_ROOM)
        .seriesId(42L)
        .userId("asker-1")
        .medium("VIDEO")
        .status(status)
        .requestedAt(LocalDateTime.now())
        .waitingSeenAt(LocalDateTime.now())
        .build();
  }

  private GroupChatJoinRequest callLinkKnock(Long id, Status status) {
    return GroupChatJoinRequest.builder()
        .id(id)
        .via(Via.CALL_LINK)
        .inviteLinkId(5L)
        .userId("asker-1")
        .medium("VIDEO")
        .status(status)
        .requestedAt(LocalDateTime.now().minusMinutes(1))
        .waitingSeenAt(LocalDateTime.now())
        .build();
  }

  private static de.caritas.cob.userservice.api.model.AgencyInviteLink callLink(String owner) {
    return de.caritas.cob.userservice.api.model.AgencyInviteLink.builder()
        .id(5L)
        .linkKind("CALL")
        .status("ACTIVE")
        .consultantId(owner)
        .tenantId(TENANT)
        .callBindingId(3L)
        .build();
  }

  private static de.caritas.cob.userservice.api.model.MatrixCallBinding binding() {
    return de.caritas.cob.userservice.api.model.MatrixCallBinding.builder()
        .id(3L)
        .sourceRoomId("!room:oriso")
        .callId("call-1")
        .build();
  }

  /** The call-room membership rule of the share link (MatrixCallGuestService#counsellorCall). */
  private void inCall(Consultant who, Outcome outcome) {
    when(callGuests.counsellorCall(TENANT, who.getId(), "!room:oriso", "call-1"))
        .thenReturn(
            new CounsellorCall(
                outcome,
                outcome == Outcome.ADMITTED ? binding() : null,
                "@" + who.getId() + ":oriso",
                List.of()));
  }

  private GroupChatJoinRequest pending(Long id, LocalDateTime requestedAt) {
    return GroupChatJoinRequest.builder()
        .id(id)
        .via(Via.DIRECT_LINK)
        .sessionId(SESSION_ID)
        .userId("asker-1")
        .medium("VIDEO")
        .status(Status.PENDING)
        .requestedAt(requestedAt)
        .waitingSeenAt(LocalDateTime.now())
        .build();
  }

  private static Consultant consultant(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(TENANT);
    return consultant;
  }
}
