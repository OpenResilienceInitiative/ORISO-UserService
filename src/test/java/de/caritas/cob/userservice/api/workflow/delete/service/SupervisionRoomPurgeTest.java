package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus.COMPLETE;
import static de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus.FAILED;
import static de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus.NO_TASK;
import static de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus.RUNNING;
import static de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * #1117 (Frank, 14 Dec): a supervision side room follows the advice seeker's chat. It is purged
 * together with the session, and its rows go only once Synapse has really finished the purge.
 */
@ExtendWith(MockitoExtension.class)
class SupervisionRoomPurgeTest {

  private static final long SESSION_ID = 42L;
  private static final String CLIENT_ROOM = "!client:matrix.example.com";
  private static final String SIDE_ROOM = "!side:matrix.example.com";
  private static final String OTHER_SIDE_ROOM = "!side2:matrix.example.com";

  @Mock private SessionSupervisorRepository repository;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private OrisoRoomRegistry roomRegistry;
  @Mock private SessionSupervisorFacade supervisorFacade;
  @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;
  @Mock private de.caritas.cob.userservice.api.port.out.SessionRepository sessionRepository;

  @Mock private de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor redactor;

  @InjectMocks private SupervisionRoomPurge purge;

  private final List<java.time.Duration> pauses = new ArrayList<>();
  private final List<DeletionWorkflowError> errors = new ArrayList<>();
  private Session session;

  @BeforeEach
  void setUp() {
    purge.setPause(pauses::add);
    // Under the session lock the rows read the same as before the purge, unless a test says not.
    org.mockito.Mockito.lenient()
        .when(repository.lockIdsBySessionId(SESSION_ID))
        .thenAnswer(
            call ->
                repository.findBySessionId(SESSION_ID).stream()
                    .map(SessionSupervisor::getId)
                    .toList());
    session = new Session();
    session.setId(SESSION_ID);
    session.setMatrixRoomId(CLIENT_ROOM);
  }

  private static SessionSupervisorRepository.RoomRowRef roomRow(Long id, String room) {
    return new SessionSupervisorRepository.RoomRowRef() {
      @Override
      public Long getId() {
        return id;
      }

      @Override
      public String getMatrixRoomId() {
        return room;
      }
    };
  }

  private SessionSupervisor row(long id, String room) {
    var row = new SessionSupervisor();
    row.setId(id);
    row.setSession(session);
    row.setMatrixRoomId(room);
    return row;
  }

  private static SessionSupervisorRepository.SupervisionRoomRef ref(
      Long id, String room, String clientRoom) {
    return ref(id, room, clientRoom, "c1", false);
  }

  private static SessionSupervisorRepository.SupervisionRoomRef ref(
      Long id, String room, String clientRoom, String supervisorId, boolean active) {
    return ref(id, room, clientRoom, supervisorId, active, SESSION_ID);
  }

  private static SessionSupervisorRepository.SupervisionRoomRef ref(
      Long id,
      String room,
      String clientRoom,
      String supervisorId,
      boolean active,
      Long sessionId) {
    return new SessionSupervisorRepository.SupervisionRoomRef() {
      @Override
      public Long getSessionId() {
        return sessionId;
      }

      @Override
      public String getSupervisorConsultantId() {
        return supervisorId;
      }

      @Override
      public Boolean getIsActive() {
        return active;
      }

      @Override
      public Long getId() {
        return id;
      }

      @Override
      public String getMatrixRoomId() {
        return room;
      }

      @Override
      public String getClientRoomId() {
        return clientRoom;
      }
    };
  }

  @Test
  void purgeForSession_Should_deleteRowsOnlyAfterThePurgeIsComplete() {
    when(repository.findBySessionId(SESSION_ID))
        .thenReturn(List.of(row(1, SIDE_ROOM), row(2, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM))
        .thenReturn(NO_TASK, RUNNING, RUNNING, COMPLETE);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    assertThat(errors).isEmpty();
    // One room, one delete, however many supervisors pointed at it.
    verify(matrixSynapseService).purgeRoomOrConfirmGone(SIDE_ROOM);
    var order = inOrder(matrixSynapseService, repository);
    order.verify(matrixSynapseService).purgeRoomOrConfirmGone(SIDE_ROOM);
    order.verify(matrixSynapseService, org.mockito.Mockito.times(3)).roomDeletionStatus(SIDE_ROOM);
    order.verify(repository).deleteAllBySessionId(SESSION_ID);
    assertThat(pauses).hasSize(3);
  }

  /**
   * CodeRabbit on #1913: a supervisor added while the room was being purged would lose their row
   * unreleased. Under the session lock the rows are read again; any change keeps everything.
   */
  @Test
  void purgeForSession_Should_keepRows_When_aSupervisionWasAddedDuringThePurge() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(COMPLETE);
    org.mockito.Mockito.doReturn(List.of(1L, 2L)).when(repository).lockIdsBySessionId(SESSION_ID);

    assertThat(purge.purgeForSession(session, errors)).isFalse();

    verify(sessionRepository).lockById(SESSION_ID);
    verify(repository, never()).deleteAllBySessionId(anyLong());
    assertThat(errors).hasSize(1);
  }

  @Test
  void purgeForSession_Should_lockTheSessionBeforeDeletingRows() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(COMPLETE);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    var order = inOrder(sessionRepository, repository);
    order.verify(sessionRepository).lockById(SESSION_ID);
    order.verify(repository).lockIdsBySessionId(SESSION_ID);
    order.verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  @Test
  void purgeForSession_Should_keepRowsAndReportAChildFailure_When_thePurgeIsStillRunning() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK, RUNNING);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    assertThat(purge.purgeForSession(session, errors)).isFalse();

    verify(repository, never()).deleteAllBySessionId(anyLong());
    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getDeletionSourceType()).isEqualTo(DeletionSourceType.ASKER);
    assertThat(errors.get(0).getDeletionTargetType()).isEqualTo(DeletionTargetType.MATRIX);
    assertThat(errors.get(0).getIdentifier()).isEqualTo(SIDE_ROOM);
    assertThat(pauses).hasSize(SupervisionRoomPurge.POLL_ATTEMPTS);
  }

  /** The next run must not queue a second delete while the first one still purges. */
  @Test
  void purgeForSession_Should_notDeleteAgain_When_anEarlierPurgeIsStillRunning() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(RUNNING, COMPLETE);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(anyString());
    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  @Test
  void purgeForSession_Should_deleteRowsWithoutPurging_When_anEarlierPurgeCompleted() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(COMPLETE);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(anyString());
    verify(repository).deleteAllBySessionId(SESSION_ID);
    assertThat(pauses).isEmpty();
  }

  @Test
  void purgeForSession_Should_countARoomSynapseNoLongerKnowsAsPurged() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.ALREADY_GONE);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    assertThat(errors).isEmpty();
    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  /** Synapse forgets finished statuses: a room it no longer has is gone all the same. */
  @Test
  void purgeForSession_Should_acceptAForgottenStatus_When_theRoomIsGone() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK, UNKNOWN, NO_TASK);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);
    when(matrixSynapseService.isRoomConfirmedGone(SIDE_ROOM)).thenReturn(true);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  @Test
  void purgeForSession_Should_keepRows_When_SynapseRefusesThePurge() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.FAILED);

    assertThat(purge.purgeForSession(session, errors)).isFalse();

    verify(repository, never()).deleteAllBySessionId(anyLong());
    assertThat(errors).hasSize(1);
  }

  @Test
  void purgeForSession_Should_keepRows_When_thePurgeTaskFailed() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK, FAILED);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    assertThat(purge.purgeForSession(session, errors)).isFalse();

    verify(repository, never()).deleteAllBySessionId(anyLong());
  }

  /** A room a session, group chat, team discussion or support room uses is never purged here. */
  @Test
  void purgeForSession_Should_skipASharedConversationRoom_And_onlyDeleteTheRows() {
    when(repository.findBySessionId(SESSION_ID))
        .thenReturn(List.of(row(1, SIDE_ROOM), row(2, CLIENT_ROOM), row(3, null)));
    when(roomRegistry.isConversationRoomOutsideSupervision(SIDE_ROOM)).thenReturn(true);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(anyString());
    verify(matrixSynapseService, never()).roomDeletionStatus(anyString());
    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  @Test
  void purgeForSession_Should_tryEveryRoom_When_oneFails() {
    when(repository.findBySessionId(SESSION_ID))
        .thenReturn(List.of(row(1, SIDE_ROOM), row(2, OTHER_SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.FAILED);
    when(matrixSynapseService.roomDeletionStatus(OTHER_SIDE_ROOM)).thenReturn(COMPLETE);

    assertThat(purge.purgeForSession(session, errors)).isFalse();

    verify(matrixSynapseService).roomDeletionStatus(OTHER_SIDE_ROOM);
    verify(repository, never()).deleteAllBySessionId(anyLong());
  }

  @Test
  void purgeForSession_Should_deleteRows_When_theSessionHasNoSideRoom() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of());

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  /**
   * The client room can outlive the session (a deleted chat stays for the other side). A supervisor
   * still reading along is taken out of it before the row that shows them goes.
   */
  @Test
  void purgeForSession_Should_releaseActiveSupervisorsFromTheClientRoom_BeforeDeletingRows() {
    var active = row(1, null);
    active.setIsActive(true);
    var ended = row(2, null);
    ended.setIsActive(false);
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(active, ended));
    when(matrixSynapseService.isRoomConfirmedGone(CLIENT_ROOM)).thenReturn(false);
    when(supervisorFacade.releaseObservedRoomBeforeDeletion(1L)).thenReturn(true);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    var order = inOrder(supervisorFacade, repository);
    order.verify(supervisorFacade).releaseObservedRoomBeforeDeletion(1L);
    order.verify(repository).deleteAllBySessionId(SESSION_ID);
    verify(supervisorFacade, never()).releaseObservedRoomBeforeDeletion(2L);
  }

  @Test
  void purgeForSession_Should_keepRowsAndReport_When_theReleaseFails() {
    var active = row(1, null);
    active.setIsActive(true);
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(active));
    when(matrixSynapseService.isRoomConfirmedGone(CLIENT_ROOM)).thenReturn(false);
    when(supervisorFacade.releaseObservedRoomBeforeDeletion(1L)).thenReturn(false);

    assertThat(purge.purgeForSession(session, errors)).isFalse();

    verify(repository, never()).deleteAllBySessionId(anyLong());
    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getDeletionTargetType()).isEqualTo(DeletionTargetType.MATRIX);
    assertThat(errors.get(0).getIdentifier()).isEqualTo(String.valueOf(SESSION_ID));
  }

  /** A client room already purged (marked-session purge) has nobody left to take out. */
  @Test
  void purgeForSession_Should_notRelease_When_theClientRoomIsGone() {
    var active = row(1, null);
    active.setIsActive(true);
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(active));
    when(matrixSynapseService.isRoomConfirmedGone(CLIENT_ROOM)).thenReturn(true);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(supervisorFacade, never()).releaseObservedRoomBeforeDeletion(anyLong());
    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  /**
   * Counsellor deletion: the rows of the deleted counsellor go while the session stays. A side room
   * left without any row is purged first, so it is never left behind unreachable.
   */
  @Test
  void prepareConsultantDeletion_Should_purgeARoomNoOtherRowPointsAt() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(1L, SIDE_ROOM, CLIENT_ROOM)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(1L, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK, COMPLETE);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(matrixSynapseService).purgeRoomOrConfirmGone(SIDE_ROOM);
    // The rows themselves are the counsellor deletion's own step.
    verify(repository, never()).deleteAllBySessionId(anyLong());
  }

  /**
   * Another supervision of the case still uses the room, e.g. a temporary stand-in whose original
   * was the deleted counsellor: the room stays with the remaining row.
   */
  @Test
  void prepareConsultantDeletion_Should_keepARoomAnotherSupervisionStillUses() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(1L, SIDE_ROOM, CLIENT_ROOM)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(1L, SIDE_ROOM), roomRow(2L, SIDE_ROOM)));

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(anyString());
  }

  @Test
  void prepareConsultantDeletion_Should_neverPurgeTheClientRoomOfALegacyRow() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(1L, CLIENT_ROOM, CLIENT_ROOM), ref(2L, null, CLIENT_ROOM)));

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(matrixSynapseService, never()).roomDeletionStatus(anyString());
    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(anyString());
  }

  /** Right after the delete the task may not be listed yet: keep asking while the room exists. */
  @Test
  void purgeForSession_Should_keepPolling_When_noTaskIsListedYetAndTheRoomStillExists() {
    when(repository.findBySessionId(SESSION_ID)).thenReturn(List.of(row(1, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK, NO_TASK, COMPLETE);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);
    when(matrixSynapseService.isRoomConfirmedGone(SIDE_ROOM)).thenReturn(false);

    assertThat(purge.purgeForSession(session, errors)).isTrue();

    verify(repository).deleteAllBySessionId(SESSION_ID);
  }

  /**
   * CodeRabbit on #1913: a supervision the deleted counsellor only added loses its row with them.
   * Its supervisor, who still reads along, is taken out of the chat and of a side room that stays.
   */
  @Test
  void prepareConsultantDeletion_Should_releaseAnotherSupervisorTheyAdded_FromBothRooms() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(5L, SIDE_ROOM, CLIENT_ROOM, "other", true)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(5L, SIDE_ROOM), roomRow(6L, SIDE_ROOM)));
    when(supervisorFacade.releaseBeforeRowDeletion(5L, true)).thenReturn(true);

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(supervisorFacade).releaseBeforeRowDeletion(5L, true);
    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(anyString());
  }

  /** The side room is purged anyway: only the chat is left to take them out of. */
  @Test
  void prepareConsultantDeletion_Should_releaseFromTheChatOnly_When_theSideRoomIsPurged() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(5L, SIDE_ROOM, CLIENT_ROOM, "other", true)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(5L, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(COMPLETE);
    when(supervisorFacade.releaseBeforeRowDeletion(5L, false)).thenReturn(true);

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(supervisorFacade).releaseBeforeRowDeletion(5L, false);
  }

  @Test
  void prepareConsultantDeletion_Should_keepEverything_When_theReleaseFails() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(5L, SIDE_ROOM, CLIENT_ROOM, "other", true)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(5L, SIDE_ROOM), roomRow(6L, SIDE_ROOM)));
    when(supervisorFacade.releaseBeforeRowDeletion(5L, true)).thenReturn(false);

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isFalse();

    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getDeletionSourceType()).isEqualTo(DeletionSourceType.CONSULTANT);
  }

  /** A row whose session no longer exists has no chat to leave; it must not block the deletion. */
  @Test
  void prepareConsultantDeletion_Should_skipTheRelease_When_theSessionIsGone() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(5L, SIDE_ROOM, null, "other", true, null)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(5L, SIDE_ROOM), roomRow(6L, SIDE_ROOM)));

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(supervisorFacade, never()).releaseBeforeRowDeletion(anyLong(), anyBoolean());
  }

  /** The deleted counsellor's own supervisions: their Matrix account is removed with them. */
  @Test
  void prepareConsultantDeletion_Should_notReleaseTheDeletedCounsellorThemselves() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(5L, SIDE_ROOM, CLIENT_ROOM, "c1", true)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(5L, SIDE_ROOM), roomRow(6L, SIDE_ROOM)));

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isTrue();

    verify(supervisorFacade, never()).releaseBeforeRowDeletion(anyLong(), anyBoolean());
  }

  @Test
  void prepareConsultantDeletion_Should_reportACounsellorFailure_When_thePurgeIsNotDone() {
    when(repository.findRoomRefsByConsultantId("c1"))
        .thenReturn(List.of(ref(1L, SIDE_ROOM, CLIENT_ROOM)));
    when(repository.findRoomRowsByMatrixRoomIdIn(List.of(SIDE_ROOM)))
        .thenReturn(List.of(roomRow(1L, SIDE_ROOM)));
    when(matrixSynapseService.roomDeletionStatus(SIDE_ROOM)).thenReturn(NO_TASK);
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.FAILED);

    assertThat(purge.prepareConsultantDeletion("c1", errors)).isFalse();

    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getDeletionSourceType()).isEqualTo(DeletionSourceType.CONSULTANT);
  }
}
