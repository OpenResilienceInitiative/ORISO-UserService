package de.caritas.cob.userservice.api.admin.service.agency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdviceSeekerUnlinker.Kept;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdviceSeekerUnlinker.OnlyHere;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdviceSeekerUnlinker.Outcome;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Two Beratungsstellen deleted at the same time, each in its own committed transaction, deciding
 * about an advice seeker who belongs to both (ORISO-Admin#1524).
 */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(JpaAuditingConfiguration.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AgencyAdviceSeekerUnlinkerConcurrencyIT {

  private static final long TENANT = 990_103L;
  private static final CentreOwner OWNER = new CentreOwner(TENANT, true);
  private static final long AGENCY = 990_711L;
  private static final long OTHER_AGENCY = 990_712L;
  private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 24, 10, 0);

  /** H2 locally; the MariaDB contract job runs it against MariaDB too (shared class). */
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

  @Autowired private UserRepository userRepository;
  @Autowired private SessionRepository sessionRepository;
  @Autowired private UserAgencyRepository userAgencyRepository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private JdbcTemplate jdbc;

  private final List<String> created = new java.util.ArrayList<>();
  private final List<Long> createdSessions = new java.util.ArrayList<>();

  @AfterEach
  void cleanUp() {
    sessionRepository.deleteAllById(createdSessions);
    userAgencyRepository.deleteAll(userAgencyRepository.findByUserUserIdIn(created));
    userRepository.deleteAllById(created);
  }

  @Test
  void
      unlink_Should_letExactlyOneOfTwoConcurrentDeletionsFindTheAdviceSeekerOnlyThere_byMemberships()
          throws Exception {
    var userId = adviceSeeker();
    membership(userId, AGENCY);
    membership(userId, OTHER_AGENCY);

    var onlyThere = runConcurrently(userId);

    // The side that found them only there kept its membership: until their account is marked,
    // it is how the next call finds them again.
    assertThat(userAgencyRepository.findByUserUserIdIn(List.of(userId)))
        .extracting(UserAgency::getAgencyId)
        .containsExactly(onlyThere);
  }

  @Test
  void unlink_Should_letExactlyOneOfTwoConcurrentDeletionsFindTheAdviceSeekerOnlyThere_bySessions()
      throws Exception {
    var userId = adviceSeeker();
    var here = session(userId, AGENCY);
    var there = session(userId, OTHER_AGENCY);

    var onlyThere = runConcurrently(userId);

    // The kept side marked its session; the other side's session stays unmarked with the
    // account, which is marked next.
    var unmarked = onlyThere == AGENCY ? here : there;
    var marked = onlyThere == AGENCY ? there : here;
    assertThat(sessionRepository.findById(unmarked).orElseThrow().getDeleteDate()).isNull();
    assertThat(sessionRepository.findById(marked).orElseThrow().getDeleteDate()).isEqualTo(NOW);
  }

  @Test
  void unlink_Should_findTheAdviceSeekerAgain_When_markingTheirAccountFailed() {
    var userId = adviceSeeker();
    membership(userId, AGENCY);
    membership(userId, OTHER_AGENCY);
    var unlinker = unlinker(new CountDownLatch(0));
    assertThat(unlinker.unlink(userId, OTHER_AGENCY, OWNER, NOW)).isInstanceOf(Kept.class);

    assertThat(unlinker.unlink(userId, AGENCY, OWNER, NOW)).isInstanceOf(OnlyHere.class);
    // Marking the account failed here, so nothing about the advice seeker changed. The next
    // call lists them again from the committed data and comes to the same decision.
    assertThat(userRepository.findActiveAdviceSeekerIdsLinkedToAgency(AGENCY)).contains(userId);
    assertThat(unlinker.unlink(userId, AGENCY, OWNER, NOW)).isInstanceOf(OnlyHere.class);
    assertThat(userAgencyRepository.findByUserUserIdIn(List.of(userId)))
        .extracting(UserAgency::getAgencyId)
        .containsExactly(AGENCY);
  }

  /** ORISO-Frontend#3066: also a group at another centre of the same Träger. */
  @Test
  void unlink_Should_keepTheAccount_When_thePersonIsInAGroupOfAnotherCentre() {
    var userId = adviceSeeker();
    var here = session(userId, AGENCY);
    var owner = UUID.randomUUID().toString();
    try {
      consultantRepository.save(counsellorOf(owner, TENANT));
      jdbc.update(
          "INSERT INTO chat (id, topic, initial_start_date, start_date, duration, is_repetitive,"
              + " repeat_count, current_occurrence_index, timezone, modality, is_active,"
              + " members_only, appointment_room, guest_account_mode, conversation_type,"
              + " invite_token, consultant_id_owner, create_date, update_date)"
              + " VALUES (?, 'Group', ?, ?, 60, false, 1, 0, 'UTC', 'TEXT', false, false, false,"
              + " 'GUEST_CHOOSES', 'SELF_HELP', ?, ?, ?, ?)",
          AGENCY,
          NOW,
          NOW,
          "invite-token-" + AGENCY,
          owner,
          NOW,
          NOW);
      jdbc.update(
          "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)",
          AGENCY,
          AGENCY,
          OTHER_AGENCY);
      jdbc.update(
          "INSERT INTO user_chat (id, user_id, chat_id) VALUES (?, ?, ?)", AGENCY, userId, AGENCY);

      assertThat(unlinker(new CountDownLatch(0)).unlink(userId, AGENCY, OWNER, NOW))
          .isEqualTo(new Kept(1));
      assertThat(sessionRepository.findById(here).orElseThrow().getDeleteDate()).isEqualTo(NOW);
    } finally {
      jdbc.update("DELETE FROM user_chat WHERE id = ?", AGENCY);
      jdbc.update("DELETE FROM chat_agency WHERE id = ?", AGENCY);
      jdbc.update("DELETE FROM chat WHERE id = ?", AGENCY);
      consultantRepository.deleteById(owner);
    }
  }

  /** Both deletions decide at once; returns the agency that found the advice seeker only there. */
  private long runConcurrently(String userId) throws Exception {
    // Each side waits, after asking whether the advice seeker is linked elsewhere, until the
    // other side asked too. Under the row lock the other side cannot ask before this one
    // committed, so the wait times out; without it both would see the other's link.
    var bothAsked = new CountDownLatch(2);
    var here = unlinker(bothAsked);
    var there = unlinker(bothAsked);

    Outcome atHere;
    Outcome atThere;
    try (var workers = Executors.newFixedThreadPool(2)) {
      var a = workers.submit(() -> here.unlink(userId, AGENCY, OWNER, NOW));
      var b = workers.submit(() -> there.unlink(userId, OTHER_AGENCY, OWNER, NOW));
      atHere = a.get(20, TimeUnit.SECONDS);
      atThere = b.get(20, TimeUnit.SECONDS);
    }

    assertThat(List.of(atHere, atThere))
        .satisfiesExactlyInAnyOrder(
            outcome -> assertThat(outcome).isInstanceOf(Kept.class),
            outcome -> assertThat(outcome).isInstanceOf(OnlyHere.class));
    return atHere instanceof OnlyHere ? AGENCY : OTHER_AGENCY;
  }

  private AgencyAdviceSeekerUnlinker unlinker(CountDownLatch bothAsked) {
    // The session check is the first question asked under the lock, whatever links there are.
    var sessions = mock(SessionRepository.class, delegatesTo(sessionRepository));
    doAnswer(
            call -> {
              boolean elsewhere =
                  sessionRepository.hasActiveSessionOutsideAgency(
                      call.getArgument(0), call.getArgument(1));
              bothAsked.countDown();
              bothAsked.await(1, TimeUnit.SECONDS);
              return elsewhere;
            })
        .when(sessions)
        .hasActiveSessionOutsideAgency(any(), any());
    return new AgencyAdviceSeekerUnlinker(
        userRepository, sessions, userAgencyRepository, transactionManager);
  }

  private static Consultant counsellorOf(String id, long tenantId) {
    var counsellor = new Consultant();
    counsellor.setId(id);
    counsellor.setUsername("enc." + id);
    counsellor.setFirstName("Group");
    counsellor.setLastName("Owner");
    counsellor.setEmail(id + "@example.org");
    counsellor.setTenantId(tenantId);
    counsellor.setLanguageCode(LanguageCode.de);
    counsellor.setEncourage2fa(false);
    counsellor.setMagicLinkLoginEnabled(false);
    counsellor.setNotifyEnquiriesRepeating(false);
    counsellor.setNotifyNewChatMessageFromAdviceSeeker(false);
    counsellor.setCreateDate(NOW);
    counsellor.setUpdateDate(NOW);
    return counsellor;
  }

  private String adviceSeeker() {
    var id = UUID.randomUUID().toString();
    var user = new User();
    user.setUserId(id);
    user.setUsername("enc." + id);
    user.setEmail(id + "@example.org");
    user.setTenantId(TENANT);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    userRepository.save(user);
    created.add(id);
    return id;
  }

  private void membership(String userId, long agencyId) {
    var membership = new UserAgency();
    membership.setUser(userRepository.findById(userId).orElseThrow());
    membership.setAgencyId(agencyId);
    userAgencyRepository.save(membership);
  }

  private Long session(String userId, long agencyId) {
    var session = new Session();
    session.setUser(userRepository.findById(userId).orElseThrow());
    session.setPostcode("12345");
    session.setAgencyId(agencyId);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setTenantId(TENANT);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    // NOT NULL on MariaDB, unlike the H2 schema.
    session.setCreateDate(NOW.minusDays(1));
    session.setUpdateDate(NOW.minusDays(1));
    var id = sessionRepository.save(session).getId();
    createdSessions.add(id);
    return id;
  }
}
