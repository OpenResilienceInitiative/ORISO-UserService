package de.caritas.cob.userservice.api.service.statistics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository.KindTotals;
import de.caritas.cob.userservice.api.port.out.ConsultantStatisticsRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantStatisticsRepository.AppointmentKindCount;
import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionPeriods;
import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionPurger;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * UserService#1880 checkpoint 1 (ADR-042 §3): the counsellor statistics move from counting
 * appointment rows to counters, so the retention job can delete the rows later. Counters plus the
 * rows not yet recorded must give the numbers the row count gave before, at every moment.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({
  AppointmentStatisticsRecorder.class,
  AppointmentRetentionPurger.class,
  ConsultantIdentityHasher.class,
  SessionAppointmentSummaryWriter.class
})
class AppointmentStatisticsRecorderIT {

  private static final Long TENANT_ID = 1L;

  /** Thursday 16 July 2026, 12:00 UTC. */
  private static final Instant NOW = Instant.parse("2026-07-16T12:00:00Z");

  private static final LocalDate JULY_1 = LocalDate.parse("2026-07-01");
  private static final LocalDate JULY_31 = LocalDate.parse("2026-07-31");

  @Autowired private AppointmentStatisticsRecorder recorder;
  @Autowired private ConsultantAppointmentStatRepository counters;
  @Autowired private ConsultantStatisticsRepository liveCounts;
  @Autowired private ConsultantIdentityHasher hasher;
  @Autowired private EntityManager entityManager;
  @Autowired private AppointmentRetentionPurger purger;
  @Autowired private SessionAppointmentSummaryWriter summaryWriter;
  @MockitoBean private StatisticsFeatureGate statisticsFeatureGate;

  private Session own;
  private String consultantId;

  @BeforeEach
  void setUp() {
    own = entityManager.find(Session.class, 1L);
    own.setTenantId(TENANT_ID);
    consultantId = own.getConsultant().getId();
    when(statisticsFeatureGate.isEnabledForTenant(any())).thenReturn(true);
  }

  /**
   * A tenant that has not opted in to statistics keeps no appointment counters, not even from the
   * backfill: the rows are only marked, so the scheduler does not pick them up again (Codex review
   * on #1881).
   */
  @Test
  void recordShouldOnlyMarkTheAppointmentsOfATenantWithoutStatistics() {
    when(statisticsFeatureGate.isEnabledForTenant(TENANT_ID)).thenReturn(false);
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    var cancelled = appointment("2026-07-20T10:00:00Z", Status.CANCELLED, Kind.PHONE);
    flushAndClear();

    recordAll();

    assertThat(counters.findAll()).isEmpty();
    assertThat(recorded(past)).isTrue();
    assertThat(recorded(cancelled)).isTrue();
    assertThat(entityManager.find(SessionAppointment.class, past.getId()))
        .extracting(SessionAppointment::getStatConsultantId)
        .isNull();
  }

  @Test
  void recordShouldCountEndedAppointmentsPerBerlinDayAndKindAndCancelledOnesAtOnce() {
    // 22:30 UTC on 1 July is 00:30 on 2 July in Berlin.
    var lateEvening = appointment("2026-07-01T22:30:00Z", Status.SCHEDULED, Kind.VIDEO);
    appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    appointment("2026-07-03T10:00:00Z", Status.SCHEDULED, null);
    appointment("2026-07-20T10:00:00Z", Status.CANCELLED, Kind.PHONE);
    var future = appointment("2026-07-20T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    var declined = appointment("2026-07-04T10:00:00Z", Status.DECLINED, Kind.PHONE);
    flushAndClear();

    recordAll();

    assertThat(counters.findAll())
        .extracting(
            c -> c.getStatDay().toString(),
            c -> c.getKind(),
            c -> c.getRealisedCount(),
            c -> c.getCancelledCount())
        .containsExactlyInAnyOrder(
            tuple("2026-07-02", "VIDEO", 2, 0),
            tuple("2026-07-03", "UNKNOWN", 1, 0),
            tuple("2026-07-20", "PHONE", 0, 1));
    assertThat(counters.findAll()).allMatch(c -> c.getConsultantHmac().equals(hash()));
    // The row keeps the counsellor's id, never the pseudonym (UserService#1027).
    assertThat(entityManager.find(SessionAppointment.class, lateEvening.getId()))
        .extracting(SessionAppointment::getStatConsultantId)
        .isEqualTo(consultantId);
    assertThat(recorded(lateEvening)).isTrue();
    assertThat(recorded(future)).isFalse();
    assertThat(recorded(declined)).isFalse();
  }

  @Test
  void recordShouldBeIdempotent() {
    appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();

    recordAll();
    recordAll();

    assertThat(counters.findAll())
        .singleElement()
        .extracting(c -> c.getRealisedCount())
        .isEqualTo(1);
  }

  /**
   * Acceptance of #1880: the statistics stay the same. Before the first run everything is counted
   * from the rows, after it everything from the counters; the sum is the same, and the same again
   * once the rows the counters cover are gone.
   */
  @Test
  void countersPlusUnrecordedRowsShouldEqualTheRowCountBeforeAndAfterRecordingAndDeletion() {
    appointment("2026-07-01T22:30:00Z", Status.SCHEDULED, Kind.VIDEO);
    appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    appointment("2026-07-03T10:00:00Z", Status.SCHEDULED, Kind.ONSITE);
    appointment("2026-07-03T11:00:00Z", Status.SCHEDULED, null);
    appointment("2026-07-16T11:30:00Z", Status.SCHEDULED, Kind.CHAT); // running at NOW
    appointment("2026-07-05T10:00:00Z", Status.CANCELLED, Kind.CHAT);
    appointment("2026-07-25T10:00:00Z", Status.CANCELLED, Kind.VIDEO);
    appointment("2026-07-25T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    appointment("2026-06-30T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();
    var before = statistics();

    recordAll();
    var afterRecording = statistics();
    entityManager
        .createQuery("DELETE FROM SessionAppointment a WHERE a.statRecorded = true")
        .executeUpdate();
    flushAndClear();
    var afterDeletion = statistics();

    assertThat(before)
        .containsEntry("VIDEO", 1L)
        .containsEntry("PHONE", 1L)
        .containsEntry("ONSITE", 1L)
        .containsEntry("CHAT", 1L)
        .containsEntry("UNKNOWN", 1L)
        .containsEntry("CANCELLED", 2L);
    assertThat(afterRecording).isEqualTo(before);
    assertThat(afterDeletion).isEqualTo(before);
  }

  /**
   * The conversation moved to another counsellor after the appointment was counted: retracting it
   * takes it from the counsellor it was counted for (Codex review on #1884).
   */
  @Test
  void retractShouldTakeTheAppointmentFromTheCounsellorItWasCountedFor() {
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();
    recordAll();
    var other =
        entityManager
            .createQuery("SELECT c FROM Consultant c WHERE c.id <> :id", Consultant.class)
            .setParameter("id", consultantId)
            .setMaxResults(1)
            .getSingleResult();
    entityManager.find(Session.class, own.getId()).setConsultant(other);
    flushAndClear();

    var loaded = entityManager.find(SessionAppointment.class, past.getId());
    recorder.retract(loaded);
    flushAndClear();

    assertThat(counters.findAll())
        .singleElement()
        .extracting(c -> c.getConsultantHmac(), c -> c.getRealisedCount())
        .containsExactly(hash(), 0);
  }

  /**
   * The counsellor the appointment was counted for was deleted with their counters: a retraction by
   * the counsellor who took over must not create that counter again.
   */
  @Test
  void retractShouldNotCreateTheCounterOfADeletedCounsellorAgain() {
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();
    recordAll();
    counters.deleteByConsultantHmac(hash());
    flushAndClear();

    var loaded = entityManager.find(SessionAppointment.class, past.getId());
    recorder.retract(loaded);
    flushAndClear();

    assertThat(counters.findAll()).isEmpty();
    assertThat(recorded(past)).isFalse();
  }

  /** A counsellor cancels an appointment that already took place: it moves to cancelled. */
  @Test
  void retractShouldTakeARecordedAppointmentOutOfTheCountersAgain() {
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();
    recordAll();

    var loaded = entityManager.find(SessionAppointment.class, past.getId());
    recorder.retract(loaded);
    loaded.setStatus(Status.CANCELLED);
    flushAndClear();
    recordAll();

    assertThat(counters.findAll())
        .singleElement()
        .extracting(c -> c.getRealisedCount(), c -> c.getCancelledCount())
        .containsExactly(0, 1);
  }

  /**
   * ADR-042 §5: the conversation keeps how many appointments took place and the date of the last
   * one; a retracted appointment leaves it again.
   */
  @Test
  void theConversationSummaryShouldFollowTheCountedAppointments() {
    appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    var last = appointment("2026-07-10T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    appointment("2026-07-12T10:00:00Z", Status.CANCELLED, Kind.PHONE);
    appointment("2026-07-20T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    flushAndClear();
    recordAll();

    var summary = entityManager.find(SessionAppointmentSummary.class, own.getId());
    assertThat(summary.getAppointmentCount()).isEqualTo(2);
    assertThat(summary.getLastDate()).isEqualTo("2026-07-10");

    var loaded = entityManager.find(SessionAppointment.class, last.getId());
    recorder.retract(loaded);
    loaded.setStatus(Status.CANCELLED);
    flushAndClear();

    summary = entityManager.find(SessionAppointmentSummary.class, own.getId());
    assertThat(summary.getAppointmentCount()).isEqualTo(1);
    assertThat(summary.getLastDate()).isEqualTo("2026-07-02");
  }

  /**
   * Retention deleted the older appointment; when the latest is then retracted, the summary falls
   * back to the deleted one's date instead of losing it (Codex review on #1884).
   */
  @Test
  void theSummaryShouldKeepTheDateOfADeletedAppointmentWhenTheLatestIsRetracted() {
    appointment("2026-03-10T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    var latest = appointment("2026-07-10T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    flushAndClear();
    recordAll();
    purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    flushAndClear();

    var loaded = entityManager.find(SessionAppointment.class, latest.getId());
    recorder.retract(loaded);
    loaded.setStatus(Status.CANCELLED);
    flushAndClear();

    var summary = entityManager.find(SessionAppointmentSummary.class, own.getId());
    assertThat(summary.getAppointmentCount()).isEqualTo(1);
    assertThat(summary.getLastDate()).isEqualTo("2026-03-10");
  }

  /**
   * Appointments counted before the summary existed (before this release) are added to it once by
   * the statistics run; a summary already in step is left alone (review on #1884).
   */
  @Test
  void aConversationCountedBeforeItsSummaryExistedShouldGetItsSummary() {
    appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    appointment("2026-07-10T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    flushAndClear();
    recordAll();
    entityManager
        .createNativeQuery("DELETE FROM session_appointment_summary WHERE session_id = :id")
        .setParameter("id", own.getId())
        .executeUpdate();
    flushAndClear();

    assertThat(summaryWriter.repairBehindStatistics(200)).isEqualTo(1);
    flushAndClear();
    var summary = entityManager.find(SessionAppointmentSummary.class, own.getId());
    assertThat(summary.getAppointmentCount()).isEqualTo(2);
    assertThat(summary.getLastDate()).isEqualTo("2026-07-10");
    assertThat(summaryWriter.repairBehindStatistics(200)).as("in step now").isZero();
  }

  /** The statistics as {@code ConsultantStatisticsService} reads them for July, by kind. */
  private Map<String, Long> statistics() {
    var result = new HashMap<String, Long>();
    var from = Instant.parse("2026-06-30T22:00:00Z");
    var to = Instant.parse("2026-07-31T22:00:00Z");
    for (KindTotals totals : counters.sumInPeriod(hash(), TENANT_ID, JULY_1, JULY_31)) {
      result.merge(totals.getKind(), totals.getRealised(), Long::sum);
      result.merge("CANCELLED", totals.getCancelled(), Long::sum);
    }
    for (AppointmentKindCount count :
        liveCounts.countUnrecordedRealisedByKindStartingIn(consultantId, TENANT_ID, from, NOW)) {
      var kind = count.getKind() == null ? "UNKNOWN" : count.getKind().name();
      result.merge(kind, count.getTotal(), Long::sum);
    }
    result.merge(
        "CANCELLED",
        liveCounts.countUnrecordedCancelledStartingIn(consultantId, TENANT_ID, from, to),
        Long::sum);
    result.values().removeIf(value -> value == 0L);
    return result;
  }

  private void recordAll() {
    while (recorder.recordBatch(NOW) > 0) {
      // until every settled appointment is recorded
    }
    flushAndClear();
  }

  private String hash() {
    return hasher.hash(consultantId);
  }

  private boolean recorded(SessionAppointment appointment) {
    return entityManager.find(SessionAppointment.class, appointment.getId()).isStatRecorded();
  }

  private void flushAndClear() {
    entityManager.flush();
    entityManager.clear();
  }

  private SessionAppointment appointment(String start, Status status, Kind kind) {
    var appointment = new SessionAppointment();
    appointment.setSession(entityManager.find(Session.class, own.getId()));
    appointment.setStartTime(Instant.parse(start));
    appointment.setEndTime(Instant.parse(start).plusSeconds(3600));
    appointment.setStatus(status);
    appointment.setKind(kind);
    entityManager.persist(appointment);
    return appointment;
  }
}
