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
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository.StatisticsCandidate;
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
    givenFirstPage(first, second, third);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    var result = recorder.recordBatch(NOW, null);

    assertThat(result).isEqualTo(new BatchResult(3, 0, third.getId().toString(), true));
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

  /** Held-back rows are neither locked nor marked; the next run retries them. */
  @Test
  void recordBatch_holdsBackTheRowsOfATenantWithAnUnknownSwitch_withoutLockingThem() {
    var unknown = settled(7L);
    var known = settled(8L);
    givenFirstPage(unknown, known);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    var result = recorder.recordBatch(NOW, null);

    assertThat(result.dealtWith()).isEqualTo(1);
    assertThat(result.heldBack()).isEqualTo(1);
    assertThat(unknown.isStatRecorded()).isFalse();
    assertThat(unknown.getStatConsultantId()).isNull();
    assertThat(known.isStatRecorded()).isTrue();
    verify(appointments, never()).findByIdForUpdate(unknown.getId());
    verify(counters).add(eq("hmac-c8"), eq(8L), any(), eq("VIDEO"), eq(1), eq(0));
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
    givenFirstPage(first, already);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());

    recorder.recordBatch(NOW, null);

    verify(appointments).markStatisticsHeldBack(List.of(first.getId()), NOW);
  }

  @Test
  void recordBatch_sendsNoMark_whenEveryHeldBackRowIsMarkedAlready() {
    var already = settled(7L);
    already.setStatHeldSince(NOW.minusSeconds(3600));
    givenFirstPage(already);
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
    givenFirstPage(withoutCounsellor, withCounsellor);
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
    givenFirstPage(off);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(false));

    assertThat(recorder.recordBatch(NOW, null).dealtWith()).isEqualTo(1);

    assertThat(off.isStatRecorded()).isTrue();
    assertThat(off.getStatConsultantId()).isNull();
    verify(counters, never()).add(anyString(), any(), any(), anyString(), anyInt(), anyInt());
  }

  /**
   * A full page of held-back rows, then a recordable row: the first call reports the page as held
   * back without a transaction, the second, from its cursor, counts the row (#1881 review).
   */
  @Test
  void recordBatch_movesPastAFullPageOfHeldBackRows_withTheCursor() {
    var heldBack = new ArrayList<SessionAppointment>();
    for (int i = 0; i < AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      heldBack.add(settled(7L));
    }
    givenFirstPage(heldBack.toArray(SessionAppointment[]::new));
    var behind = settled(8L);
    var lastHeldBack = heldBack.getLast().getId();
    when(appointments.findToRecordInStatisticsAfter(eq(NOW), eq(lastHeldBack), any()))
        .thenReturn(List.of(candidate(behind)));
    when(appointments.findByIdForUpdate(behind.getId())).thenReturn(Optional.of(behind));
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    var first = recorder.recordBatch(NOW, null);
    var second = recorder.recordBatch(NOW, first.lastIdReached());

    assertThat(first)
        .isEqualTo(
            new BatchResult(
                0, AppointmentStatisticsRecorder.BATCH_SIZE, lastHeldBack.toString(), false));
    assertThat(second).isEqualTo(new BatchResult(1, 0, behind.getId().toString(), true));
    assertThat(behind.isStatRecorded()).isTrue();
    assertThat(heldBack).noneMatch(SessionAppointment::isStatRecorded);
    verify(transactionManager, times(1)).getTransaction(any());
  }

  /** A full page whose rows are no longer settled once locked still moves the cursor on. */
  @Test
  void recordBatch_movesTheCursor_overAPageOfRowsNoLongerSettled() {
    var rows = new ArrayList<SessionAppointment>();
    for (int i = 0; i < AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      var row = settled(7L);
      row.setStatRecorded(true); // recorded by another replica in the meantime
      rows.add(row);
    }
    givenFirstPage(rows.toArray(SessionAppointment[]::new));
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));

    var result = recorder.recordBatch(NOW, null);

    assertThat(result)
        .isEqualTo(
            new BatchResult(
                AppointmentStatisticsRecorder.BATCH_SIZE,
                0,
                rows.getLast().getId().toString(),
                false));
    verify(counters, never()).add(anyString(), any(), any(), anyString(), anyInt(), anyInt());
  }

  @Test
  void recordBatch_isExhausted_andKeepsTheCursor_when_nothingFollowsIt() {
    var after = UUID.randomUUID();
    when(appointments.findToRecordInStatisticsAfter(eq(NOW), eq(after), any()))
        .thenReturn(List.of());

    assertThat(recorder.recordBatch(NOW, after.toString()))
        .isEqualTo(new BatchResult(0, 0, after.toString(), true));
    verify(transactionManager, never()).getTransaction(any());
  }

  private void givenFirstPage(SessionAppointment... rows) {
    var page = Arrays.stream(rows).map(AppointmentStatisticsRecorderTest::candidate).toList();
    when(appointments.findToRecordInStatistics(eq(NOW), any())).thenReturn(page);
    for (var row : rows) {
      lenient().when(appointments.findByIdForUpdate(row.getId())).thenReturn(Optional.of(row));
    }
  }

  private static StatisticsCandidate candidate(SessionAppointment row) {
    var consultant = row.getSession().getConsultant();
    return new Candidate(
        row.getId(),
        row.getSession().getTenantId(),
        consultant == null ? null : consultant.getId(),
        row.getStatHeldSince());
  }

  private record Candidate(
      UUID getId, Long getTenantId, String getConsultantId, Instant getStatHeldSince)
      implements StatisticsCandidate {}

  private static SessionAppointment settled(Long tenantId) {
    var consultant = new Consultant();
    consultant.setId("c" + tenantId);
    var session = new Session();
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
