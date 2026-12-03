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
  @Autowired SessionRepository sessions;
  @Autowired ConsultantRepository consultants;
  @Autowired SessionSupervisorRepository supervisors;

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
}
