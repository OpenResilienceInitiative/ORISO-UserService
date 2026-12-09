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
    givenBatch(List.of(7L, 8L), first, second, third);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    assertThat(recorder.recordBatch(NOW)).isEqualTo(3);

    var order = inOrder(statisticsFeatureGate, transactionManager, appointments);
    order.verify(statisticsFeatureGate).switchOfTenant(7L);
    order.verify(statisticsFeatureGate).switchOfTenant(8L);
    order.verify(transactionManager).getTransaction(any());
    order.verify(appointments, times(3)).findByIdForUpdate(any());
    verify(statisticsFeatureGate, never()).isEnabledForTenant(any());
    verify(counters, times(3)).add(anyString(), any(), any(), anyString(), anyInt(), anyInt());
  }

  @Test
  void recordBatch_leavesTheRowsOfATenantWithAnUnknownSwitchUnmarked() {
    var unknown = settled(7L);
    var known = settled(8L);
    givenBatch(List.of(7L, 8L), unknown, known);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    assertThat(recorder.recordBatch(NOW)).isEqualTo(1);

    assertThat(unknown.isStatRecorded()).isFalse();
    assertThat(unknown.getStatConsultantId()).isNull();
    assertThat(known.isStatRecorded()).isTrue();
    verify(counters).add(eq("hmac-c8"), eq(8L), any(), eq("VIDEO"), eq(1), eq(0));
  }

  @Test
  void recordBatch_onlyMarksTheRowsOfATenantThatIsExplicitlyOff() {
    var off = settled(7L);
    givenBatch(List.of(7L), off);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(false));

    assertThat(recorder.recordBatch(NOW)).isEqualTo(1);

    assertThat(off.isStatRecorded()).isTrue();
    assertThat(off.getStatConsultantId()).isNull();
    verify(counters, never()).add(anyString(), any(), any(), anyString(), anyInt(), anyInt());
  }

  /** The query may name a tenant more than once: its switch is still read once. */
  @Test
  void recordBatch_readsTheSwitchOnce_when_aTenantIsNamedTwice() {
    var first = settled(7L);
    var second = settled(7L);
    givenBatch(List.of(7L, 7L), first, second);
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.of(true));

    assertThat(recorder.recordBatch(NOW)).isEqualTo(2);

    verify(statisticsFeatureGate, times(1)).switchOfTenant(7L);
  }

  /**
   * A full page of held-back rows at the front does not stop the counting of the tenants behind it:
   * the batch pages past them (head-of-line blocking, #1881 review).
   */
  @Test
  void recordBatch_pagesPastAFullPageOfHeldBackRows() {
    var heldBack = new ArrayList<SessionAppointment>();
    for (int i = 0; i < AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      heldBack.add(settled(7L));
    }
    givenBatch(List.of(7L), heldBack.toArray(SessionAppointment[]::new));
    var behind = settled(8L);
    var lastHeldBack = heldBack.getLast().getId();
    when(appointments.findIdsToRecordInStatisticsAfter(eq(NOW), eq(lastHeldBack), any()))
        .thenReturn(List.of(behind.getId()));
    when(appointments.findTenantIdsOf(List.of(behind.getId()))).thenReturn(List.of(8L));
    when(appointments.findByIdForUpdate(behind.getId())).thenReturn(Optional.of(behind));
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());
    when(statisticsFeatureGate.switchOfTenant(8L)).thenReturn(Optional.of(true));

    assertThat(recorder.recordBatch(NOW)).isEqualTo(1);

    assertThat(behind.isStatRecorded()).isTrue();
    assertThat(heldBack).noneMatch(SessionAppointment::isStatRecorded);
    verify(statisticsFeatureGate, times(1)).switchOfTenant(7L);
  }

  /** Only held-back rows are left: 0, so a caller repeating the batch until 0 ends its run. */
  @Test
  void recordBatch_returnsZero_when_onlyHeldBackRowsAreLeft() {
    var heldBack = settled(7L);
    givenBatch(List.of(7L), heldBack);
    when(appointments.findIdsToRecordInStatisticsAfter(eq(NOW), eq(heldBack.getId()), any()))
        .thenReturn(List.of());
    when(statisticsFeatureGate.switchOfTenant(7L)).thenReturn(Optional.empty());

    assertThat(recorder.recordBatch(NOW)).isZero();

    assertThat(heldBack.isStatRecorded()).isFalse();
  }

  private void givenBatch(List<Long> tenantIds, SessionAppointment... rows) {
    var ids = Arrays.stream(rows).map(SessionAppointment::getId).toList();
    when(appointments.findIdsToRecordInStatistics(eq(NOW), any())).thenReturn(ids);
    when(appointments.findTenantIdsOf(ids)).thenReturn(tenantIds);
    for (var row : rows) {
      when(appointments.findByIdForUpdate(row.getId())).thenReturn(Optional.of(row));
    }
  }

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
