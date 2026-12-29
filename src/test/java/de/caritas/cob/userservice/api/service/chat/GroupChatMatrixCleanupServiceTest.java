package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.*;
import de.caritas.cob.userservice.api.model.GroupChatMatrixCleanupTask.Action;
import de.caritas.cob.userservice.api.port.out.*;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GroupChatMatrixCleanupServiceTest {
  @Mock GroupChatMatrixCleanupTaskRepository tasks;
  @Mock ConsultantRepository consultants;
  @Mock ChatRepository chats;
  @Mock de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository roomHistory;
  @Mock GroupChatParticipantRepository participants;
  @Mock MatrixSynapseService matrix;
  @Mock GroupChatMembershipService membership;
  @Mock EntityManager entityManager;
  GroupChatMatrixCleanupService service;
  GroupChatMatrixCleanupTask task;
  Consultant owner;

  @BeforeEach
  void setup() {
    service =
        new GroupChatMatrixCleanupService(
            tasks,
            consultants,
            chats,
            roomHistory,
            participants,
            matrix,
            membership,
            Clock.systemUTC(),
            entityManager);
    owner = new Consultant();
    owner.setId("owner");
    owner.setTenantId(41L);
    task =
        GroupChatMatrixCleanupTask.builder()
            .id(1L)
            .ownerId("owner")
            .tenantId(41L)
            .seriesId(7L)
            .action(Action.PURGE_ROOM)
            .roomId("!new:matrix")
            .createdAt(LocalDateTime.now())
            .build();
    when(tasks.findById(1L)).thenReturn(Optional.of(task));
    when(tasks.findByIdForUpdate(1L)).thenReturn(Optional.of(task));
    when(consultants.findPictureOwnerForUpdate("owner")).thenReturn(Optional.of(owner));
  }

  @Test
  void rolledBackRemovalRestoresMembershipAndCurrentModeratorPowerOnlyWhileAuthorized() {
    var id = "@colleague:matrix";
    owner.setMatrixUserId("@owner:matrix");
    var colleague = new Consultant();
    colleague.setId("colleague");
    colleague.setMatrixUserId(id);
    when(consultants.findByIdAndDeleteDateIsNull("colleague")).thenReturn(Optional.of(colleague));
    var chat = new Chat();
    chat.setChatOwner(owner);
    chat.setId(7L);
    chat.setActive(true);
    chat.setAppointmentRoom(true);
    chat.setMatrixRoomId(task.getRoomId());
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(chat));
    var participant =
        GroupChatParticipant.builder()
            .role(GroupChatParticipant.ParticipantRole.CO_MODERATOR)
            .build();
    when(participants.findBySeriesIdAndConsultantIdForUpdate(7L, "colleague"))
        .thenReturn(Optional.of(participant));
    task.setAction(Action.RESTORE_MEMBER);
    task.setMemberId(id);
    task.setConsultantId("colleague");
    when(membership.addMemberToRoom(chat, id)).thenReturn(true);
    when(matrix.syncModeratorPower(task.getRoomId(), Map.of(id, true), owner.getMatrixUserId()))
        .thenReturn(false, true);
    service.retry(1L);
    verify(tasks, never()).delete(task);
    service.retry(1L);
    verify(tasks).delete(task);
    when(participants.findBySeriesIdAndConsultantIdForUpdate(7L, "colleague"))
        .thenReturn(Optional.empty());
    service.retry(1L);
    verify(membership, times(2)).addMemberToRoom(chat, id);
  }

  // ORISO-Frontend#2974: a takeover that rolled back gives the raised level back

  @Test
  void aRolledBackTakeoverLowersTheMemberToTheLevelBefore_andLeavesThemInTheRoom() {
    givenARaise(Action.RESTORE_LEVEL, 0, null);
    when(matrix.lowerOwnPowerLevel("!new:matrix", MEMBER, 0)).thenReturn(false, true);

    service.retry(1L);
    verify(tasks, never()).delete(task);
    assertThat(task.getAttemptCount()).isEqualTo(1);

    service.retry(1L);
    verify(tasks).delete(task);
    verify(membership, never()).removeMemberFromRoomAndConfirm(any(), any());
  }

  @Test
  void whoBecameTheOwnerInASecondAttemptKeepsTheLevel() {
    var chat = givenARaise(Action.RESTORE_LEVEL, 0, null);
    chat.setChatOwner(colleague());

    service.retry(1L);

    verify(tasks).delete(task);
    verify(matrix, never()).lowerOwnPowerLevel(any(), any(), anyInt());
  }

  /** CodeRabbit on #2025: the present owner is somebody else with the same Matrix account. */
  @ParameterizedTest
  @EnumSource(
      value = Action.class,
      names = {"RESTORE_LEVEL", "REMOVE_MEMBER"})
  void anOwnerWhoSharesTheMatrixAccountKeepsLevelAndMembership(Action action) {
    var chat = givenARaise(action, 0, null);
    var third = new Consultant();
    third.setId("third");
    third.setTenantId(41L);
    third.setMatrixUserId(MEMBER);
    chat.setChatOwner(third);

    service.retry(1L);

    verify(tasks).delete(task);
    verify(matrix, never()).lowerOwnPowerLevel(any(), any(), anyInt());
    verify(membership, never()).removeMemberFromRoomAndConfirm(any(), any());
  }

  /** The second attempt gave the circle to somebody else: the first person still goes back. */
  @Test
  void anotherNewOwnerDoesNotStopTheLoweringOfTheFirst() {
    var chat = givenARaise(Action.RESTORE_LEVEL, 0, null);
    var third = new Consultant();
    third.setId("third");
    third.setTenantId(41L);
    chat.setChatOwner(third);
    when(matrix.lowerOwnPowerLevel("!new:matrix", MEMBER, 0)).thenReturn(true);

    service.retry(1L);

    verify(tasks).delete(task);
  }

  @Test
  void aModeratorNamedMeanwhileKeepsTheModeratorLevel() {
    givenARaise(Action.RESTORE_LEVEL, 0, GroupChatParticipant.ParticipantRole.CO_MODERATOR);
    when(matrix.lowerOwnPowerLevel("!new:matrix", MEMBER, 50)).thenReturn(true);

    service.retry(1L);

    verify(matrix).lowerOwnPowerLevel("!new:matrix", MEMBER, 50);
    verify(tasks).delete(task);
  }

  @Test
  void aNewcomerIsLoweredBeforeTheyAreRemoved() {
    givenARaise(Action.REMOVE_MEMBER, 0, null);
    when(matrix.lowerOwnPowerLevel("!new:matrix", MEMBER, 0)).thenReturn(true);
    when(membership.removeMemberFromRoomAndConfirm("!new:matrix", MEMBER)).thenReturn(true);

    service.retry(1L);

    var order = inOrder(matrix, membership, tasks);
    order.verify(matrix).lowerOwnPowerLevel("!new:matrix", MEMBER, 0);
    order.verify(membership).removeMemberFromRoomAndConfirm("!new:matrix", MEMBER);
    order.verify(tasks).delete(task);
  }

  /** Raised and invited, but the join failed: only a joined member can lower themselves. */
  @Test
  void aNewcomerWhoNeverJoined_joinsToGiveTheLevelBack() {
    givenARaise(Action.REMOVE_MEMBER, 0, null);
    var joined = new java.util.concurrent.atomic.AtomicBoolean();
    when(matrix.lowerOwnPowerLevel("!new:matrix", MEMBER, 0)).thenAnswer(call -> joined.get());
    when(matrix.loginAsUserAccessToken(MEMBER)).thenReturn("token");
    when(matrix.joinRoom("!new:matrix", "token"))
        .thenAnswer(
            call -> {
              joined.set(true);
              return true;
            });
    when(membership.removeMemberFromRoomAndConfirm("!new:matrix", MEMBER)).thenReturn(true);

    service.retry(1L);

    var order = inOrder(matrix, membership, tasks);
    order.verify(matrix).lowerOwnPowerLevel("!new:matrix", MEMBER, 0);
    order.verify(matrix).loginAsUserAccessToken(MEMBER);
    order.verify(matrix).joinRoom("!new:matrix", "token");
    order.verify(matrix).lowerOwnPowerLevel("!new:matrix", MEMBER, 0);
    order.verify(membership).removeMemberFromRoomAndConfirm("!new:matrix", MEMBER);
    order.verify(tasks).delete(task);
  }

  @Test
  void aNewcomerWhoCannotBeLoweredIsNotRemovedYet() {
    givenARaise(Action.REMOVE_MEMBER, 0, null);

    service.retry(1L);

    verify(membership, never()).removeMemberFromRoomAndConfirm(any(), any());
    verify(tasks, never()).delete(task);
    assertThat(task.getAttemptCount()).isEqualTo(1);
  }

  /** Took part meanwhile: they stay in the room, but not with the level of an owner. */
  @Test
  void aNewcomerWhoTakesPartMeanwhileIsLoweredAndStays() {
    givenARaise(Action.REMOVE_MEMBER, 0, GroupChatParticipant.ParticipantRole.PARTICIPANT);
    when(matrix.lowerOwnPowerLevel("!new:matrix", MEMBER, 0)).thenReturn(true);

    service.retry(1L);

    verify(tasks).delete(task);
    verify(membership, never()).removeMemberFromRoomAndConfirm(any(), any());
  }

  private static final String MEMBER = "@colleague:matrix";

  private Chat givenARaise(
      Action action, int levelBefore, GroupChatParticipant.ParticipantRole role) {
    var chat = new Chat();
    chat.setId(7L);
    chat.setChatOwner(owner);
    chat.setMatrixRoomId("!new:matrix");
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(chat));
    when(chats.findByMatrixRoomIdForUpdate("!new:matrix")).thenReturn(Optional.of(chat));
    when(consultants.findById("colleague")).thenReturn(Optional.of(colleague()));
    when(participants.findBySeriesIdAndConsultantIdForUpdate(7L, "colleague"))
        .thenReturn(
            Optional.ofNullable(role).map(r -> GroupChatParticipant.builder().role(r).build()));
    task.setAction(action);
    task.setConsultantId("colleague");
    task.setMemberId(MEMBER);
    task.setPowerLevel(levelBefore);
    return chat;
  }

  private static Consultant colleague() {
    var colleague = new Consultant();
    colleague.setId("colleague");
    colleague.setTenantId(41L);
    colleague.setMatrixUserId(MEMBER);
    return colleague;
  }

  @Test
  void ownerLockUsesTechnicalTenantOnlyForLookupAndRestoresCaller() {
    TenantContext.setCurrentTenant(7L);
    TenantContext.setCurrentSubdomain("caller");
    var previous = TenantContext.getCurrentTenantData();
    try {
      when(consultants.findPictureOwnerForUpdate("owner"))
          .thenAnswer(
              invocation -> {
                assertThat(TenantContext.getCurrentTenant())
                    .isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
                return Optional.of(owner);
              });
      service.lockOwner(owner);
      assertThat(TenantContext.getCurrentTenantData()).isSameAs(previous);
      assertThat(TenantContext.getCurrentTenant()).isEqualTo(7L);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void failedOwnerLockRestoresCallerContext() {
    TenantContext.setCurrentTenant(7L);
    var previous = TenantContext.getCurrentTenantData();
    try {
      when(consultants.findPictureOwnerForUpdate("owner"))
          .thenThrow(new IllegalStateException("synthetic"));
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.lockOwner(owner))
          .isInstanceOf(IllegalStateException.class);
      assertThat(TenantContext.getCurrentTenantData()).isSameAs(previous);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void ownerLockStillRejectsAnUnexpectedOwnerTenant() {
    var expected = new Consultant();
    expected.setId("owner");
    expected.setTenantId(99L);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.lockOwner(expected))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
  }

  @Test
  void groupLockRefreshesTheGroupAfterLockingTheOwnerAndGroup() {
    var group = chat(7L);
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(group));

    service.lockGroup(group);

    var locks = inOrder(consultants, chats, entityManager);
    locks.verify(consultants).findPictureOwnerForUpdate("owner");
    locks.verify(chats).findByIdForUpdate(7L);
    locks.verify(entityManager).refresh(group, LockModeType.PESSIMISTIC_WRITE);
  }

  @Test
  void theUndeletedLockTakesTheOwnerThenTheChatAndReturnsItsCommittedState() {
    var group = chat(7L);
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(group));

    org.assertj.core.api.Assertions.assertThat(service.lockUndeleted(group)).isSameAs(group);

    var locks = inOrder(consultants, chats, entityManager);
    locks.verify(consultants).findPictureOwnerForUpdate("owner");
    locks.verify(chats).findByIdForUpdate(7L);
    locks.verify(entityManager).refresh(group, LockModeType.PESSIMISTIC_WRITE);
  }

  @Test
  void theUndeletedLockRefusesACircleDeletedBeforeTheLock() {
    var group = chat(7L);
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(group));
    doAnswer(
            invocation -> {
              group.setDeletionDueAt(java.time.LocalDateTime.now().plusDays(1));
              return null;
            })
        .when(entityManager)
        .refresh(group, LockModeType.PESSIMISTIC_WRITE);

    assertThatThrownBy(() -> service.lockUndeleted(group))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);
  }

  /** #2019: the roster of a circle that was deleted before the lock is not changed any more. */
  @Test
  void groupLockRejectsACircleDeletedBeforeTheLock() {
    var group = chat(7L);
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(group));
    doAnswer(
            invocation -> {
              group.setDeletionDueAt(java.time.LocalDateTime.now().plusDays(1));
              return null;
            })
        .when(entityManager)
        .refresh(group, LockModeType.PESSIMISTIC_WRITE);

    assertThatThrownBy(() -> service.lockGroup(group))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("groupChangesDuringLock")
  void groupLockRejectsChangesInRefreshedState(Consumer<Chat> change) {
    var group = chat(7L);
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(group));
    doAnswer(
            invocation -> {
              change.accept(group);
              return null;
            })
        .when(entityManager)
        .refresh(group, LockModeType.PESSIMISTIC_WRITE);

    assertThatThrownBy(() -> service.lockGroup(group)).isInstanceOf(ConflictException.class);
  }

  static Stream<Named<Consumer<Chat>>> groupChangesDuringLock() {
    return Stream.of(
        Named.of(
            "owner",
            group -> {
              var newOwner = new Consultant();
              newOwner.setId("different-owner");
              group.setChatOwner(newOwner);
            }),
        Named.of("room", group -> group.setMatrixRoomId("!replacement:matrix")),
        Named.of("occurrence", group -> group.setCurrentOccurrenceIndex(1)),
        Named.of("time zone", group -> group.setTimezone("Europe/Berlin")),
        Named.of("active state", group -> group.setActive(true)));
  }

  @Test
  void failedPurgeRetainsDurableRetry() {
    when(matrix.purgeRoomOrConfirmGone("!new:matrix"))
        .thenReturn(MatrixSynapseService.RoomPurgeOutcome.FAILED);
    service.retry(1L);
    verify(tasks, never()).delete(any());
    verify(tasks).save(task);
    assertThat(task.getAttemptCount()).isEqualTo(1);
  }

  @Test
  void alreadyGoneRoomCompletesCleanupIdempotently() {
    when(matrix.purgeRoomOrConfirmGone("!new:matrix"))
        .thenReturn(MatrixSynapseService.RoomPurgeOutcome.ALREADY_GONE);
    service.retry(1L);
    verify(tasks).delete(task);
  }

  @Test
  void committedOwnedRoomIsNeverPurged() {
    var chat = chat(7L);
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(chat));
    when(chats.findByMatrixRoomIdForUpdate("!new:matrix")).thenReturn(Optional.of(chat));
    service.retry(1L);
    verify(tasks).delete(task);
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void foreignRoomProvenanceRetainsTaskWithoutPurge() {
    when(roomHistory.findByRoomIdForUpdate("!new:matrix"))
        .thenReturn(
            Optional.of(
                new de.caritas.cob.userservice.api.model.ChatMatrixRoom(
                    "!new:matrix", chat(8L), 1, 41L)));
    service.retry(1L);
    verify(tasks).save(task);
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void reservedRoomWithDifferentTenantRetainsTaskWithoutPurge() {
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(chat(7L)));
    when(roomHistory.findByRoomIdForUpdate("!new:matrix"))
        .thenReturn(Optional.of(new ChatMatrixRoom("!new:matrix", chat(7L), 1, 99L)));

    service.retry(1L);

    verify(tasks).save(task);
    verify(tasks, never()).delete(any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void reservedRoomWithoutSeriesRetainsTaskWithoutPurge() {
    when(roomHistory.findByRoomIdForUpdate("!new:matrix"))
        .thenReturn(Optional.of(new ChatMatrixRoom("!new:matrix", chat(7L), 1, 41L)));

    service.retry(1L);

    verify(tasks).save(task);
    verify(tasks, never()).delete(any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void provenanceLockFailureDoesNotPurgeOrDropTask() {
    when(roomHistory.findByRoomIdForUpdate("!new:matrix"))
        .thenThrow(new org.springframework.dao.CannotAcquireLockException("synthetic contention"));
    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.dao.CannotAcquireLockException.class, () -> service.retry(1L));
    verify(tasks, never()).delete(any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void foreignRoomOwnershipRetainsTaskWithoutPurge() {
    when(chats.findByMatrixRoomIdForUpdate("!new:matrix")).thenReturn(Optional.of(chat(8L)));
    service.retry(1L);
    verify(tasks).save(task);
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void committedParticipantSupersedesOldRemovalIntent() {
    var chat = chat(7L);
    task.setAction(Action.REMOVE_MEMBER);
    task.setConsultantId("member");
    task.setMemberId("@member:matrix");
    when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(chat));
    when(chats.findByMatrixRoomIdForUpdate("!new:matrix")).thenReturn(Optional.of(chat));
    when(participants.findBySeriesIdAndConsultantIdForUpdate(7L, "member"))
        .thenReturn(Optional.of(new GroupChatParticipant()));
    service.retry(1L);
    verify(tasks).delete(task);
    var locks = inOrder(consultants, chats, tasks, participants);
    locks.verify(consultants).findPictureOwnerForUpdate("owner");
    locks.verify(chats).findByIdForUpdate(7L);
    locks.verify(tasks).findByIdForUpdate(1L);
    locks.verify(chats).findByMatrixRoomIdForUpdate("!new:matrix");
    locks.verify(participants).findBySeriesIdAndConsultantIdForUpdate(7L, "member");
    verify(chats, never()).findByMatrixRoomId(any());
    verify(participants, never()).findBySeriesIdAndConsultantId(any(), any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void roomOwnershipLockFailurePropagatesBeforeAnyCleanupOrIntentDeletion() {
    when(chats.findByMatrixRoomIdForUpdate("!new:matrix"))
        .thenThrow(new org.springframework.dao.CannotAcquireLockException("synthetic contention"));
    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.dao.CannotAcquireLockException.class, () -> service.retry(1L));
    verify(tasks, never()).delete(any());
    verify(tasks, never()).save(any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void participantLockFailurePropagatesBeforeAnyCleanupOrIntentDeletion() {
    task.setAction(Action.REMOVE_MEMBER);
    task.setConsultantId("member");
    when(chats.findByMatrixRoomIdForUpdate("!new:matrix")).thenReturn(Optional.of(chat(7L)));
    when(participants.findBySeriesIdAndConsultantIdForUpdate(7L, "member"))
        .thenThrow(new org.springframework.dao.CannotAcquireLockException("synthetic contention"));
    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.dao.CannotAcquireLockException.class, () -> service.retry(1L));
    verify(tasks, never()).delete(any());
    verify(tasks, never()).save(any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void changedTenantNeverAuthorizesCleanup() {
    owner.setTenantId(42L);
    service.retry(1L);
    verify(tasks).save(task);
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void unconfirmedCompensationRemainsRetryable() {
    task.setAction(Action.REMOVE_MEMBER);
    task.setMemberId("@member:matrix");
    when(membership.removeMemberFromRoomAndConfirm("!new:matrix", "@member:matrix"))
        .thenReturn(false);
    service.compensate(1L);
    verify(tasks, never()).delete(any());
  }

  @Test
  void writerDoesNotReadLockedOwnerOrChatDuringIndependentJournalInsert() {
    when(tasks.saveAndFlush(any()))
        .thenAnswer(
            i -> {
              var saved = (GroupChatMatrixCleanupTask) i.getArgument(0);
              saved.setId(2L);
              return saved;
            });
    assertThat(
            service.recordRoom(
                new GroupChatMatrixCleanupService.GroupOwner(7L, "owner", 41L), "!new:matrix"))
        .isEqualTo(2L);
    verifyNoInteractions(consultants, chats, participants, matrix, membership);
  }

  private Chat chat(Long id) {
    var chat = new Chat();
    chat.setId(id);
    chat.setChatOwner(owner);
    chat.setMatrixRoomId("!new:matrix");
    return chat;
  }

  private void aliasTask(Duration age) {
    task.setAction(Action.PURGE_ALIAS);
    task.setRoomId("#group_chat_7_1:matrix");
    task.setCreatedAt(LocalDateTime.now(Clock.systemUTC()).minus(age));
  }

  /** The writer may still be between its intent and its room. */
  @Test
  void youngAliasIntentIsLeftAloneWithoutAskingMatrix() {
    aliasTask(Duration.ofMinutes(1));
    service.retry(1L);
    verify(tasks).save(task);
    verify(tasks, never()).delete(any());
    verifyNoInteractions(matrix, membership);
  }

  @Test
  void oldAliasIntentWithoutARoomIsDropped() {
    aliasTask(Duration.ofMinutes(11));
    when(matrix.resolveRoomAlias("#group_chat_7_1:matrix"))
        .thenReturn(new MatrixSynapseService.RoomAliasLookup(true, null));
    service.retry(1L);
    verify(tasks).delete(task);
    verify(tasks, never()).save(any());
    verify(matrix, never()).purgeRoomOrConfirmGone(any());
  }

  /** The writer died after Matrix created the room: hand it to the guarded room purge. */
  @Test
  void oldAliasIntentWithARoomBecomesARoomIntent() {
    aliasTask(Duration.ofMinutes(11));
    when(matrix.resolveRoomAlias("#group_chat_7_1:matrix"))
        .thenReturn(new MatrixSynapseService.RoomAliasLookup(true, "!orphan:matrix"));
    service.retry(1L);
    var saved = ArgumentCaptor.forClass(GroupChatMatrixCleanupTask.class);
    verify(tasks).save(saved.capture());
    assertThat(saved.getValue().getAction()).isEqualTo(Action.PURGE_ROOM);
    assertThat(saved.getValue().getRoomId()).isEqualTo("!orphan:matrix");
    assertThat(saved.getValue().getSeriesId()).isEqualTo(7L);
    assertThat(saved.getValue().getOwnerId()).isEqualTo("owner");
    assertThat(saved.getValue().getTenantId()).isEqualTo(41L);
    verify(tasks).delete(task);
    verify(matrix, never()).purgeRoomOrConfirmGone(any());
  }

  @Test
  void unresolvableAliasIntentIsRetained() {
    aliasTask(Duration.ofMinutes(11));
    when(matrix.resolveRoomAlias("#group_chat_7_1:matrix"))
        .thenReturn(new MatrixSynapseService.RoomAliasLookup(false, null));
    service.retry(1L);
    verify(tasks).save(task);
    verify(tasks, never()).delete(any());
  }
}
