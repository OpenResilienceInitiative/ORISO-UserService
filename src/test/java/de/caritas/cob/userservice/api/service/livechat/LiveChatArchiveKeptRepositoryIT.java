package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * #2856: the native queries behind the marks of chats archived before the deploy. They read the
 * session table without the tenant filter, so they run against the real schema here: H2 in the
 * normal run, MariaDB in the shared MariaDB contract (scripts/ci/mariadb-contract-tests.txt). The
 * test creates its own guest and chats and rolls back at the end.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import(JpaAuditingConfiguration.class)
class LiveChatArchiveKeptRepositoryIT {

  @Autowired private LiveChatArchiveKeptRepository marks;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private EntityManager entityManager;

  @DynamicPropertySource
  static void useMariaDbWhenProvided(DynamicPropertyRegistry registry) {
    var url = System.getenv("LIQUIBASE_IT_DB_URL");
    if (url == null || url.isBlank()) {
      return;
    }
    registry.add("spring.datasource.url", () -> url);
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    registry.add(
        "spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.MariaDBDialect");
    registry.add("spring.jpa.defer-datasource-initialization", () -> "false");
    registry.add("spring.sql.init.mode", () -> "never");
  }

  @Test
  void aMarkCountsOnlyWhileItsChatIsArchived_AndIsForgottenOnceItLeft() {
    var archivedGuest = guest();
    var endedGuest = guest();
    var archived = chat(archivedGuest, Session.SessionStatus.IN_ARCHIVE);
    var ended = chat(endedGuest, Session.SessionStatus.DONE);
    var archivedUnmarked = chat(guest(), Session.SessionStatus.IN_ARCHIVE);
    marks.save(new LiveChatArchiveKept(archived, archivedGuest));
    marks.save(new LiveChatArchiveKept(ended, endedGuest));
    entityManager.flush();

    assertThat(marks.findUserIdsStillArchivedIn(Set.of(archivedGuest, endedGuest, "other")))
        .containsExactly(archivedGuest);

    // Only the mark of the chat that left the archive goes; an archived chat without a mark is
    // no mark to delete.
    assertThat(marks.deleteMarksNoLongerArchived()).isEqualTo(1);
    entityManager.clear();
    assertThat(marks.findAllSessionIds()).contains(archived).doesNotContain(ended);
    assertThat(marks.existsById(archivedUnmarked)).isFalse();
  }

  private String guest() {
    var id = UUID.randomUUID().toString();
    var user = new User();
    user.setUserId(id);
    user.setUsername("enc." + id.substring(0, 20));
    user.setEmail(id + "@example.invalid");
    user.setTenantId(1L);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    user.setCreateDate(LocalDateTime.now());
    user.setUpdateDate(LocalDateTime.now());
    users.save(user);
    return id;
  }

  private Long chat(String userId, Session.SessionStatus status) {
    var session = new Session();
    session.setUser(users.findById(userId).orElseThrow());
    session.setPostcode("00000");
    session.setStatus(status);
    session.setTenantId(1L);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    // NOT NULL on MariaDB, unlike the H2 schema.
    session.setCreateDate(LocalDateTime.now());
    session.setUpdateDate(LocalDateTime.now());
    return sessions.save(session).getId();
  }
}
