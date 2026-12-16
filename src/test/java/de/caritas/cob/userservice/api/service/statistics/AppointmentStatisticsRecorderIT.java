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
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionPeriods;
import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionPurger;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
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
  @Autowired private SessionAppointmentRepository appointments;
  @MockitoBean private StatisticsFeatureGate statisticsFeatureGate;

  private Session own;
  private String consultantId;

  @BeforeEach
  void setUp() {
    own = entityManager.find(Session.class, 1L);
    own.setTenantId(TENANT_ID);
    consultantId = own.getConsultant().getId();
    when(statisticsFeatureGate.switchOfTenant(any())).thenReturn(Optional.of(true));
  }

  /**
   * A tenant that has not opted in to statistics keeps no appointment counters, not even from the
   * backfill: the rows are only marked, so the scheduler does not pick them up again (Codex review
   * on #1881).
   */
  @Test
  void recordShouldOnlyMarkTheAppointmentsOfATenantWithoutStatistics() {
    when(statisticsFeatureGate.switchOfTenant(TENANT_ID)).thenReturn(Optional.of(false));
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

  /**
   * More rows still ahead than one page holds, all before the settled one in id order (the end is
   * encrypted and checked in memory, ADR-042 §4): the first page records nothing but moves the
   * cursor on, and the run reaches the settled row behind (review on #1884).
   */
  @Test
  void recordShouldPagePastMoreRowsStillAheadThanABatchHolds() {
    for (int i = 0; i <= AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      appointment("2026-08-01T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    }
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();
    var last = UUID.fromString("ffffffff-ffff-4fff-bfff-ffffffffffff");
    entityManager
        .createNativeQuery("UPDATE session_appointment SET id = :last WHERE id = :id")
        .setParameter("last", last.toString())
        .setParameter("id", past.getId().toString())
        .executeUpdate();
    flushAndClear();

    var first = recorder.recordBatch(NOW, null);
    assertThat(first.dealtWith()).isZero();
    assertThat(first.exhausted()).isFalse();
    recordAll();

    assertThat(entityManager.find(SessionAppointment.class, last).isStatRecorded()).isTrue();
  }

  /**
   * The tenant's statistics switch cannot be read (TenantService down): the rows stay unmarked, so
   * the next run counts them once the switch is known again, and the batch reports no progress, so
   * the run ends instead of looping on them (#1881 review).
   */
  @Test
  void recordShouldLeaveTheAppointmentsUnmarkedWhileTheStatisticsSwitchIsUnknown() {
    when(statisticsFeatureGate.switchOfTenant(TENANT_ID)).thenReturn(Optional.empty());
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    var cancelled = appointment("2026-07-20T10:00:00Z", Status.CANCELLED, Kind.PHONE);
    flushAndClear();

    var batch = recorder.recordBatch(NOW, null);
    assertThat(batch.dealtWith()).isZero();
    assertThat(batch.heldBack()).isEqualTo(2);
    assertThat(batch.exhausted()).isTrue();
    flushAndClear();

    assertThat(counters.findAll()).isEmpty();
    assertThat(recorded(past)).isFalse();
    assertThat(recorded(cancelled)).isFalse();
    assertThat(heldSince(past)).as("the first hold-back is noted").isEqualTo(NOW);
    recorder.recordBatch(NOW.plusSeconds(60), null);
    flushAndClear();
    assertThat(heldSince(cancelled)).as("and kept, not moved on").isEqualTo(NOW);

    when(statisticsFeatureGate.switchOfTenant(TENANT_ID)).thenReturn(Optional.of(true));
    recordAll();
    assertThat(heldSince(past)).as("cleared once counted").isNull();

    assertThat(counters.findAll())
        .extracting(c -> c.getKind(), c -> c.getRealisedCount(), c -> c.getCancelledCount())
        .containsExactlyInAnyOrder(tuple("VIDEO", 1, 0), tuple("PHONE", 0, 1));
    assertThat(recorded(past)).isTrue();
    assertThat(recorded(cancelled)).isTrue();
  }

  /**
   * The statistics grace runs from the first hold-back, not from the appointment's end: on the
   * first start after a restore every old row is long past its period, and a TenantService outage
   * during that start must not delete them uncounted. Held back past the grace, they go (review on
   * #1883).
   */
  @Test
  void theStartUpPurgeAfterAHeldBackWalkShouldKeepOldRowsUntilTheGraceHasPassed() {
    when(statisticsFeatureGate.switchOfTenant(TENANT_ID)).thenReturn(Optional.empty());
    var old = appointment("2025-12-01T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();
    recorder.recordBatch(NOW, null);
    flushAndClear();

    var startUp = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    flushAndClear();

    assertThat(startUp.uncounted()).isZero();
    assertThat(startUp.heldForStatistics()).isEqualTo(1);
    assertThat(entityManager.find(SessionAppointment.class, old.getId())).isNotNull();

    var later = NOW.plus(Duration.ofDays(8));
    var dry = purger.purge(later, AppointmentRetentionPeriods.defaults(), true, 500);
    var afterGrace = purger.purge(later, AppointmentRetentionPeriods.defaults(), false, 500);
    flushAndClear();

    assertThat(dry.counts()).isEqualTo(afterGrace.counts());
    assertThat(afterGrace.counts()).containsEntry("session_appointment.took_place.uncounted", 1L);
    assertThat(entityManager.find(SessionAppointment.class, old.getId())).isNull();
  }

  /**
   * A conversation without a counsellor is never in any counsellor's statistics: its appointment is
   * marked even while the tenant's switch is unknown, as it was before (#1881 review).
   */
  @Test
  void recordShouldMarkAnAppointmentWithoutCounsellor_evenWhileTheSwitchIsUnknown() {
    when(statisticsFeatureGate.switchOfTenant(TENANT_ID)).thenReturn(Optional.empty());
    entityManager.find(Session.class, own.getId()).setConsultant(null);
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();

    recordAll();

    assertThat(recorded(past)).isTrue();
    assertThat(counters.findAll()).isEmpty();
  }

  /**
   * More than a full batch of held-back rows sorts before the row of a reachable tenant: that row
   * is still counted, and the run still ends (head-of-line blocking, #1881 review).
   */
  @Test
  void recordShouldCountOtherTenantsBehindAFullPageOfHeldBackAppointments() {
    when(statisticsFeatureGate.switchOfTenant(TENANT_ID)).thenReturn(Optional.empty());
    var otherTenant = 2L;
    var otherSession =
        entityManager
            .createQuery("SELECT s FROM Session s WHERE s.id <> :id", Session.class)
            .setParameter("id", own.getId())
            .setMaxResults(1)
            .getSingleResult();
    otherSession.setTenantId(otherTenant);
    otherSession.setConsultant(own.getConsultant());
    for (int i = 0; i <= AppointmentStatisticsRecorder.BATCH_SIZE; i++) {
      var heldBack = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
      flushAndClear();
      setId(heldBack, String.format("00000000-0000-0000-0000-%012d", i));
    }
    var behind = appointment("2026-07-03T10:00:00Z", Status.SCHEDULED, Kind.PHONE);
    behind.setSession(entityManager.find(Session.class, otherSession.getId()));
    flushAndClear();
    setId(behind, "ffffffff-ffff-ffff-ffff-ffffffffffff");

    recordAll();

    assertThat(counters.findAll())
        .singleElement()
        .extracting(c -> c.getTenantId(), c -> c.getKind(), c -> c.getRealisedCount())
        .containsExactly(otherTenant, "PHONE", 1);
    assertThat(
            entityManager
                .createQuery(
                    "SELECT COUNT(a) FROM SessionAppointment a WHERE a.statRecorded = false",
                    Long.class)
                .getSingleResult())
        .isEqualTo(AppointmentStatisticsRecorder.BATCH_SIZE + 1L);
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

  /**
   * The deletion of a counsellor removes their counters before it clears the conversations'
   * counsellor: a batch in between must not create the counter again (review on #1883). The rows
   * wait, so a cancelled deletion still counts them.
   */
  @Test
  void recordShouldWaitForTheAppointmentsOfACounsellorBeingDeleted() {
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    entityManager
        .find(Consultant.class, consultantId)
        .setDeleteDate(LocalDateTime.parse("2026-07-10T00:00:00"));
    flushAndClear();

    assertThat(recorder.recordBatch(NOW, null))
        .as("not picked up, so a drain ends")
        .isEqualTo(new AppointmentStatisticsRecorder.BatchResult(0, 0, null, true));
    assertThat(appointments.findUnrecordedInStatistics(PageRequest.of(0, 10))).isEmpty();
    assertThat(appointments.findUnrecordedInStatisticsAfter(new UUID(0, 0), PageRequest.of(0, 10)))
        .as("nor by the paging after an id")
        .isEmpty();
    flushAndClear();
    assertThat(counters.findAll()).isEmpty();
    assertThat(recorded(past)).isFalse();

    entityManager.find(Consultant.class, consultantId).setDeleteDate(null);
    flushAndClear();
    recordAll();

    assertThat(counters.findAll())
        .singleElement()
        .extracting(c -> c.getConsultantHmac(), c -> c.getRealisedCount())
        .containsExactly(hash(), 1);
  }

  /**
   * The counsellor has been claimed for hard deletion, after their statistics were cleaned up or
   * before: an appointment counted now gets no counter and no id of theirs (#1881 review).
   */
  @Test
  void recordShouldCountNothingForACounsellorClaimedForHardDeletion() {
    entityManager
        .find(Consultant.class, consultantId)
        .setDeletionLifecycleState(DeletionLifecycleState.HARD_DELETE_IN_PROGRESS);
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    flushAndClear();

    recordAll();

    assertThat(counters.findAll()).isEmpty();
    var loaded = entityManager.find(SessionAppointment.class, past.getId());
    assertThat(loaded.isStatRecorded()).isTrue();
    assertThat(loaded.getStatConsultantId()).isEqualTo(SessionAppointment.DELETED_COUNSELLOR);
    assertThat(appointments.clearStatisticsCounsellor(consultantId)).isZero();
  }

  /**
   * An appointment counted for a counsellor who took the conversation over from them stays out of
   * the successor's statistics, also once the first counsellor is deleted (#1881 review).
   */
  @Test
  void deletingACounsellorShouldNotMoveTheirAppointmentsIntoTheSuccessorsStatistics() {
    appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    appointment("2026-07-05T10:00:00Z", Status.CANCELLED, Kind.CHAT);
    flushAndClear();
    recordAll();
    var successor =
        entityManager
            .createQuery("SELECT c FROM Consultant c WHERE c.id <> :id", Consultant.class)
            .setParameter("id", consultantId)
            .setMaxResults(1)
            .getSingleResult()
            .getId();
    entityManager
        .find(Session.class, own.getId())
        .setConsultant(entityManager.find(Consultant.class, successor));
    flushAndClear();
    var predecessor = consultantId;
    consultantId = successor;
    var before = statistics();

    counters.deleteByConsultantHmac(hasher.hash(predecessor));
    assertThat(appointments.clearStatisticsCounsellor(predecessor)).isEqualTo(2);
    flushAndClear();

    assertThat(statistics()).isEqualTo(before).isEmpty();
  }

  /**
   * An appointment that settled while its counsellor's deletion was pending was never counted. The
   * hard delete marks it for the deleted counsellor, so once the conversation has no counsellor the
   * recorder does not count it for nobody and it stays out of the successor's statistics (#1883
   * review).
   */
  @Test
  void anAppointmentThatSettledDuringThePendingDeletionShouldStayOutOfTheSuccessorsStatistics() {
    var past = appointment("2026-07-02T10:00:00Z", Status.SCHEDULED, Kind.VIDEO);
    var future = appointment("2026-07-20T10:00:00Z", Status.SCHEDULED, Kind.CHAT);
    entityManager
        .find(Consultant.class, consultantId)
        .setDeleteDate(LocalDateTime.parse("2026-07-10T00:00:00"));
    flushAndClear();
    recordAll();
    assertThat(recorded(past)).as("waits while the deletion is pending").isFalse();

    var predecessor = consultantId;
    counters.deleteByConsultantHmac(hasher.hash(predecessor));
    appointments.clearStatisticsCounsellor(predecessor);
    assertThat(appointments.markSettledUncountedOfDeletedCounsellor(predecessor, NOW)).isEqualTo(1);
    entityManager.find(Session.class, own.getId()).setConsultant(null);
    flushAndClear();
    recordAll();

    var successor =
        entityManager
            .createQuery("SELECT c FROM Consultant c WHERE c.id <> :id", Consultant.class)
            .setParameter("id", predecessor)
            .setMaxResults(1)
            .getSingleResult()
            .getId();
    entityManager
        .find(Session.class, own.getId())
        .setConsultant(entityManager.find(Consultant.class, successor));
    flushAndClear();
    consultantId = successor;

    assertThat(statistics()).isEmpty();
    assertThat(entityManager.find(SessionAppointment.class, past.getId()).getStatConsultantId())
        .isEqualTo(SessionAppointment.DELETED_COUNSELLOR);
    assertThat(recorded(future)).as("not settled yet, left for whoever holds it then").isFalse();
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

  /** One run as the scheduler does it: from the start, cursor carried, until exhausted. */
  private void recordAll() {
    String after = null;
    AppointmentStatisticsRecorder.BatchResult batch;
    do {
      batch = recorder.recordBatch(NOW, after);
      after = batch.lastIdReached();
    } while (!batch.exhausted());
    flushAndClear();
  }

  private String hash() {
    return hasher.hash(consultantId);
  }

  private Instant heldSince(SessionAppointment appointment) {
    return entityManager.find(SessionAppointment.class, appointment.getId()).getStatHeldSince();
  }

  private boolean recorded(SessionAppointment appointment) {
    return entityManager.find(SessionAppointment.class, appointment.getId()).isStatRecorded();
  }

  /** Fixes the row's id, so the order of the batches is known. */
  private void setId(SessionAppointment appointment, String id) {
    entityManager
        .createNativeQuery("UPDATE session_appointment SET id = :id WHERE id = :old")
        .setParameter("id", id)
        .setParameter("old", appointment.getId().toString())
        .executeUpdate();
    flushAndClear();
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
