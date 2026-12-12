package de.caritas.cob.userservice.api.workflow.supervisionretention.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
class SupervisionRetentionServiceTest {

  private static final String CLIENT_ROOM = "!client:matrix.example.com";
  private static final String SIDE_ROOM = "!side:matrix.example.com";
  private static final LocalDateTime LONG_AGO = LocalDateTime.now().minusDays(200);
  private static final LocalDateTime RECENTLY = LocalDateTime.now().minusDays(5);

  @InjectMocks private SupervisionRetentionService underTest;

  @Mock private SessionSupervisorRepository repository;
  @Mock private SupervisionRetentionWriter writer;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private OrisoRoomRegistry roomRegistry;
  @Mock private SessionSupervisorFacade supervisorFacade;

  @BeforeEach
  void setUp() {
    setField(underTest, "retentionDays", 90);
    setField(underTest, "batchSize", 100);
    setField(underTest, "maxBatches", 10);
  }

  @Test
  void purgeExpired_doesNothing_When_theRetentionIsZeroOrLess() {
    setField(underTest, "retentionDays", 0);

    assertThat(underTest.isEnabled()).isFalse();
    assertThat(underTest.purgeExpired().rowsDeleted()).isZero();

    verifyNoInteractions(repository, writer, matrixSynapseService, roomRegistry, supervisorFacade);
  }

  @Test
  void purgeExpired_recordsSessionEndsBeforeSelecting_withACutoffOfTheConfiguredDays() {
    LocalDateTime before = LocalDateTime.now();

    underTest.purgeExpired();
    LocalDateTime after = LocalDateTime.now();

    var order = inOrder(writer, repository);
    order.verify(writer).recordSessionEnds(any(LocalDateTime.class));
    ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    order.verify(repository).findCaseEndedBefore(cutoff.capture(), eq(0L), any(Pageable.class));
    assertThat(cutoff.getValue()).isBetween(before.minusDays(90), after.minusDays(90));
  }

  @Test
  void purgeExpired_purgesTheSideRoomBeforeDeletingEveryRowOfIt() {
    SessionSupervisor removed = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    SessionSupervisor endedCase = row(2L, SIDE_ROOM, true, null, LONG_AGO);
    givenExpired(removed);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(removed, endedCase));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    var summary = underTest.purgeExpired();

    var order = inOrder(matrixSynapseService, writer);
    order.verify(matrixSynapseService).purgeRoomOrConfirmGone(SIDE_ROOM);
    order.verify(writer).deleteRows(List.of(1L, 2L));
    assertThat(summary.sideRoomsPurged()).isEqualTo(1);
    assertThat(summary.rowsDeleted()).isEqualTo(2);
    assertThat(summary.purgeFailures()).isZero();
  }

  /** Never lose the pointer to a room that may still exist: keep the rows and retry next run. */
  @Test
  void purgeExpired_keepsTheRows_When_theSynapsePurgeFails() {
    SessionSupervisor removed = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    givenExpired(removed);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(removed));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.FAILED);

    var summary = underTest.purgeExpired();

    verify(writer, never()).deleteRows(any());
    assertThat(summary.purgeFailures()).isEqualTo(1);
    assertThat(summary.rowsDeleted()).isZero();
  }

  /** A room Synapse no longer knows is gone already and must not block the row deletion. */
  @Test
  void purgeExpired_deletesTheRows_When_theRoomNoLongerResolves() {
    SessionSupervisor removed = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    givenExpired(removed);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(removed));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.ALREADY_GONE);

    var summary = underTest.purgeExpired();

    verify(writer).deleteRows(List.of(1L));
    assertThat(summary.sideRoomsPurged()).isEqualTo(1);
  }

  /**
   * One side room serves every supervisor of a case and survives a swap. While the case still runs
   * with a current supervisor, the room stays; only the old supervisor's row and notes go.
   */
  @Test
  void purgeExpired_keepsASideRoomStillInUse_andDeletesOnlyTheExpiredRows() {
    SessionSupervisor removed = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    SessionSupervisor current = row(2L, SIDE_ROOM, true, null, null);
    SessionSupervisor removedRecently = row(3L, SIDE_ROOM, false, RECENTLY, null);
    givenExpired(removed);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM))
        .thenReturn(List.of(removed, current, removedRecently));

    var summary = underTest.purgeExpired();

    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(any());
    verify(writer).deleteRows(List.of(1L));
    assertThat(summary.sideRoomsPurged()).isZero();
    assertThat(summary.rowsDeleted()).isEqualTo(1);
  }

  /**
   * The case end counts from whichever came first: a long-ended session expires a fresh removal.
   */
  @Test
  void purgeExpired_measuresFromTheEarlierOfRemovalAndSessionEnd() {
    SessionSupervisor removedRecentlyButCaseEndedLongAgo =
        row(1L, SIDE_ROOM, false, RECENTLY, LONG_AGO);
    givenExpired(removedRecentlyButCaseEndedLongAgo);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM))
        .thenReturn(List.of(removedRecentlyButCaseEndedLongAgo));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    underTest.purgeExpired();

    verify(writer).deleteRows(List.of(1L));
  }

  /** Pre-ADR-008 rows stored the client room id: that room belongs to the case, never purge it. */
  @Test
  void purgeExpired_neverPurgesTheClientRoom_ofALegacyRow() {
    SessionSupervisor legacy = row(1L, CLIENT_ROOM, false, LONG_AGO, null);
    givenExpired(legacy);

    var summary = underTest.purgeExpired();

    verifyNoInteractions(matrixSynapseService);
    verify(repository, never()).findAllByMatrixRoomId(any());
    verify(writer).deleteRows(List.of(1L));
    assertThat(summary.rowsDeleted()).isEqualTo(1);
  }

  @Test
  void purgeExpired_deletesARowWithoutSideRoom_withoutCallingSynapse() {
    SessionSupervisor roomless = row(1L, null, false, LONG_AGO, null);
    givenExpired(roomless);

    underTest.purgeExpired();

    verifyNoInteractions(matrixSynapseService);
    verify(writer).deleteRows(List.of(1L));
  }

  @Test
  void purgeExpired_continuesWithTheNextRoom_When_aRowDeleteFails() {
    SessionSupervisor first = row(1L, null, false, LONG_AGO, null);
    SessionSupervisor second = row(2L, SIDE_ROOM, false, LONG_AGO, null);
    givenExpired(first, second);
    doThrow(new IllegalStateException("db")).when(writer).deleteRows(List.of(1L));
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(second));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    var summary = underTest.purgeExpired();

    verify(writer).deleteRows(List.of(2L));
    assertThat(summary.deleteFailures()).isEqualTo(1);
    assertThat(summary.purgeFailures()).isZero();
    assertThat(summary.rowsDeleted()).isEqualTo(1);
  }

  @Test
  void purgeExpired_continuesWithTheNextRoom_When_readingARoomFails() {
    SessionSupervisor first = row(1L, "!other:matrix.example.com", false, LONG_AGO, null);
    SessionSupervisor second = row(2L, SIDE_ROOM, false, LONG_AGO, null);
    givenExpired(first, second);
    when(repository.findAllByMatrixRoomId("!other:matrix.example.com"))
        .thenThrow(new IllegalStateException("db"));
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(second));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    var summary = underTest.purgeExpired();

    verify(writer).deleteRows(List.of(2L));
    assertThat(summary.purgeFailures()).isEqualTo(1);
    assertThat(summary.sideRoomsPurged()).isEqualTo(1);
  }

  /**
   * An old row may point at a conversation room after the session's room changed. A room that a
   * session, chat, team discussion or support room uses is never purged; only the rows go.
   */
  @Test
  void purgeExpired_neverPurgesARoomUsedOutsideSupervision() {
    SessionSupervisor legacy = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    givenExpired(legacy);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(legacy));
    when(roomRegistry.isConversationRoomOutsideSupervision(SIDE_ROOM)).thenReturn(true);

    var summary = underTest.purgeExpired();

    verifyNoInteractions(matrixSynapseService);
    verify(writer).deleteRows(List.of(1L));
    assertThat(summary.sideRoomsPurged()).isZero();
  }

  /** Rows kept after a failure must not be selected again in the same run: page by id. */
  @Test
  void purgeExpired_pagesByIdPastKeptRows_andStopsAtTheConfiguredMaximum() {
    setField(underTest, "batchSize", 1);
    setField(underTest, "maxBatches", 2);
    SessionSupervisor first = row(5L, SIDE_ROOM, false, LONG_AGO, null);
    SessionSupervisor second = row(9L, SIDE_ROOM, false, LONG_AGO, null);
    when(repository.findCaseEndedBefore(any(), eq(0L), any())).thenReturn(List.of(first));
    when(repository.findCaseEndedBefore(any(), eq(5L), any())).thenReturn(List.of(second));
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(first, second));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.FAILED);

    var summary = underTest.purgeExpired();

    verify(repository, times(2)).findCaseEndedBefore(any(), anyLong(), any());
    // The room was tried once; its second row does not trigger a second Synapse call.
    verify(matrixSynapseService, times(1)).purgeRoomOrConfirmGone(SIDE_ROOM);
    assertThat(summary.purgeFailures()).isEqualTo(1);
  }

  /**
   * Archiving does not end a supervision, so a row of an ended case can still be active. Its
   * supervisor observes the client room: they are taken out of it before the row goes, or they
   * would stay in the case with no supervision row that shows them or lets anyone remove them.
   */
  @Test
  void purgeExpired_takesAnActiveSupervisorOutOfTheClientRoom_beforeDeletingTheirRow() {
    SessionSupervisor removed = row(1L, SIDE_ROOM, false, LONG_AGO, LONG_AGO);
    SessionSupervisor active = row(2L, SIDE_ROOM, true, null, LONG_AGO);
    givenExpired(removed, active);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of(removed, active));
    when(matrixSynapseService.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(RoomPurgeOutcome.PURGED);

    underTest.purgeExpired();

    var order = inOrder(supervisorFacade, writer);
    order.verify(supervisorFacade).releaseObservedRoomBeforeRetention(2L);
    order.verify(writer).deleteRows(List.of(1L, 2L));
    verify(supervisorFacade, never()).releaseObservedRoomBeforeRetention(1L);
  }

  @Test
  void purgeExpired_keepsTheRows_When_theActiveSupervisorCannotBeReleased() {
    SessionSupervisor active = row(2L, null, true, null, LONG_AGO);
    givenExpired(active);
    doThrow(new IllegalStateException("db"))
        .when(supervisorFacade)
        .releaseObservedRoomBeforeRetention(2L);

    var summary = underTest.purgeExpired();

    verify(writer, never()).deleteRows(any());
    assertThat(summary.deleteFailures()).isEqualTo(1);
  }

  /**
   * A temporary stand-in points at the original supervisor's row, which carries the pending return.
   * That row stays while the stand-in is current, or the return and every later swap would break.
   */
  @Test
  void purgeExpired_keepsTheOriginalRowOfACurrentTemporaryStandIn() {
    SessionSupervisor original = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    SessionSupervisor otherRemoved = row(3L, SIDE_ROOM, false, LONG_AGO, null);
    SessionSupervisor standIn = row(2L, SIDE_ROOM, true, null, null);
    standIn.setReplacesSessionSupervisorId(1L);
    givenExpired(original, otherRemoved);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM))
        .thenReturn(List.of(original, standIn, otherRemoved));

    underTest.purgeExpired();

    verify(matrixSynapseService, never()).purgeRoomOrConfirmGone(any());
    verify(writer).deleteRows(List.of(3L));
  }

  /** Rows deleted by another workflow since the batch read prove nothing: leave the room alone. */
  @Test
  void purgeExpired_doesNotPurgeARoom_When_itsRowsAreGoneMeanwhile() {
    SessionSupervisor removed = row(1L, SIDE_ROOM, false, LONG_AGO, null);
    givenExpired(removed);
    when(repository.findAllByMatrixRoomId(SIDE_ROOM)).thenReturn(List.of());

    var summary = underTest.purgeExpired();

    verifyNoInteractions(matrixSynapseService);
    verify(writer, never()).deleteRows(any());
    assertThat(summary.sideRoomsPurged()).isZero();
  }

  private void givenExpired(SessionSupervisor... rows) {
    when(repository.findCaseEndedBefore(any(), eq(0L), any())).thenReturn(List.of(rows));
  }

  private static SessionSupervisor row(
      Long id,
      String sideRoom,
      boolean active,
      LocalDateTime removedDate,
      LocalDateTime sessionEndSeenDate) {
    Session session = new Session();
    session.setId(40L);
    session.setTenantId(1L);
    session.setMatrixRoomId(CLIENT_ROOM);
    return SessionSupervisor.builder()
        .id(id)
        .session(session)
        .isActive(active)
        .matrixRoomId(sideRoom)
        .removedDate(removedDate)
        .sessionEndSeenDate(sessionEndSeenDate)
        .build();
  }
}
