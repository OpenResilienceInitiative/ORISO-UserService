package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(JpaAuditingConfiguration.class)
class SessionSupervisorReturnsIT {
  @Autowired jakarta.persistence.EntityManager em;
  @Autowired SessionRepository sessions;
  @Autowired ConsultantRepository consultants;
  @Autowired SessionSupervisorRepository supervisors;

  @Test
  void pendingReturnSessionsAndStandInsLoadInOneRead() {
    var people = consultants.findAll().iterator();
    var original = people.next();
    var standIn = people.next();
    var owner = people.next();
    var cases = sessions.findAll().iterator();
    for (int i = 0; i < 2; i++) {
      var builder =
          SessionSupervisor.builder()
              .session(cases.next())
              .addedByConsultant(owner)
              .addedDate(LocalDateTime.now());
      var previous =
          supervisors.save(builder.supervisorConsultant(original).isActive(false).build());
      supervisors.save(
          builder
              .supervisorConsultant(standIn)
              .isActive(true)
              .temporary(true)
              .replacesSessionSupervisorId(previous.getId())
              .build());
    }
    em.flush();
    em.clear();
    var statistics =
        em.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
    var enabled = statistics.isStatisticsEnabled();
    statistics.setStatisticsEnabled(true);
    try {
      long before = statistics.getPrepareStatementCount();
      var list = supervisors.pendingReturns(original.getId());
      assertThat(list)
          .hasSize(2)
          .allSatisfy(
              row -> {
                assertThat(row.getSession().getStatus()).isNotNull();
                assertThat(row.getSupervisorConsultant().getUsername()).isNotNull();
              });
      assertThat(statistics.getPrepareStatementCount() - before).isOne();
    } finally {
      statistics.setStatisticsEnabled(enabled);
    }
  }

  @Test
  void onlyAnActiveTemporaryReplacementIsListedForItsOriginalSupervisor() {
    var session = sessions.findAll().iterator().next();
    var people = consultants.findAll().iterator();
    var original = people.next();
    var standIn = people.next();
    var builder =
        SessionSupervisor.builder()
            .session(session)
            .addedByConsultant(people.next())
            .addedDate(LocalDateTime.now());
    var old = supervisors.save(builder.supervisorConsultant(original).isActive(false).build());
    var cover =
        supervisors.save(
            builder
                .supervisorConsultant(standIn)
                .isActive(true)
                .temporary(true)
                .replacesSessionSupervisorId(old.getId())
                .build());
    assertThat(supervisors.pendingReturns(original.getId())).contains(cover);
    assertThat(supervisors.pendingReturns(standIn.getId())).doesNotContain(cover);
    old.setTemporary(true);
    assertThat(supervisors.pendingReturns(original.getId())).doesNotContain(cover);
    old.setTemporary(false);
    cover.setTemporary(false);
    assertThat(supervisors.pendingReturns(original.getId())).doesNotContain(cover);
    cover.setTemporary(true);
    cover.setIsActive(false);
    assertThat(supervisors.pendingReturns(original.getId())).doesNotContain(cover);
  }

  /**
   * Review of ORISO-UserService#2025: a queued room removal must not be dropped, nor the person let
   * back in, for a counsellor who was deleted at once. A deletion that can still be cancelled
   * changes nothing.
   */
  @Test
  void aCounsellorDeletedAtOnceNoLongerBelongsInTheRoomsOfTheCase() {
    var people = consultants.findAll().iterator();
    var owner = people.next();
    var supervisor = people.next();
    owner.setMatrixUserId("@owner-2025:matrix");
    supervisor.setMatrixUserId("@supervisor-2025:matrix");
    var session = sessions.findAll().iterator().next();
    session.setConsultant(owner);
    supervisors.save(
        SessionSupervisor.builder()
            .session(session)
            .supervisorConsultant(supervisor)
            .addedByConsultant(owner)
            .addedDate(LocalDateTime.now())
            .isActive(true)
            .build());
    owner.setDeleteDate(LocalDateTime.now());
    supervisor.setDeleteDate(LocalDateTime.now());

    assertThat(owns(session.getId())).isTrue();
    assertThat(supervises(session.getId())).isTrue();

    owner.setDeletionImmediate(true);
    supervisor.setDeletionImmediate(true);

    assertThat(owns(session.getId())).isFalse();
    assertThat(supervises(session.getId())).isFalse();
  }

  private boolean owns(Long sessionId) {
    em.flush();
    return sessions.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
        sessionId, "@owner-2025:matrix");
  }

  private boolean supervises(Long sessionId) {
    em.flush();
    return supervisors
        .existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserIdAndSupervisorConsultantDeletionImmediateFalse(
            sessionId, "@supervisor-2025:matrix");
  }
}
