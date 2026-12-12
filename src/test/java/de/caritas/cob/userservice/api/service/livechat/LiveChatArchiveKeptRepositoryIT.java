package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * #2856: the native queries behind the marks of chats archived before the deploy. They read the
 * session table without the tenant filter, so they run against the real schema here.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import(JpaAuditingConfiguration.class)
class LiveChatArchiveKeptRepositoryIT {

  @Autowired private LiveChatArchiveKeptRepository marks;
  @Autowired private EntityManager entityManager;

  @Test
  void aMarkCountsOnlyWhileItsChatIsArchived_AndIsForgottenOnceItLeft() {
    List<?> ids =
        entityManager
            .createNativeQuery("SELECT id FROM session WHERE user_id IS NOT NULL ORDER BY id")
            .setMaxResults(2)
            .getResultList();
    assertThat(ids).hasSize(2);
    var archived = ((Number) ids.get(0)).longValue();
    var ended = ((Number) ids.get(1)).longValue();
    setStatus(archived, 4);
    setStatus(ended, 3);
    marks.save(new LiveChatArchiveKept(archived, "guest-archived"));
    marks.save(new LiveChatArchiveKept(ended, "guest-ended"));
    entityManager.flush();

    assertThat(marks.findUserIdsStillArchivedIn(Set.of("guest-archived", "guest-ended", "other")))
        .containsExactly("guest-archived");

    assertThat(marks.deleteMarksNoLongerArchived()).isEqualTo(1);
    entityManager.clear();
    assertThat(marks.findAllSessionIds()).containsExactly(archived);
  }

  private void setStatus(long sessionId, int status) {
    entityManager
        .createNativeQuery("UPDATE session SET status = :status WHERE id = :id")
        .setParameter("status", status)
        .setParameter("id", sessionId)
        .executeUpdate();
  }
}
