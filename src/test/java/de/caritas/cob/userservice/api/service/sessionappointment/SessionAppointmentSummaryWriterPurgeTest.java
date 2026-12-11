package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentSummaryRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/**
 * CodeRabbit on #1884: a retention batch with several appointments of one conversation writes its
 * summary once, with the latest of their dates, instead of once per appointment.
 */
@ExtendWith(MockitoExtension.class)
class SessionAppointmentSummaryWriterPurgeTest {

  @Mock private SessionAppointmentSummaryRepository summaries;
  @Mock private SessionAppointmentRepository appointments;
  @Mock private PlatformTransactionManager transactionManager;

  @Test
  void beforePurge_Should_WriteEachSummaryOnce_WithTheLatestCountedDate() {
    var writer = new SessionAppointmentSummaryWriter(summaries, appointments, transactionManager);
    var one = session(1L);
    var two = session(2L);
    var summaryOfOne = new SessionAppointmentSummary();
    summaryOfOne.setPurgedLastDate("2026-01-05");
    var summaryOfTwo = new SessionAppointmentSummary();
    when(summaries.findForUpdate(1L)).thenReturn(Optional.of(summaryOfOne));
    when(summaries.findForUpdate(2L)).thenReturn(Optional.of(summaryOfTwo));

    writer.beforePurge(
        List.of(
            counted(one, "2026-03-10T10:00:00Z"),
            counted(two, "2026-02-01T10:00:00Z"),
            counted(one, "2026-04-20T10:00:00Z"),
            notCounted(two, "2099-05-01T10:00:00Z"),
            counted(one, "2026-01-02T10:00:00Z")));

    verify(summaries, times(1)).createIfMissing(1L);
    verify(summaries, times(1)).findForUpdate(1L);
    verify(summaries, times(1)).createIfMissing(2L);
    verify(summaries, times(1)).findForUpdate(2L);
    assertThat(summaryOfOne.getPurgedLastDate()).isEqualTo("2026-04-20");
    assertThat(summaryOfTwo.getPurgedLastDate())
        .as("an appointment not counted that has not taken place leaves the date alone")
        .isEqualTo("2026-02-01");
  }

  /**
   * CodeRabbit on #1884: a summary still behind the statistics when the purge reaches it is brought
   * up before the appointments go, so the purge cannot delete counted appointments it never added.
   */
  @Test
  void beforePurge_Should_BringABehindSummaryUp_BeforeTheAppointmentsGo() {
    var writer = new SessionAppointmentSummaryWriter(summaries, appointments, transactionManager);
    var one = session(1L);
    var summary = new SessionAppointmentSummary();
    summary.setAppointmentCount(1);
    summary.setLastDate("2026-01-02");
    when(summaries.findForUpdate(1L)).thenReturn(Optional.of(summary));
    var purgedOld = counted(one, "2026-02-01T10:00:00Z");
    var purgedNewer = counted(one, "2026-03-10T10:00:00Z");
    when(appointments.findAllOfSession(1L))
        .thenReturn(
            List.of(
                purgedOld,
                purgedNewer,
                counted(one, "2026-01-02T10:00:00Z"),
                notCounted(one, "2026-06-01T10:00:00Z")));

    writer.beforePurge(List.of(purgedOld, purgedNewer));

    assertThat(summary.getAppointmentCount()).isEqualTo(3);
    assertThat(summary.getLastDate()).isEqualTo("2026-03-10");
    assertThat(summary.getPurgedLastDate()).isEqualTo("2026-03-10");
  }

  /**
   * CodeRabbit on #1884: the counted appointments are read in a read-only READ COMMITTED
   * transaction of their own, not in the purge's snapshot, so one another replica counted after the
   * purge's first read is seen.
   */
  @Test
  void beforePurge_Should_ReadTheCountedAppointmentsCommitted_NotInThePurgeSnapshot() {
    var writer = new SessionAppointmentSummaryWriter(summaries, appointments, transactionManager);
    var summary = new SessionAppointmentSummary();
    when(summaries.findForUpdate(1L)).thenReturn(Optional.of(summary));
    var purged = counted(session(1L), "2026-02-01T10:00:00Z");
    when(appointments.findAllOfSession(1L)).thenReturn(List.of(purged));

    writer.beforePurge(List.of(purged));

    verify(transactionManager)
        .getTransaction(
            argThat(
                definition ->
                    definition.getPropagationBehavior()
                            == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                        && definition.getIsolationLevel()
                            == TransactionDefinition.ISOLATION_READ_COMMITTED
                        && definition.isReadOnly()));
    assertThat(summary.getAppointmentCount()).isEqualTo(1);
  }

  @Test
  void beforePurge_Should_NotLowerASummary_ThatIsAhead() {
    var writer = new SessionAppointmentSummaryWriter(summaries, appointments, transactionManager);
    var one = session(1L);
    var summary = new SessionAppointmentSummary();
    summary.setAppointmentCount(5);
    summary.setLastDate("2026-04-01");
    when(summaries.findForUpdate(1L)).thenReturn(Optional.of(summary));
    var purged = counted(one, "2026-02-01T10:00:00Z");
    when(appointments.findAllOfSession(1L)).thenReturn(List.of(purged));

    writer.beforePurge(List.of(purged));

    assertThat(summary.getAppointmentCount()).isEqualTo(5);
    assertThat(summary.getLastDate()).isEqualTo("2026-04-01");
  }

  @Test
  void beforePurge_Should_WriteNothing_WhenNoneWasCountedOrTookPlace() {
    var writer = new SessionAppointmentSummaryWriter(summaries, appointments, transactionManager);
    var cancelled = notCounted(session(3L), "2026-05-01T10:00:00Z");
    cancelled.setStatus(Status.CANCELLED);

    writer.beforePurge(List.of(notCounted(session(3L), "2099-05-01T10:00:00Z"), cancelled));

    verify(summaries, never()).createIfMissing(3L);
  }

  /**
   * Code review on #1884: an appointment that took place but was never counted (statistics off,
   * counsellor deletion begun, or the uncounted cap) is deleted by the retention job too. The
   * summary endpoint counted it live while it was stored; it must keep counting it once it is gone,
   * as the summary includes deleted appointments.
   */
  @Test
  void beforePurge_Should_KeepAnUncountedAppointmentThatTookPlace_InTheSummary() {
    var writer = new SessionAppointmentSummaryWriter(summaries, appointments, transactionManager);
    var one = session(1L);
    var summary = new SessionAppointmentSummary();
    summary.setAppointmentCount(1);
    summary.setLastDate("2026-01-02");
    when(summaries.findForUpdate(1L)).thenReturn(Optional.of(summary));
    var purgedA = notCounted(one, "2026-02-01T10:00:00Z");
    var purgedB = notCounted(one, "2026-03-10T10:00:00Z");
    when(appointments.findAllOfSession(1L))
        .thenReturn(List.of(purgedA, purgedB, counted(one, "2026-01-02T10:00:00Z")));

    writer.beforePurge(List.of(purgedA, purgedB));

    verify(summaries, times(1)).findForUpdate(1L);
    assertThat(summary.getAppointmentCount()).isEqualTo(3);
    assertThat(summary.getLastDate()).isEqualTo("2026-03-10");
    assertThat(summary.getPurgedLastDate()).isEqualTo("2026-03-10");
  }

  private static Session session(Long id) {
    var session = new Session();
    session.setId(id);
    return session;
  }

  private static SessionAppointment counted(Session session, String start) {
    var appointment = notCounted(session, start);
    appointment.setStatRecorded(true);
    return appointment;
  }

  private static SessionAppointment notCounted(Session session, String start) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStatus(Status.SCHEDULED);
    appointment.setStartTime(Instant.parse(start));
    appointment.setEndTime(Instant.parse(start).plusSeconds(3600));
    return appointment;
  }
}
