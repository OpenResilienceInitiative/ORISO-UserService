package de.caritas.cob.userservice.api.service.appointmentretention;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarConsultationOnce;
import de.caritas.cob.userservice.api.model.CalendarConsultationOnceBlocker;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox;
import de.caritas.cob.userservice.api.model.GroupAppointmentOccurrenceState;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.service.appointmentcrypto.BlockerFingerprint;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * UserService#1880 checkpoint 2, ADR-042 §2: old appointment data is deleted after its period; a
 * dry run only counts. Every rule gets a row just past its period and one just inside it.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({AppointmentRetentionPurger.class, SessionAppointmentSummaryWriter.class})
class AppointmentRetentionIT {

  private static final Instant NOW = Instant.parse("2026-12-07T03:40:00Z");

  @Autowired private AppointmentRetentionPurger purger;
  @Autowired private EntityManager entityManager;

  @Test
  void aDryRunShouldCountWhatARealRunDeletesAndDeleteNothing() {
    seed();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    assertThat(dry.total()).isEqualTo(9);
    assertThat(dry.heldForStatistics()).as("not counted yet, reported").isEqualTo(1);
    assertThat(countAll()).isEqualTo(20);

    var real = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    entityManager.clear();

    assertThat(real.counts()).isEqualTo(dry.counts());
    assertThat(real.counts())
        .containsEntry("session_appointment.took_place", 1L)
        .containsEntry("session_appointment.cancelled_or_declined", 2L)
        .containsEntry("calendar_move_proposal.decided", 1L)
        .containsEntry("calendar_colleague_appointment", 1L)
        .containsEntry("calendar_blocker", 1L)
        .containsEntry("group_appointment_mail_outbox", 2L)
        .containsEntry("group_appointment_occurrence_state", 1L);
    assertThat(countAll()).isEqualTo(20 - 9 - 1); // + the proposal of a deleted appointment
    assertThat(attendees()).as("attendees go with their colleague appointment").isEqualTo(1);
    assertThat(purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500).total())
        .as("idempotent")
        .isZero();
  }

  @Test
  void smallBatchesShouldDeleteEverythingDueAsWell() {
    seed();

    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 1);

    assertThat(result.total()).isEqualTo(9);
  }

  /**
   * The candidates of a rule on encrypted times are loaded a page at a time (review on #1884): a
   * full page of rows not yet due, all before the due one in id order, must not hide it.
   */
  @Test
  void aRuleOnEncryptedTimesShouldReachTheDueRowBehindAFullPageOfCandidates() {
    for (int i = 0; i < AppointmentRetentionPurger.CANDIDATE_PAGE; i++) {
      blocker(NOW.plus(days(1)));
    }
    blocker(NOW.minus(days(3650)));
    entityManager.flush();
    entityManager.clear();
    var due =
        entityManager
            .createQuery("SELECT b FROM CalendarBlocker b", CalendarBlocker.class)
            .getResultList()
            .stream()
            .filter(b -> b.getEndTime().isBefore(NOW))
            .findFirst()
            .orElseThrow();
    entityManager
        .createNativeQuery(
            "UPDATE calendar_blocker SET id = 'ffffffff-ffff-4fff-bfff-ffffffffffff' WHERE id = :id")
        .setParameter("id", due.getId().toString())
        .executeUpdate();
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    var real = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);

    assertThat(dry.counts()).containsEntry("calendar_blocker", 1L);
    assertThat(real.counts()).containsEntry("calendar_blocker", 1L);
  }

  /**
   * A reminder is queued when its occurrence is recorded, due a day before it starts: one queued
   * months ahead stays PENDING that long and must not count as stuck (review on #1883). A row whose
   * due time is twice the period past did get stuck and goes.
   */
  @Test
  void aReminderQueuedMonthsAheadShouldStayUntilItIsDue() {
    outbox(GroupAppointmentMailOutbox.Status.PENDING, NOW.minus(days(200)), NOW.plus(days(10)));
    outbox(GroupAppointmentMailOutbox.Status.PENDING, NOW.minus(days(200)), NOW.minus(days(61)));
    entityManager.flush();
    entityManager.clear();

    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);

    assertThat(result.counts()).containsEntry("group_appointment_mail_outbox", 1L);
    assertThat(
            entityManager
                .createQuery(
                    "SELECT e.dueAtUtc FROM GroupAppointmentMailOutbox e", LocalDateTime.class)
                .getResultList())
        .containsExactly(LocalDateTime.ofInstant(NOW.plus(days(10)), ZoneOffset.UTC));
  }

  /**
   * A one-off released over a blocker keeps the blocker's times. They go with the blocker when it
   * passes its period; the snapshot of a blocker that stays is kept (CodeRabbit on #1884).
   */
  @Test
  void theReleaseSnapshotOfADeletedBlockerShouldGoWithIt() {
    var expired = blocker(NOW.minus(days(31)));
    var kept = blocker(NOW.minus(days(29)));
    var once = new CalendarConsultationOnce();
    once.setConsultantId("consultant");
    once.setStartAt(NOW.minus(days(32)));
    once.setEndAt(NOW.minus(days(28)));
    once.setOverBlocker(true);
    once.getReleasedOver()
        .add(CalendarConsultationOnceBlocker.of(expired, BlockerFingerprint.withKey(new byte[32])));
    once.getReleasedOver()
        .add(CalendarConsultationOnceBlocker.of(kept, BlockerFingerprint.withKey(new byte[32])));
    entityManager.persist(once);
    entityManager.flush();
    entityManager.clear();

    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);

    assertThat(result.counts()).containsEntry("calendar_blocker", 1L);
    assertThat(
            entityManager
                .createNativeQuery("SELECT blocker_id FROM calendar_consultation_once_blocker")
                .getResultList())
        .extracting(Object::toString)
        .containsExactly(kept.getId().toString());
  }

  /**
   * A blocker deleted by hand leaves its snapshot behind, out of reach of the blocker rule. It goes
   * once its times are past the blocker period; a recent one and one whose blocker exists stay
   * (review on #1883).
   */
  @Test
  void theReleaseSnapshotOfABlockerDeletedByHandShouldGoAfterTheBlockerPeriod() {
    var oldGone = blocker(NOW.minus(days(31)));
    var recentGone = blocker(NOW.minus(days(29)));
    var stays = blocker(NOW.minus(days(29)));
    var once = new CalendarConsultationOnce();
    once.setConsultantId("consultant");
    once.setStartAt(NOW.minus(days(32)));
    once.setEndAt(NOW.minus(days(28)));
    once.setOverBlocker(true);
    var fingerprintedGone = blocker(NOW.minus(days(1)));
    once.getReleasedOver().add(CalendarConsultationOnceBlocker.of(oldGone, null));
    once.getReleasedOver().add(CalendarConsultationOnceBlocker.of(recentGone, null));
    once.getReleasedOver().add(CalendarConsultationOnceBlocker.of(stays, null));
    // with encryption on the snapshot keeps no times: without its blocker it goes at once
    once.getReleasedOver()
        .add(
            CalendarConsultationOnceBlocker.of(
                fingerprintedGone, BlockerFingerprint.withKey(new byte[32])));
    entityManager.persist(once);
    entityManager.flush();
    entityManager
        .createQuery("DELETE FROM CalendarBlocker e WHERE e.id IN (:ids)")
        .setParameter(
            "ids", List.of(oldGone.getId(), recentGone.getId(), fingerprintedGone.getId()))
        .executeUpdate();
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 1);
    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 1);
    entityManager.clear();

    assertThat(dry.counts()).isEqualTo(result.counts());
    assertThat(result.counts()).containsEntry(AppointmentRetentionPurger.ORPHANED_RELEASES, 2L);
    assertThat(
            entityManager
                .createNativeQuery("SELECT blocker_id FROM calendar_consultation_once_blocker")
                .getResultList())
        .extracting(Object::toString)
        .containsExactlyInAnyOrder(recentGone.getId().toString(), stays.getId().toString());
  }

  /**
   * One batch deletes only the rows it selected and locked: the stuck-row branch of the outbox rule
   * must not escape the id restriction and take the whole backlog at once (review on #1883).
   */
  @Test
  void oneBatchShouldDeleteOnlyTheRowsItSelected() {
    outbox(GroupAppointmentMailOutbox.Status.SENT, NOW.minus(days(31)));
    for (int i = 0; i < 3; i++) {
      outbox(GroupAppointmentMailOutbox.Status.PENDING, NOW.minus(days(61 + i)));
    }
    entityManager.flush();
    entityManager.clear();

    var outboxRule =
        purger.rules(NOW, AppointmentRetentionPeriods.defaults()).stream()
            .filter(rule -> rule.name().equals("group_appointment_mail_outbox"))
            .findFirst()
            .orElseThrow();

    assertThat(purger.deleteBatch(outboxRule, 1, null).deleted()).isEqualTo(1);
  }

  /**
   * An occurrence moved from long ago into next week and then cancelled has no effective start any
   * more, so it looks as old as its original date. Its cancellation mail is still to be sent and
   * needs the state; it stays until the mail is finished (review on #1883).
   */
  @Test
  void aMovedThenCancelledOccurrenceShouldStayWhileItsCancellationMailIsPending() {
    var state =
        GroupAppointmentOccurrenceState.builder()
            .seriesId(7L)
            .occurrenceIndex(3)
            .revision(2)
            .originalStartUtc(LocalDateTime.ofInstant(NOW.minus(days(200)), ZoneOffset.UTC))
            .timezone("Europe/Berlin")
            .status(GroupAppointmentOccurrenceState.Status.CANCELLED)
            .build();
    entityManager.persist(state);
    var nowUtc = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
    var mail =
        GroupAppointmentMailOutbox.builder()
            .seriesId(7L)
            .occurrenceIndex(3)
            .occurrenceRevision(2)
            .eventType(GroupAppointmentMailOutbox.EventType.CANCELLED)
            .recipientRole(GroupAppointmentMailOutbox.RecipientRole.PARTICIPANT)
            .recipientId(UUID.randomUUID().toString())
            .correlationId(UUID.randomUUID().toString())
            .scheduledStartUtc(nowUtc.plusDays(7))
            .timezone("Europe/Berlin")
            .dueAtUtc(nowUtc)
            .nextAttemptAtUtc(nowUtc)
            .failureCount(0)
            .status(GroupAppointmentMailOutbox.Status.PENDING)
            .createdAt(nowUtc)
            .build();
    entityManager.persist(mail);
    entityManager.flush();
    entityManager.clear();

    var held = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);

    assertThat(held.counts()).containsEntry("group_appointment_occurrence_state", 0L);
    assertThat(entityManager.find(GroupAppointmentOccurrenceState.class, state.getId()))
        .isNotNull();

    entityManager
        .find(GroupAppointmentMailOutbox.class, mail.getId())
        .setStatus(GroupAppointmentMailOutbox.Status.SENT);
    entityManager.flush();
    entityManager.clear();

    var sent = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);

    assertThat(sent.counts()).containsEntry("group_appointment_occurrence_state", 1L);
  }

  /**
   * A mail that keeps failing is deferred by at most an hour each time, so its next attempt never
   * falls behind the cutoff. Judged by when it was due, it goes once that is twice the period past,
   * and the occurrence state it kept goes in the same run (review on #1883).
   */
  @Test
  void aRepeatedlyDeferredLongPastDueMailShouldGoWithItsOccurrenceStateInOneRun() {
    var state =
        GroupAppointmentOccurrenceState.builder()
            .seriesId(8L)
            .occurrenceIndex(4)
            .revision(2)
            .originalStartUtc(LocalDateTime.ofInstant(NOW.minus(days(200)), ZoneOffset.UTC))
            .timezone("Europe/Berlin")
            .status(GroupAppointmentOccurrenceState.Status.CANCELLED)
            .build();
    entityManager.persist(state);
    var nowUtc = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
    var due = LocalDateTime.ofInstant(NOW.minus(days(61)), ZoneOffset.UTC);
    var deferred =
        GroupAppointmentMailOutbox.builder()
            .seriesId(8L)
            .occurrenceIndex(4)
            .occurrenceRevision(2)
            .eventType(GroupAppointmentMailOutbox.EventType.CANCELLED)
            .recipientRole(GroupAppointmentMailOutbox.RecipientRole.PARTICIPANT)
            .recipientId(UUID.randomUUID().toString())
            .correlationId(UUID.randomUUID().toString())
            .scheduledStartUtc(nowUtc.plusDays(30))
            .timezone("Europe/Berlin")
            .dueAtUtc(due)
            .nextAttemptAtUtc(nowUtc.plusHours(1))
            .failureCount(500)
            .status(GroupAppointmentMailOutbox.Status.PENDING)
            .createdAt(due)
            .build();
    entityManager.persist(deferred);
    entityManager.flush();
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);

    assertThat(dry.counts()).as("a dry run counts what the run deletes").isEqualTo(result.counts());

    assertThat(result.counts())
        .containsEntry("group_appointment_mail_outbox", 1L)
        .containsEntry("group_appointment_occurrence_state", 1L);
    assertThat(entityManager.find(GroupAppointmentMailOutbox.class, deferred.getId())).isNull();
    assertThat(entityManager.find(GroupAppointmentOccurrenceState.class, state.getId())).isNull();
  }

  /**
   * Retention does not wait for the statistics for ever (ADR-042, review on #1883): a row the
   * recorder has held back (say of a deleted tenant whose switch can never be read again) for
   * longer than the grace goes uncounted once past its period. The grace runs from the first
   * hold-back, so a row held back only just, or never, stays however old it is. A dry run counts
   * the same.
   */
  @Test
  void heldBackAppointmentsShouldGoOnceHeldLongerThanTheGraceAndPastTheirPeriod() {
    var session = entityManager.find(Session.class, 1L);
    var heldLong = appointment(session, NOW.minus(days(91)), Status.SCHEDULED, false, false);
    heldLong.setStatHeldSince(NOW.minus(days(8)));
    var cancelledHeldLong =
        appointment(session, NOW.minus(days(31)), Status.CANCELLED, false, false);
    cancelledHeldLong.setStatHeldSince(NOW.minus(days(8)));
    var heldJustNow = appointment(session, NOW.minus(days(400)), Status.SCHEDULED, false, false);
    heldJustNow.setStatHeldSince(NOW.minus(Duration.ofHours(1)));
    var neverHeld = appointment(session, NOW.minus(days(60)), Status.CANCELLED, false, false);
    var heldLongButRecent =
        appointment(session, NOW.minus(days(80)), Status.SCHEDULED, false, false);
    heldLongButRecent.setStatHeldSince(NOW.minus(days(30)));
    entityManager.flush();
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    entityManager.clear();

    assertThat(dry.counts()).isEqualTo(result.counts());
    assertThat(result.counts())
        .containsEntry("session_appointment.took_place.uncounted", 1L)
        .containsEntry("session_appointment.cancelled.uncounted", 1L)
        .containsEntry("session_appointment.took_place", 0L)
        .containsEntry("session_appointment.cancelled_or_declined", 0L);
    assertThat(result.uncounted()).isEqualTo(2);
    assertThat(result.heldForStatistics()).as("held just now, and never held").isEqualTo(2);
    assertThat(entityManager.find(SessionAppointment.class, heldLong.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, cancelledHeldLong.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, heldJustNow.getId())).isNotNull();
    assertThat(entityManager.find(SessionAppointment.class, neverHeld.getId())).isNotNull();
    assertThat(entityManager.find(SessionAppointment.class, heldLongButRecent.getId()))
        .as("not past its period")
        .isNotNull();
  }

  /**
   * A row the recorder never held back nor counted (say behind a page that fails every run) goes at
   * its period plus the grace plus the cap: 90 + 7 + 30 days after a meeting that took place, 30 +
   * 7 + 30 after a cancelled one; a day earlier it is kept (review on #1883).
   */
  @Test
  void neverMarkedUncountedAppointmentsShouldGoAtTheirPeriodPlusGracePlusCap() {
    var session = entityManager.find(Session.class, 1L);
    var pastCap = appointment(session, NOW.minus(days(128)), Status.SCHEDULED, false, false);
    var beforeCap = appointment(session, NOW.minus(days(126)), Status.SCHEDULED, false, false);
    var cancelledPastCap =
        appointment(session, NOW.minus(days(68)), Status.CANCELLED, false, false);
    var cancelledBeforeCap =
        appointment(session, NOW.minus(days(66)), Status.CANCELLED, false, false);
    entityManager.flush();
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    entityManager.clear();

    assertThat(dry.counts()).isEqualTo(result.counts());
    assertThat(result.counts())
        .containsEntry("session_appointment.took_place.uncounted", 1L)
        .containsEntry("session_appointment.cancelled.uncounted", 1L);
    assertThat(result.uncounted()).isEqualTo(2);
    assertThat(result.heldForStatistics()).isEqualTo(2);
    assertThat(entityManager.find(SessionAppointment.class, pastCap.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, cancelledPastCap.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, beforeCap.getId())).isNotNull();
    assertThat(entityManager.find(SessionAppointment.class, cancelledBeforeCap.getId()))
        .isNotNull();
  }

  /**
   * With the statistics switched off no recorder will ever count a row: the uncounted ones go at
   * their period, reported as uncounted, none held (review on #1883).
   */
  @Test
  void uncountedAppointmentsShouldGoAtTheirPeriodWhenTheStatisticsAreSwitchedOff() {
    var session = entityManager.find(Session.class, 1L);
    var tookPlace = appointment(session, NOW.minus(days(91)), Status.SCHEDULED, false, false);
    var cancelled = appointment(session, NOW.minus(days(31)), Status.CANCELLED, false, false);
    var recent = appointment(session, NOW.minus(days(89)), Status.SCHEDULED, false, false);
    entityManager.flush();
    entityManager.clear();
    ReflectionTestUtils.setField(purger, "statisticsEnabled", false);
    try {
      var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
      var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
      entityManager.clear();

      assertThat(dry.counts()).isEqualTo(result.counts());
      assertThat(result.counts())
          .containsEntry("session_appointment.took_place.uncounted", 1L)
          .containsEntry("session_appointment.cancelled.uncounted", 1L);
      assertThat(result.uncounted()).isEqualTo(2);
      assertThat(result.heldForStatistics()).isZero();
      assertThat(entityManager.find(SessionAppointment.class, tookPlace.getId())).isNull();
      assertThat(entityManager.find(SessionAppointment.class, cancelled.getId())).isNull();
      assertThat(entityManager.find(SessionAppointment.class, recent.getId())).isNotNull();
    } finally {
      ReflectionTestUtils.setField(purger, "statisticsEnabled", true);
    }
  }

  /**
   * The recorder never counts the appointments of a counsellor whose deletion has begun (the
   * deletion takes the counters): they go at their normal period, without any grace, and are not
   * reported as held for the statistics (review on #1883).
   */
  @Test
  void uncountedAppointmentsOfACounsellorBeingDeletedShouldGoAtTheNormalPeriod() {
    var session = entityManager.find(Session.class, 1L);
    session
        .getConsultant()
        .setDeleteDate(LocalDateTime.ofInstant(NOW.minus(days(200)), ZoneOffset.UTC));
    var old = appointment(session, NOW.minus(days(91)), Status.SCHEDULED, false, false);
    var cancelled = appointment(session, NOW.minus(days(31)), Status.CANCELLED, false, false);
    var recent = appointment(session, NOW.minus(days(80)), Status.SCHEDULED, false, false);
    entityManager.flush();
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    entityManager.clear();

    assertThat(dry.counts()).isEqualTo(result.counts());
    assertThat(result.counts())
        .containsEntry("session_appointment.took_place", 1L)
        .containsEntry("session_appointment.cancelled_or_declined", 1L)
        .containsEntry("session_appointment.took_place.uncounted", 0L);
    assertThat(result.heldForStatistics()).isZero();
    assertThat(entityManager.find(SessionAppointment.class, old.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, cancelled.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, recent.getId())).isNotNull();
  }

  /**
   * A batch whose rows the keep query keeps all is no reason to stop: the run pages past them by id
   * and still deletes the due rows behind them (review on #1883).
   */
  @Test
  void aBatchKeptWholeShouldNotEndTheRun() {
    var kept = cancelledOccurrence(9L, 1);
    var due = cancelledOccurrence(9L, 2);
    var nowUtc = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
    entityManager.persist(
        GroupAppointmentMailOutbox.builder()
            .seriesId(9L)
            .occurrenceIndex(1)
            .occurrenceRevision(2)
            .eventType(GroupAppointmentMailOutbox.EventType.CANCELLED)
            .recipientRole(GroupAppointmentMailOutbox.RecipientRole.PARTICIPANT)
            .recipientId(UUID.randomUUID().toString())
            .correlationId(UUID.randomUUID().toString())
            .scheduledStartUtc(nowUtc.plusDays(7))
            .timezone("Europe/Berlin")
            .dueAtUtc(nowUtc)
            .nextAttemptAtUtc(nowUtc)
            .failureCount(0)
            .status(GroupAppointmentMailOutbox.Status.PENDING)
            .createdAt(nowUtc)
            .build());
    entityManager.flush();
    entityManager.clear();
    var rule =
        purger.rules(NOW, AppointmentRetentionPeriods.defaults()).stream()
            .filter(r -> r.name().equals("group_appointment_occurrence_state"))
            .findFirst()
            .orElseThrow();
    // as if the snapshot had missed the mail: only the locking keep query sees it
    var staleSnapshot =
        new AppointmentRetentionPurger.Rule(
            rule.name(),
            rule.entity(),
            "COALESCE(e.effectiveStartUtc, e.originalStartUtc) < :cutoff",
            rule.parameters(),
            rule.keep());

    assertThat(purger.delete(staleSnapshot, 1)).isEqualTo(1);
    entityManager.clear();
    assertThat(entityManager.find(GroupAppointmentOccurrenceState.class, kept.getId())).isNotNull();
    assertThat(entityManager.find(GroupAppointmentOccurrenceState.class, due.getId())).isNull();
  }

  private GroupAppointmentOccurrenceState cancelledOccurrence(long series, int index) {
    var state =
        GroupAppointmentOccurrenceState.builder()
            .seriesId(series)
            .occurrenceIndex(index)
            .revision(2)
            .originalStartUtc(LocalDateTime.ofInstant(NOW.minus(days(200)), ZoneOffset.UTC))
            .timezone("Europe/Berlin")
            .status(GroupAppointmentOccurrenceState.Status.CANCELLED)
            .build();
    entityManager.persist(state);
    return state;
  }

  private void seed() {
    var session = entityManager.find(Session.class, 1L);
    // took place: 90 days after the end; only once counted in the statistics (#1880 cp 1)
    appointment(session, NOW.minus(days(91)), Status.SCHEDULED, true, false);
    appointment(session, NOW.minus(days(89)), Status.SCHEDULED, true, false);
    appointment(
        session,
        NOW.minus(days(93)),
        Status.SCHEDULED,
        false,
        false); // never held back, within the cap
    // cancelled or declined: 30 days after the end
    var cancelled = appointment(session, NOW.minus(days(31)), Status.CANCELLED, true, false);
    appointment(session, NOW.minus(days(31)), Status.DECLINED, false, false);
    appointment(session, NOW.minus(days(29)), Status.CANCELLED, true, false);
    // a pending auto-decline notice keeps the row up to 30 more days
    appointment(session, NOW.minus(days(45)), Status.DECLINED, false, true);
    // move proposals: with their appointment (cascade), or 30 days after the decision
    var kept = appointment(session, NOW.plus(days(5)), Status.SCHEDULED, false, false);
    proposal(cancelled, null);
    proposal(kept, NOW.minus(days(31)));
    proposal(kept, NOW.minus(days(29)));
    colleague(NOW.minus(days(91)));
    colleague(NOW.minus(days(89)));
    blocker(NOW.minus(days(31)));
    blocker(NOW.minus(days(29)));
    outbox(GroupAppointmentMailOutbox.Status.SENT, NOW.minus(days(31)));
    outbox(GroupAppointmentMailOutbox.Status.PENDING, NOW.minus(days(60)));
    // never reached a final status (crash while sending): goes after twice the period
    outbox(GroupAppointmentMailOutbox.Status.SENDING, NOW.minus(days(61)));
    occurrence(NOW.minus(days(91)));
    occurrence(NOW.minus(days(89)));
    entityManager.flush();
    entityManager.clear();
  }

  private long countAll() {
    long total = 0;
    for (var entity :
        new String[] {
          "SessionAppointment",
          "CalendarMoveProposal",
          "CalendarColleagueAppointment",
          "CalendarBlocker",
          "GroupAppointmentMailOutbox",
          "GroupAppointmentOccurrenceState"
        }) {
      total +=
          entityManager
              .createQuery("SELECT COUNT(e) FROM " + entity + " e", Long.class)
              .getSingleResult();
    }
    return total;
  }

  private long attendees() {
    return ((Number)
            entityManager
                .createNativeQuery("SELECT COUNT(*) FROM calendar_attendee")
                .getSingleResult())
        .longValue();
  }

  private static Duration days(long days) {
    return Duration.ofDays(days);
  }

  private SessionAppointment appointment(
      Session session, Instant end, Status status, boolean counted, boolean noticePending) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStartTime(end.minus(Duration.ofHours(1)));
    appointment.setEndTime(end);
    appointment.setStatus(status);
    appointment.setKind(Kind.VIDEO);
    appointment.setStatRecorded(counted);
    appointment.setAutoDeclined(noticePending);
    appointment.setNoticePending(noticePending);
    entityManager.persist(appointment);
    return appointment;
  }

  private void proposal(SessionAppointment appointment, Instant decidedAt) {
    var proposal = new CalendarMoveProposal();
    proposal.setAppointment(appointment);
    proposal.setProposerId("proposer");
    proposal.setApproverId("approver");
    proposal.setProposedStart(NOW);
    proposal.setProposedEnd(NOW.plus(Duration.ofHours(1)));
    proposal.setEntryStart(NOW);
    proposal.setEntryEnd(NOW.plus(Duration.ofHours(1)));
    proposal.setStatus(
        decidedAt == null
            ? CalendarMoveProposal.Status.OPEN
            : CalendarMoveProposal.Status.DECLINED);
    proposal.setCreatedAt(NOW.minus(days(100)));
    proposal.setDecidedAt(decidedAt);
    entityManager.persist(proposal);
  }

  private void colleague(Instant end) {
    var appointment = new CalendarColleagueAppointment();
    appointment.setOrganizerId("organizer");
    appointment.setInviteeId("invitee");
    appointment.setStartTime(end.minus(Duration.ofHours(1)));
    appointment.setEndTime(end);
    appointment.setKind(Kind.ONSITE);
    appointment.setStatus(CalendarColleagueAppointment.Status.values()[0]);
    appointment.setCreatedAt(end.minus(days(10)));
    appointment.getAttendees().put("attendee", CalendarColleagueAppointment.Status.values()[0]);
    entityManager.persist(appointment);
  }

  private CalendarBlocker blocker(Instant end) {
    var blocker = new CalendarBlocker();
    blocker.setConsultantId("consultant");
    blocker.setStartTime(end.minus(Duration.ofHours(1)));
    blocker.setEndTime(end);
    blocker.setNote("private note");
    blocker.setSource(CalendarBlocker.Source.ORISO);
    blocker.setCreateDate(end.minus(days(10)));
    entityManager.persist(blocker);
    return blocker;
  }

  private void outbox(GroupAppointmentMailOutbox.Status status, Instant sentAt) {
    outbox(status, sentAt, sentAt);
  }

  private void outbox(GroupAppointmentMailOutbox.Status status, Instant sentAt, Instant due) {
    var at = LocalDateTime.ofInstant(sentAt, ZoneOffset.UTC);
    var dueAt = LocalDateTime.ofInstant(due, ZoneOffset.UTC);
    entityManager.persist(
        GroupAppointmentMailOutbox.builder()
            .seriesId(1L)
            .occurrenceIndex(0)
            .occurrenceRevision(0)
            .eventType(GroupAppointmentMailOutbox.EventType.REMINDER)
            .recipientRole(GroupAppointmentMailOutbox.RecipientRole.PARTICIPANT)
            .recipientId(UUID.randomUUID().toString())
            .correlationId(UUID.randomUUID().toString())
            .timezone("Europe/Berlin")
            .dueAtUtc(dueAt)
            .nextAttemptAtUtc(dueAt)
            .failureCount(0)
            .status(status)
            .createdAt(at)
            .sentAt(status == GroupAppointmentMailOutbox.Status.SENT ? at : null)
            .build());
  }

  private void occurrence(Instant start) {
    entityManager.persist(
        GroupAppointmentOccurrenceState.builder()
            .seriesId(1L)
            .occurrenceIndex((int) (start.getEpochSecond() % 1000))
            .revision(0)
            .originalStartUtc(LocalDateTime.ofInstant(start, ZoneOffset.UTC))
            .timezone("Europe/Berlin")
            .status(GroupAppointmentOccurrenceState.Status.ACTIVE)
            .build());
  }
}
