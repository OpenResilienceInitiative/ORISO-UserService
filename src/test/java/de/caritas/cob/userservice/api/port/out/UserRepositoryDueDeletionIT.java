package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** ORISO-Frontend#2974: which advice seekers the minute run may pick up. */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(JpaAuditingConfiguration.class)
class UserRepositoryDueDeletionIT {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 23, 12, 0);

  @Autowired private UserRepository userRepository;
  @Autowired private EntityManager entityManager;

  @Test
  void findIdsWithElapsedReadWindow_Should_returnOnlyDueAccounts_oldestWindowFirst() {
    var justDue = marked(DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW, null);
    var longDue = marked(DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW.minusDays(1), null);
    var pauseOver =
        marked(DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW.minusHours(1), NOW.minusMinutes(1));
    var windowOpen = marked(DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW.plusSeconds(1), null);
    var paused =
        marked(DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW.minusDays(1), NOW.plusMonths(1));
    var failedBefore =
        marked(DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE, NOW.minusDays(1), null);
    var beingDeleted =
        marked(DeletionLifecycleState.HARD_DELETE_IN_PROGRESS, NOW.minusDays(1), null);
    var notMarked = user(DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW.minusDays(1), null, null);
    entityManager.flush();

    var due =
        userRepository.findIdsWithElapsedReadWindow(
            DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW);

    assertThat(due)
        .containsSubsequence(longDue, pauseOver, justDue)
        .doesNotContain(windowOpen, paused, failedBefore, beingDeleted, notMarked);
  }

  private String marked(
      DeletionLifecycleState state, LocalDateTime readOnlyUntil, LocalDateTime pausedUntil) {
    return user(state, readOnlyUntil, pausedUntil, NOW.minusDays(2));
  }

  private String user(
      DeletionLifecycleState state,
      LocalDateTime readOnlyUntil,
      LocalDateTime pausedUntil,
      LocalDateTime deleteDate) {
    var user = new User();
    user.setUserId(UUID.randomUUID().toString());
    user.setUsername("enc." + user.getUserId());
    user.setEmail(user.getUserId() + "@example.org");
    user.setTenantId(990_202L);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    user.setDeleteDate(deleteDate);
    user.setDeletionLifecycleState(state);
    user.setDeletionReadOnlyUntil(readOnlyUntil);
    user.setDeletionPausedUntil(pausedUntil);
    entityManager.persist(user);
    return user.getUserId();
  }
}
