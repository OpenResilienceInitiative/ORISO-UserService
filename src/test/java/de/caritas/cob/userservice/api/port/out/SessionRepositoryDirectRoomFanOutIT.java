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
    sessionRepository.restoreDirectRoomFanOutReconcile(
        session.getId(), "!checked:x", NOW.plusMinutes(1));

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", AGENCY, NOW))
        .isZero();
    entityManager.clear();

    assertThat(dueAt(session)).isEqualTo(NOW.plusMinutes(1));
  }

  @Test
  void completingASweptCheckClearsTheMarkerTheSweepSaw() {
    var session = room("!checked:x", NOW);
    entityManager.flush();

    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", AGENCY, NOW))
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
                session.getId(), "!wrong:x", AGENCY, NOW))
        .isZero();
    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", AGENCY + 1, NOW))
        .isZero();
    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                session.getId(), "!checked:x", null, NOW))
        .isZero();
    assertThat(
            sessionRepository.completeSweptDirectRoomFanOutCheck(
                withoutAgency.getId(), "!other:x", AGENCY, NOW))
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
                session.getId(), "!checked:x", null, NOW))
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
