package de.caritas.cob.userservice.api.service.statistics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder.BatchResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/** #1881 review: an unknown statistics switch is not "off", and it is read before any row lock. */
@ExtendWith(MockitoExtension.class)
class AppointmentStatisticsRecorderTest {

  private static final Instant NOW = Instant.parse("2026-07-16T12:00:00Z");

  @Mock private SessionAppointmentRepository appointments;
  @Mock private ConsultantAppointmentStatRepository counters;
  @Mock private ConsultantIdentityHasher hasher;
  @Mock private StatisticsFeatureGate statisticsFeatureGate;
  @Mock private PlatformTransactionManager transactionManager;

  @Mock
  private de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter
      summaries;

  @InjectMocks private AppointmentStatisticsRecorder recorder;

  @BeforeEach
  void setUp() {
    lenient().when(hasher.hash(anyString())).thenAnswer(call -> "hmac-" + call.getArgument(0));
  }

  @Test
  void recordBatch_readsEveryTenantsSwitchOnce_beforeTheTransactionThatLocksTheRows() {
    var first = settled(7L);
    var second = settled(7L);
    var third = settled(8L);
    givenPage(first, second, third);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    assertThat(recorder.recordBatch(NOW, null).dealtWith()).isEqualTo(3);

    var order = inOrder(statisticsFeatureGate, transactionManager, appointments);
    order.verify(statisticsFeatureGate).switchOfTenant(7L);
    order.verify(statisticsFeatureGate).switchOfTenant(8L);
    order.verify(transactionManager).getTransaction(any());
    order.verify(appointments).findByIdForUpdate(any());
    // One transaction per row, committed before the next row is locked (CodeRabbit on #1884).
    for (var row : List.of(first, second, third)) {
      var perRow = inOrder(transactionManager, appointments);
      perRow.verify(appointments).findByIdForUpdate(row.getId());
      perRow.verify(transactionManager).commit(any());
    }
    verify(transactionManager, times(3)).getTransaction(any());
    verify(statisticsFeatureGate, times(1)).switchOfTenant(7L);
    verify(statisticsFeatureGate, never()).isEnabledForTenant(any());
    verify(counters, times(3)).add(anyString(), any(), any(), anyString(), anyInt(), anyInt());
  }

  @Test
  void recordBatch_leavesTheRowsOfATenantWithAnUnknownSwitchUnmarkedAndUnlocked() {
    var unknown = settled(7L);
    var known = settled(8L);
    givenPage(unknown, known);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    var batch = recorder.recordBatch(NOW, null);

    assertThat(batch.dealtWith()).isEqualTo(1);
    assertThat(batch.heldBack()).isEqualTo(1);
    assertThat(unknown.isStatRecorded()).isFalse();
    assertThat(unknown.getStatConsultantId()).isNull();
    assertThat(known.isStatRecorded()).isTrue();
    verify(appointments, never()).findByIdForUpdate(unknown.getId());
    verify(counters).add(eq("hmac-c8"), eq(8L), any(), eq("VIDEO"), eq(1), eq(0));
    // the retention purge's statistics grace runs from the first hold-back, marked without a lock
    verify(appointments).markStatisticsHeldBack(List.of(unknown.getId()), NOW);
  }

  /**
   * Only rows held back for the first time are marked, in one statement: a row already marked is
   * not sent again, as even a no-op UPDATE would lock it (review on #1883).
   */
  @Test
  void recordBatch_marksOnlyRowsHeldBackForTheFirstTime() {
    var first = settled(7L);
    var already = settled(7L);
    already.setStatHeldSince(NOW.minusSeconds(3600));
    givenPage(first, already);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());

    recorder.recordBatch(NOW, null);

    verify(appointments).markStatisticsHeldBack(List.of(first.getId()), NOW);
  }

  @Test
  void recordBatch_sendsNoMark_whenEveryHeldBackRowIsMarkedAlready() {
    var already = settled(7L);
    already.setStatHeldSince(NOW.minusSeconds(3600));
    givenPage(already);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());

    recorder.recordBatch(NOW, null);

    verify(appointments, never()).markStatisticsHeldBack(any(), any());
  }

  /** A row without a counsellor needs no switch: it is marked even while the switch is unknown. */
  @Test
  void recordBatch_marksARowWithoutCounsellor_evenWhileTheSwitchIsUnknown() {
    var withoutCounsellor = settled(7L);
    withoutCounsellor.getSession().setConsultant(null);
    var withCounsellor = settled(7L);
    givenPage(withoutCounsellor, withCounsellor);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());

    var result = recorder.recordBatch(NOW, null);

    assertThat(result.dealtWith()).isEqualTo(1);
    assertThat(result.heldBack()).isEqualTo(1);
    assertThat(withoutCounsellor.isStatRecorded()).isTrue();
    assertThat(withCounsellor.isStatRecorded()).isFalse();
    verify(appointments, never()).findByIdForUpdate(withCounsellor.getId());
  }

  @Test
  void recordBatch_onlyMarksTheRowsOfATenantThatIsExplicitlyOff() {
    var off = settled(7L);
    givenPage(off);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(false));

    assertThat(recorder.recordBatch(NOW, null).dealtWith()).isEqualTo(1);

    assertThat(off.isStatRecorded()).isTrue();
    assertThat(off.getStatConsultantId()).isNull();
    verify(counters, never()).add(anyString(), any(), any(), anyString(), anyInt(), anyInt());
  }

  /** The page may name a tenant more than once: its switch is still read once. */
  @Test
  void recordBatch_readsTheSwitchOnce_when_aTenantIsNamedTwice() {
    givenPage(settled(7L), settled(7L));
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));

    assertThat(recorder.recordBatch(NOW, null).dealtWith()).isEqualTo(2);

    verify(statisticsFeatureGate, times(1)).switchOfTenant(7L);
  }

  /**
   * A page of nothing but rows still ahead (the end is checked in memory, ADR-042 §4) records
   * nothing, yet moves the cursor on, so the run reaches the settled rows behind it (review on
   * #1884).
   */
  @Test
  void recordBatch_movesTheCursorOn_when_thePageHoldsOnlyRowsStillAhead() {
    var ahead = new ArrayList<SessionAppointment>();
    for (int i = 0; i < AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      var row = settled(7L);
      row.setEndTime(NOW.plusSeconds(3600));
      ahead.add(row);
    }
    when(appointments.findUnrecordedInStatistics(any())).thenReturn(ahead);

    var batch = recorder.recordBatch(NOW, null);

    assertThat(batch.dealtWith()).isZero();
    assertThat(batch.heldBack()).isZero();
    assertThat(batch.exhausted()).isFalse();
    assertThat(batch.lastIdReached()).isEqualTo(ahead.getLast().getId().toString());
    verify(appointments, never()).findStatisticsCandidatesOf(any());
    verify(transactionManager, never()).getTransaction(any());
  }

  /**
   * More held-back rows than a page: the first page holds them back without locking them, the next
   * page, after its last id, records the row behind them (head-of-line blocking, #1881).
   */
  @Test
  void recordBatch_pagesPastMoreHeldBackRowsThanAPage() {
    var heldBack = new ArrayList<SessionAppointment>();
    for (int i = 0; i < AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      heldBack.add(settled(7L));
    }
    var stillHeldBack = settled(7L);
    var behind = settled(8L);
    givenPage(heldBack.toArray(SessionAppointment[]::new));
    var lastHeldBack = heldBack.getLast().getId();
    when(appointments.findUnrecordedInStatisticsAfter(eq(lastHeldBack), any()))
        .thenReturn(List.of(stillHeldBack, behind));
    givenOwners(stillHeldBack, behind);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    var first = recorder.recordBatch(NOW, null);
    var second = recorder.recordBatch(NOW, first.lastIdReached());

    assertThat(first).isEqualTo(new BatchResult(0, 200, lastHeldBack.toString(), false));
    assertThat(second).isEqualTo(new BatchResult(1, 1, behind.getId().toString(), true));
    assertThat(behind.isStatRecorded()).isTrue();
    assertThat(heldBack).noneMatch(SessionAppointment::isStatRecorded);
    verify(appointments, times(1)).findByIdForUpdate(any());
  }

  @Test
  void recordBatch_isExhausted_when_noCandidateIsLeft() {
    when(appointments.findUnrecordedInStatisticsAfter(any(), any())).thenReturn(List.of());

    var afterId = UUID.randomUUID().toString();
    assertThat(recorder.recordBatch(NOW, afterId)).isEqualTo(new BatchResult(0, 0, afterId, true));
  }

  /** In conversation order, as the retention purge takes the summaries (review on #1884). */
  @Test
  void recordBatch_locksTheRowsInConversationOrder() {
    var later = settled(7L);
    later.getSession().setId(2L);
    var earlier = settled(7L);
    earlier.getSession().setId(1L);
    givenPage(later, earlier);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));

    recorder.recordBatch(NOW, null);

    var order = inOrder(appointments);
    order.verify(appointments).findByIdForUpdate(earlier.getId());
    order.verify(appointments).findByIdForUpdate(later.getId());
  }

  private void givenPage(SessionAppointment... rows) {
    when(appointments.findUnrecordedInStatistics(any())).thenReturn(List.of(rows));
    givenOwners(rows);
  }

  private final List<SessionAppointment> known = new ArrayList<>();

  private void givenOwners(SessionAppointment... rows) {
    if (known.isEmpty()) {
      lenient()
          .doAnswer(
              call -> {
                java.util.Collection<UUID> ids = call.getArgument(0);
                return known.stream()
                    .filter(row -> ids.contains(row.getId()))
                    .map(
                        row ->
                            (SessionAppointmentRepository.StatisticsCandidate)
                                new Owner(
                                    row.getId(),
                                    row.getSession().getTenantId(),
                                    row.getSession().getConsultant() == null
                                        ? null
                                        : row.getSession().getConsultant().getId(),
                                    row.getStatHeldSince()))
                    .toList();
              })
          .when(appointments)
          .findStatisticsCandidatesOf(any());
    }
    known.addAll(Arrays.asList(rows));
    for (var row : rows) {
      lenient().when(appointments.findByIdForUpdate(row.getId())).thenReturn(Optional.of(row));
    }
  }

  private record Owner(
      UUID getId, Long getTenantId, String getConsultantId, Instant getStatHeldSince)
      implements SessionAppointmentRepository.StatisticsCandidate {}

  private static long nextSessionId = 1;

  private static SessionAppointment settled(Long tenantId) {
    var consultant = new Consultant();
    consultant.setId("c" + tenantId);
    var session = new Session();
    session.setId(100 + nextSessionId++);
    session.setTenantId(tenantId);
    session.setConsultant(consultant);
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setSession(session);
    appointment.setStatus(Status.SCHEDULED);
    appointment.setKind(Kind.VIDEO);
    appointment.setStartTime(Instant.parse("2026-07-02T10:00:00Z"));
    appointment.setEndTime(Instant.parse("2026-07-02T11:00:00Z"));
    return appointment;
  }
}
