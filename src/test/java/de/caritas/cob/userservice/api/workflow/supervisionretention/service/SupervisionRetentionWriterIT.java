package de.caritas.cob.userservice.api.workflow.supervisionretention.service;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes the supervision retention queries against the H2 testing schema (#1117). The selection
 * decides which side rooms and notes are wiped, so only a real execution proves the right rows go.
 * Uses the seeded sessions 1 and 2 (both in progress) and their counsellors.
 */
@DataJpaTest
@Import(SupervisionRetentionWriter.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
// The writer opens a REQUIRES_NEW transaction, which cannot see rows an uncommitted test
// transaction inserted. Run without a test transaction and clean up by hand instead.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SupervisionRetentionWriterIT {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 10, 12, 0);
  private static final LocalDateTime CUTOFF = NOW.minusDays(90);
  private static final String SUPERVISOR = "473f7c4b-f011-4fc2-847c-ceb636a5b399";
  private static final String OWNER = "75abe824-fb42-476d-a52a-66660113bdcc";

  @Autowired private SessionSupervisorRepository supervisors;
  @Autowired private SessionRepository sessions;
  @Autowired private ConsultantRepository consultants;
  @Autowired private SupervisionRetentionWriter underTest;

  private final List<Long> created = new ArrayList<>();

  @AfterEach
  void cleanUp() {
    supervisors.deleteAllById(created);
    setStatus(1L, SessionStatus.IN_PROGRESS);
    setStatus(2L, SessionStatus.IN_PROGRESS);
  }

  @Test
  void deleteRows_runsInItsOwnTransaction_regardlessOfTheCaller() throws NoSuchMethodException {
    for (var method :
        List.of(
            SupervisionRetentionWriter.class.getMethod("deleteRows", java.util.Collection.class),
            SupervisionRetentionWriter.class.getMethod("recordSessionEnds", LocalDateTime.class))) {
      assertThat(method.getAnnotation(Transactional.class).propagation())
          .isEqualTo(Propagation.REQUIRES_NEW);
    }
  }

  @Test
  void recordSessionEnds_stampsRowsOfEndedSessionsOnce_andClearsThemWhenTheCaseReopens() {
    SessionSupervisor onArchived = save(2L, true, null, null);
    SessionSupervisor onRunning = save(1L, true, null, null);
    setStatus(2L, SessionStatus.IN_ARCHIVE);

    underTest.recordSessionEnds(NOW);
    underTest.recordSessionEnds(NOW.plusDays(3));

    assertThat(reload(onArchived).getSessionEndSeenDate()).isEqualTo(NOW);
    assertThat(reload(onRunning).getSessionEndSeenDate()).isNull();

    setStatus(2L, SessionStatus.IN_PROGRESS);
    underTest.recordSessionEnds(NOW.plusDays(4));

    assertThat(reload(onArchived).getSessionEndSeenDate()).isNull();
  }

  @Test
  void clearSessionEndSeenOf_restartsThePeriodOfOneSession() {
    SessionSupervisor stamped = save(2L, true, null, NOW);

    supervisors.clearSessionEndSeenOf(2L);

    assertThat(reload(stamped).getSessionEndSeenDate()).isNull();
  }

  @Test
  void recordSessionEnds_treatsRejectedAsEnded() {
    SessionSupervisor onRejected = save(2L, true, null, null);
    setStatus(2L, SessionStatus.REJECTED);

    underTest.recordSessionEnds(NOW);

    assertThat(reload(onRejected).getSessionEndSeenDate()).isEqualTo(NOW);
  }

  @Test
  void recordSessionEnds_treatsDoneAsEnded() {
    SessionSupervisor onDone = save(2L, true, null, null);
    setStatus(2L, SessionStatus.DONE);

    underTest.recordSessionEnds(NOW);

    assertThat(reload(onDone).getSessionEndSeenDate()).isEqualTo(NOW);
  }

  @Test
  void findCaseEndedBefore_selectsRemovedOrEndedRowsPastTheCutoff_inIdOrder() {
    SessionSupervisor removedLongAgo = save(1L, false, NOW.minusDays(120), null);
    save(1L, false, NOW.minusDays(10), null);
    save(1L, true, null, null);
    SessionSupervisor endedLongAgo = save(2L, true, null, NOW.minusDays(91));
    save(2L, true, null, NOW.minusDays(89));

    var expired = supervisors.findCaseEndedBefore(CUTOFF, 0L, PageRequest.of(0, 50));

    assertThat(expired)
        .extracting(SessionSupervisor::getId)
        .containsExactly(removedLongAgo.getId(), endedLongAgo.getId());
    assertThat(
            supervisors.findCaseEndedBefore(CUTOFF, removedLongAgo.getId(), PageRequest.of(0, 50)))
        .extracting(SessionSupervisor::getId)
        .containsExactly(endedLongAgo.getId());
  }

  /** An active row is not ended by a stray removal date; only its case end counts. */
  @Test
  void findCaseEndedBefore_ignoresTheRemovalDateOfAnActiveRow() {
    save(1L, true, NOW.minusDays(120), null);

    assertThat(supervisors.findCaseEndedBefore(CUTOFF, 0L, PageRequest.of(0, 50))).isEmpty();
  }

  @Test
  void findAllByMatrixRoomId_andDeleteRows_removeEveryRowOfTheRoom() {
    SessionSupervisor a = save(1L, false, NOW.minusDays(120), null);
    SessionSupervisor b = save(1L, true, null, null);

    assertThat(supervisors.findAllByMatrixRoomId("!side-1117:matrix.example"))
        .extracting(SessionSupervisor::getId)
        .containsExactlyInAnyOrder(a.getId(), b.getId());

    underTest.deleteRows(List.of(a.getId(), b.getId()));

    assertThat(supervisors.findAllById(List.of(a.getId(), b.getId()))).isEmpty();
  }

  private SessionSupervisor save(
      Long sessionId, boolean active, LocalDateTime removedDate, LocalDateTime sessionEndSeenDate) {
    SessionSupervisor saved =
        supervisors.save(
            SessionSupervisor.builder()
                .session(sessions.findById(sessionId).orElseThrow())
                .supervisorConsultant(consultants.findById(SUPERVISOR).orElseThrow())
                .addedByConsultant(consultants.findById(OWNER).orElseThrow())
                .addedDate(NOW.minusDays(300))
                .isActive(active)
                .removedDate(removedDate)
                .sessionEndSeenDate(sessionEndSeenDate)
                .matrixRoomId("!side-1117:matrix.example")
                .notes("free text")
                .build());
    created.add(saved.getId());
    return saved;
  }

  private SessionSupervisor reload(SessionSupervisor row) {
    return supervisors.findById(row.getId()).orElseThrow();
  }

  private void setStatus(Long sessionId, SessionStatus status) {
    Session session = sessions.findById(sessionId).orElseThrow();
    session.setStatus(status);
    sessions.save(session);
  }
}
