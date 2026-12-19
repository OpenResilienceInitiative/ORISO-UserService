package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.test.context.TestPropertySource;

/**
 * #1627 (CodeRabbit 4891567423): the counsellor-row locks that keep a call guest admission and the
 * admitter's account deletion apart, on the test schema.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
class ConsultantCallAdmissionLockIT {

  @Autowired private ConsultantRepository consultants;
  @Autowired private EntityManager entityManager;

  private String id;

  @BeforeEach
  void pickAnActiveSeededCounsellor() {
    id =
        StreamSupport.stream(consultants.findAll().spliterator(), false)
            .filter(value -> value.getDeleteDate() == null)
            .map(Consultant::getId)
            .findFirst()
            .orElseThrow();
  }

  @Test
  void anActiveCounsellorMayStillAdmit() {
    assertThat(consultants.lockActiveCallAdmitter(id)).contains(id);
  }

  @Test
  void aCounsellorMarkedForDeletionMayNoLongerAdmit() {
    // Loaded first, as the admission does: the managed entity still reads "not marked". The rule
    // is evaluated in the database, so the stale entity does not answer it. (The locking read
    // against a newer committed mark is covered on MariaDB: ConsultantCallAdmissionLockMariaDbIT.)
    var loaded = consultants.findById(id).orElseThrow();
    assertThat(loaded.getDeleteDate()).isNull();
    entityManager
        .createNativeQuery("update consultant set delete_date = :now where consultant_id = :id")
        .setParameter("now", LocalDateTime.now())
        .setParameter("id", id)
        .executeUpdate();

    assertThat(consultants.lockActiveCallAdmitter(id)).isEmpty();
    assertThat(consultants.lockConsultant(id)).as("the deletion still locks").contains(id);
  }

  @Test
  void aCounsellorWhoseHardDeletionRunsMayNoLongerAdmit() {
    for (var state :
        new DeletionLifecycleState[] {
          DeletionLifecycleState.HARD_DELETE_IN_PROGRESS,
          DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE,
          DeletionLifecycleState.HARD_DELETED
        }) {
      entityManager
          .createNativeQuery(
              "update consultant set deletion_lifecycle_state = :state where consultant_id = :id")
          .setParameter("state", state.name())
          .setParameter("id", id)
          .executeUpdate();
      entityManager.clear();

      assertThat(consultants.lockActiveCallAdmitter(id)).as(state.name()).isEmpty();
    }
  }

  @Test
  void aDeletedCounsellorRowAdmitsNobodyAndHoldsUpNoDeletion() {
    assertThat(consultants.lockActiveCallAdmitter("no-such-counsellor")).isEmpty();
    assertThat(consultants.lockConsultant("no-such-counsellor")).isEmpty();
  }
}
