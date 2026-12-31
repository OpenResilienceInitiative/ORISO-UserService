package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

/**
 * #1850: a direct room whose department fan-out was not checked against roster departures stays due
 * until the check has run, and only such rooms are selected.
 */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(JpaAuditingConfiguration.class)
class SessionRepositoryDirectRoomFanOutIT {

  private static final long TENANT = 990_185L;
  private static final long AGENCY = 990_1850L;
  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 10, 12, 0);

  @Autowired private SessionRepository sessionRepository;
  @Autowired private EntityManager entityManager;

  @Test
  void selectsOnlyDueUncheckedRoomsOldestFirst() {
    var later = room("!later:x", NOW.minusSeconds(1));
    var older = room("!older:x", NOW.minusMinutes(5));
    room("!notYet:x", NOW.plusSeconds(1));
    room("!checked:x", null);
    room(null, NOW.minusMinutes(9));
    room(" ", NOW.minusMinutes(9));
    entityManager.flush();

    var due = sessionRepository.findDirectRoomFanOutsDue(NOW, PageRequest.of(0, 8));

    assertThat(due).containsExactly(older.getId(), later.getId());
  }

  /** A marker due exactly now is due; equal due times come in id order, page by page. */
  @Test
  void selectsARoomDueExactlyNowAndPagesEqualDueTimesInIdOrder() {
    var first = room("!first:x", NOW);
    var second = room("!second:x", NOW);
    var third = room("!third:x", NOW);
    entityManager.flush();

    assertThat(sessionRepository.findDirectRoomFanOutsDue(NOW, PageRequest.of(0, 2)))
        .containsExactly(first.getId(), second.getId());
    assertThat(sessionRepository.findDirectRoomFanOutsDue(NOW, PageRequest.of(1, 2)))
        .containsExactly(third.getId());
  }

  @Test
  void markingReconciledClearsOnlyTheCheckedRoom() {
    var session = room("!checked:x", NOW);
    entityManager.flush();

    assertThat(
            sessionRepository.markDirectRoomFanOutReconciled(session.getId(), "!other:x", AGENCY))
        .isZero();
    assertThat(
            sessionRepository.markDirectRoomFanOutReconciled(session.getId(), "!checked:x", AGENCY))
        .isOne();
    entityManager.clear();

    assertThat(dueAt(session)).isNull();
    assertThat(sessionRepository.findDirectRoomFanOutsDue(NOW, PageRequest.of(0, 8))).isEmpty();
  }

  /**
   * #1850 review: the sweep reads the members before its transaction. If a failed in-request check
   * restored the marker after that read, the sweep's check is stale and must leave the marker due.
   */
  @Test
  void completingASweptCheckLeavesAMarkerRestoredAfterTheSweepReadIt() {
    var session = room("!checked:x", NOW);
    entityManager.flush();
    var seen = generation(session);
    sessionRepository.restoreDirectRoomFanOutReconcile(
        session.getId(), "!checked:x", NOW.plusMinutes(1));

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", AGENCY, seen))
        .isZero();
    entityManager.clear();

    assertThat(dueAt(session)).isEqualTo(NOW.plusMinutes(1));
  }

  /**
   * #1850 review (CodeRabbit): the due time has whole seconds. A sweep that outlived its lease read
   * the marker after another sweep deferred it; a failed in-request check then restored it to the
   * same second. The stale sweep's roster predates the restore, so the marker must stay due.
   */
  @Test
  void aStaleSweepLeavesAMarkerDeferredAndRestoredInTheSameSecondDue() {
    var session = room("!checked:x", NOW);
    entityManager.flush();
    var sameSecond = NOW.plusMinutes(1);
    sessionRepository.deferDirectRoomFanOutReconcile(session.getId(), sameSecond);
    entityManager.clear();
    var seenByStaleSweep = sessionRepository.findById(session.getId()).orElseThrow();
    entityManager.clear();
    sessionRepository.restoreDirectRoomFanOutReconcile(session.getId(), "!checked:x", sameSecond);

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(),
                "!checked:x",
                AGENCY,
                seenByStaleSweep.getDepartmentFanOutGeneration()))
        .isZero();
    entityManager.clear();

    assertThat(dueAt(session)).isEqualTo(sameSecond);
  }

  @Test
  void completingASweptCheckClearsTheMarkerTheSweepSaw() {
    var session = room("!checked:x", NOW);
    entityManager.flush();

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", AGENCY, 0L))
        .isOne();
    entityManager.clear();

    assertThat(dueAt(session)).isNull();
  }

  /**
   * #1850 review: the sweep's completion keeps its room and agency guards. A wrong room, another
   * agency, or a null on only one side leaves the marker due.
   */
  @Test
  void completingASweptCheckLeavesTheMarkerOfAnotherRoomOrAgencyDue() {
    var session = room("!checked:x", NOW);
    var withoutAgency = room("!other:x", NOW);
    withoutAgency.setAgencyId(null);
    entityManager.flush();

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!wrong:x", AGENCY, 0L))
        .isZero();
    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", AGENCY + 1, 0L))
        .isZero();
    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", null, 0L))
        .isZero();
    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                withoutAgency.getId(), "!other:x", AGENCY, 0L))
        .isZero();
    entityManager.clear();

    assertThat(dueAt(session)).isEqualTo(NOW);
    assertThat(dueAt(withoutAgency)).isEqualTo(NOW);
  }

  /** #1850 review: a due room without an agency is checked with an empty roster and completed. */
  @Test
  void completingASweptCheckClearsTheMarkerOfARoomWithoutAnAgency() {
    var session = room("!checked:x", NOW);
    session.setAgencyId(null);
    entityManager.flush();

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", null, 0L))
        .isOne();
    entityManager.clear();

    assertThat(dueAt(session)).isNull();
  }

  /**
   * #1850 review: the sweep checked the roster against the agency it read before the lock. If the
   * case moved to another agency meanwhile, that check says nothing about the new agency's
   * departures, so the marker stays due.
   */
  @Test
  void markingReconciledLeavesTheCheckDueWhenTheCaseMovedToAnotherAgency() {
    var session = room("!checked:x", NOW);
    entityManager.flush();

    assertThat(
            sessionRepository.markDirectRoomFanOutReconciled(
                session.getId(), "!checked:x", AGENCY + 1))
        .isZero();
    entityManager.clear();

    assertThat(dueAt(session)).isEqualTo(NOW);
  }

  /**
   * #1850 review C: a failed in-request check restores the marker even when the sweep has cleared
   * it meanwhile, so the sweep repeats the check. Only for the room the check was about.
   */
  @Test
  void restoringRevivesTheCheckOfTheSameRoomEvenAfterItWasCleared() {
    var checked = room("!checked:x", null);
    var newer = room("!newer:x", null);
    entityManager.flush();

    assertThat(
            sessionRepository.restoreDirectRoomFanOutReconcile(
                checked.getId(), "!checked:x", NOW.plusMinutes(1)))
        .isOne();
    assertThat(
            sessionRepository.restoreDirectRoomFanOutReconcile(
                newer.getId(), "!older:x", NOW.plusMinutes(1)))
        .isZero();
    entityManager.clear();

    assertThat(dueAt(checked)).isEqualTo(NOW.plusMinutes(1));
    assertThat(dueAt(newer)).isNull();
  }

  /** #1850: every write of the check moves its generation, so no sweep read survives one. */
  @Test
  void everyWriteOfTheCheckMovesItsGeneration() {
    var session = room("!checked:x", NOW);
    session.setDepartmentFanOutRequestPendingUntil(NOW.plusMinutes(15));
    entityManager.flush();
    var generations = new java.util.ArrayList<Long>();
    generations.add(generation(session));

    sessionRepository.deferDirectRoomFanOutReconcile(session.getId(), NOW.plusMinutes(1));
    generations.add(generation(session));
    sessionRepository.restoreDirectRoomFanOutReconcile(
        session.getId(), "!checked:x", NOW.plusMinutes(1));
    generations.add(generation(session));
    sessionRepository.endDirectRoomFanOutRequest(session.getId(), "!checked:x");
    generations.add(generation(session));
    sessionRepository.completeSweptDirectRoomFanOutCheck(
        session.getId(), "!checked:x", AGENCY, generations.get(3));
    generations.add(generation(session));
    sessionRepository.restoreDirectRoomFanOutReconcile(
        session.getId(), "!checked:x", NOW.plusMinutes(2));
    generations.add(generation(session));
    sessionRepository.markDirectRoomFanOutReconciled(session.getId(), "!checked:x", AGENCY);
    generations.add(generation(session));

    assertThat(generations).containsExactly(0L, 1L, 2L, 3L, 4L, 5L, 6L);
    assertThat(dueAt(session)).isNull();
  }

  /**
   * #1850: a successful in-request check ends the request's pending fan-out with the check. A
   * failed one restores the check but leaves the fan-out pending, so the sweep still cannot
   * complete the check before the request's joins are certainly over.
   */
  @Test
  void onlyTheSuccessfulInRequestCheckEndsThePendingFanOut() {
    var checked = room("!checked:x", NOW);
    var failed = room("!failed:x", NOW);
    checked.setDepartmentFanOutRequestPendingUntil(NOW.plusMinutes(15));
    failed.setDepartmentFanOutRequestPendingUntil(NOW.plusMinutes(15));
    entityManager.flush();

    sessionRepository.markDirectRoomFanOutReconciled(checked.getId(), "!checked:x", AGENCY);
    sessionRepository.restoreDirectRoomFanOutReconcile(
        failed.getId(), "!failed:x", NOW.plusMinutes(1));
    sessionRepository.deferDirectRoomFanOutReconcile(failed.getId(), NOW.plusMinutes(2));
    sessionRepository.completeSweptDirectRoomFanOutCheck(
        failed.getId(), "!failed:x", AGENCY, generation(failed));
    entityManager.clear();

    assertThat(pendingUntil(checked)).isNull();
    assertThat(pendingUntil(failed)).isEqualTo(NOW.plusMinutes(15));
  }

  /** #1850: a request that contacted no one ends its pending fan-out, for its own room only. */
  @Test
  void endingTheRequestFanOutClearsOnlyThePendingStateOfItsRoom() {
    var session = room("!checked:x", NOW);
    session.setDepartmentFanOutRequestPendingUntil(NOW.plusMinutes(15));
    entityManager.flush();

    assertThat(sessionRepository.endDirectRoomFanOutRequest(session.getId(), "!other:x")).isZero();
    assertThat(sessionRepository.endDirectRoomFanOutRequest(session.getId(), "!checked:x")).isOne();
    entityManager.clear();

    assertThat(pendingUntil(session)).isNull();
    assertThat(dueAt(session)).isEqualTo(NOW);
  }

  @Test
  void deferringMovesAPendingCheckButNeverRevivesACompletedOne() {
    var pending = room("!pending:x", NOW);
    var checked = room("!checked:x", null);
    entityManager.flush();

    sessionRepository.deferDirectRoomFanOutReconcile(pending.getId(), NOW.plusMinutes(1));
    sessionRepository.deferDirectRoomFanOutReconcile(checked.getId(), NOW.plusMinutes(1));
    entityManager.clear();

    assertThat(dueAt(pending)).isEqualTo(NOW.plusMinutes(1));
    assertThat(dueAt(checked)).isNull();
  }

  private long generation(Session session) {
    entityManager.clear();
    return sessionRepository
        .findById(session.getId())
        .orElseThrow()
        .getDepartmentFanOutGeneration();
  }

  private LocalDateTime pendingUntil(Session session) {
    return sessionRepository
        .findById(session.getId())
        .orElseThrow()
        .getDepartmentFanOutRequestPendingUntil();
  }

  private LocalDateTime dueAt(Session session) {
    return sessionRepository
        .findById(session.getId())
        .orElseThrow()
        .getDepartmentFanOutReconcileDueAt();
  }

  private Session room(String roomId, LocalDateTime dueAt) {
    var user = new User();
    user.setUserId(UUID.randomUUID().toString());
    user.setUsername("fanout." + user.getUserId());
    user.setEmail(user.getUserId() + "@example.org");
    user.setTenantId(TENANT);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    entityManager.persist(user);
    var session = new Session();
    session.setUser(user);
    session.setPostcode("12345");
    session.setAgencyId(AGENCY);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setTenantId(TENANT);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(true);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setMatrixRoomId(roomId);
    session.setDepartmentFanOutReconcileDueAt(dueAt);
    entityManager.persist(session);
    return session;
  }
}
