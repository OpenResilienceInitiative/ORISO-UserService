package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentEncryptionListener;
import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentFieldCipher;
import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentKeyring;
import de.caritas.cob.userservice.api.service.appointmentcrypto.JpaDataKeyStore;
import de.caritas.cob.userservice.api.service.appointmentcrypto.MasterKey;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ORISO-UserService#1837 on MariaDB and the Liquibase schema, with appointment encryption on
 * (ADR-042 §4): which ended appointments are announced, that the walk pages past rows not yet due,
 * and that two replicas announcing at the same moment announce each one once.
 */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import({
  AppointmentInteractionAnnouncement.class,
  AppointmentEncryptionListener.class,
  AppointmentInteractionAnnouncementMariaDbIT.Keys.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AppointmentInteractionAnnouncementMariaDbIT {

  /** A tenant of its own: its data key is wrapped by this test's master key, and removed after. */
  private static final long TENANT = 900_000_000L + new SecureRandom().nextInt(1_000_000);

  /** Imported only by this test; deliberately not a scanned configuration. */
  static class Keys {
    @Bean
    AppointmentFieldCipher interactionAnnouncementMariaDbItCipher(
        AppointmentDataKeyRepository repository,
        EntityManager entityManager,
        PlatformTransactionManager transactionManager) {
      var bytes = new byte[32];
      new SecureRandom().nextBytes(bytes);
      return new AppointmentFieldCipher(
          new AppointmentKeyring(
              MasterKey.of(Base64.getEncoder().encodeToString(bytes), "it-1837"),
              new JpaDataKeyStore(repository, entityManager, transactionManager),
              java.time.Clock.systemUTC()));
    }
  }

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
    registry.add(
        "spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.MariaDBDialect");
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    registry.add("spring.jpa.defer-datasource-initialization", () -> "false");
    registry.add("spring.sql.init.mode", () -> "never");
    registry.add(
        "spring.datasource.hikari.transaction-isolation", () -> "TRANSACTION_REPEATABLE_READ");
  }

  @Autowired private AppointmentInteractionAnnouncement announcement;
  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private SessionRepository sessions;
  @Autowired private UserRepository users;
  @Autowired private ConsultantRepository consultants;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private javax.sql.DataSource dataSource;

  @MockitoBean private LifecycleEventPublisher publisher;

  private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  private final List<Session> created = new ArrayList<>();
  private TransactionTemplate transaction;
  private Consultant counsellor;

  @BeforeEach
  void setUp() {
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(true);
    transaction = new TransactionTemplate(transactionManager);
    counsellor = transaction.execute(status -> consultants.save(consultant()));
  }

  @AfterEach
  void tearDown() {
    var jdbc = new JdbcTemplate(dataSource);
    for (var session : created) {
      jdbc.update("DELETE FROM session_appointment WHERE session_id = ?", session.getId());
      jdbc.update("DELETE FROM session WHERE id = ?", session.getId());
      jdbc.update("DELETE FROM user WHERE user_id = ?", session.getUser().getUserId());
    }
    jdbc.update("DELETE FROM consultant WHERE consultant_id = ?", counsellor.getId());
    jdbc.update("DELETE FROM appointment_data_key WHERE tenant_id = ?", TENANT);
    announcement.pageSize = AppointmentInteractionAnnouncement.PAGE_SIZE;
  }

  @Test
  void onlyScheduledOneToOneAppointmentsThatEndedInTheLookback_Should_BeAnnouncedOnce() {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    var group = session(counsellor, ConversationType.INTERNAL_GROUP);
    var unassigned = session(null, ConversationType.AGENCY_COUNSELLING);
    var ended = appointment(own, Status.SCHEDULED, now.minus(Duration.ofMinutes(5)));
    appointment(own, Status.CANCELLED, now.minus(Duration.ofMinutes(5)));
    appointment(own, Status.DECLINED, now.minus(Duration.ofMinutes(5)));
    appointment(own, Status.REQUESTED, now.minus(Duration.ofMinutes(5)));
    var future = appointment(own, Status.SCHEDULED, now.plus(Duration.ofMinutes(5)));
    var beforeTheLookback = appointment(own, Status.SCHEDULED, now.minus(Duration.ofHours(25)));
    appointment(group, Status.SCHEDULED, now.minus(Duration.ofMinutes(5)));
    appointment(unassigned, Status.SCHEDULED, now.minus(Duration.ofMinutes(5)));

    announcement.announceEnded(now);
    announcement.announceEnded(now.plusSeconds(1));

    assertThat(announcedOf(List.of(own, group, unassigned)))
        .containsExactly(
            SessionInteraction.appointment(
                TENANT, own.getId(), 99L, counsellor.getId(), ended.getId().toString()));
    assertThat(appointments.findById(ended.getId()))
        .map(SessionAppointment::getInteractionAnnouncedAt)
        .contains(now);
    // The end is encrypted (ADR-042 §4) and compared in memory: one still to end stays a candidate,
    // one that ended before the lookback is marked so it is not read again, but never announced.
    assertThat(appointments.findById(future.getId()).orElseThrow().getInteractionAnnouncedAt())
        .isNull();
    assertThat(appointments.findById(beforeTheLookback.getId()))
        .map(SessionAppointment::getInteractionAnnouncedAt)
        .contains(now);
  }

  @Test
  void anAppointmentStillToEnd_Should_BeAnnouncedOnceItHasEnded() {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    var appointment = appointment(own, Status.SCHEDULED, now.plus(Duration.ofMinutes(5)));

    announcement.announceEnded(now);
    assertThat(announcedOf(List.of(own))).isEmpty();

    announcement.announceEnded(now.plus(Duration.ofMinutes(10)));
    announcement.announceEnded(now.plus(Duration.ofMinutes(15)));

    assertThat(announcedOf(List.of(own)))
        .extracting(SessionInteraction::appointmentId)
        .containsExactly(appointment.getId().toString());
  }

  @Test
  void theTimes_Should_BeStoredSealedOnly() {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    var appointment = appointment(own, Status.SCHEDULED, now.minus(Duration.ofMinutes(5)));

    var row =
        new JdbcTemplate(dataSource)
            .queryForMap(
                "SELECT end_time, end_time_enc FROM session_appointment WHERE id = ?",
                appointment.getId().toString());

    assertThat(row.get("end_time")).isNull();
    assertThat(row.get("end_time_enc")).isNotNull();
  }

  @Test
  void theWalk_Should_PagePastAppointmentsNotYetDue() {
    announcement.pageSize = 2;
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    for (int days = 1; days <= 10; days++) {
      appointment(own, Status.SCHEDULED, now.plus(Duration.ofDays(days)));
    }
    var ended = new ArrayList<SessionAppointment>();
    for (int minutes = 5; minutes < 8; minutes++) {
      ended.add(appointment(own, Status.SCHEDULED, now.minus(Duration.ofMinutes(minutes))));
    }

    assertThat(announcement.announceEnded(now)).isEqualTo(3);

    assertThat(announcedOf(List.of(own)))
        .extracting(SessionInteraction::appointmentId)
        .containsExactlyInAnyOrder(
            ended.get(0).getId().toString(),
            ended.get(1).getId().toString(),
            ended.get(2).getId().toString());
  }

  @Test
  void aPassedOverAppointmentMovedLater_Should_BeAnnouncedOnceItEndsAtItsNewTime() {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    var appointment = appointment(own, Status.SCHEDULED, now.minus(Duration.ofHours(30)));
    announcement.announceEnded(now);
    assertThat(appointments.findById(appointment.getId()).orElseThrow().getInteractionAnnouncedAt())
        .isEqualTo(now);

    var newEnd = now.plus(Duration.ofHours(2));
    transaction.executeWithoutResult(
        status -> {
          var row = appointments.findById(appointment.getId()).orElseThrow();
          row.setStartTime(newEnd.minus(Duration.ofHours(1)));
          row.setEndTime(newEnd);
        });
    announcement.announceEnded(now.plus(Duration.ofHours(1)));
    assertThat(announcedOf(List.of(own))).isEmpty();

    announcement.announceEnded(newEnd.plusSeconds(60));

    assertThat(announcedOf(List.of(own)))
        .extracting(SessionInteraction::appointmentId)
        .containsExactly(appointment.getId().toString());
  }

  @Test
  void anEventTheBrokerRefused_Should_BeSentAgainWithTheSameIdAfterALongOutage() {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    var appointment = appointment(own, Status.SCHEDULED, now.minus(Duration.ofMinutes(5)));
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(false);
    announcement.announceEnded(now);
    var owed = appointments.findById(appointment.getId()).orElseThrow();
    assertThat(owed.getInteractionAnnouncedAt()).isNull();
    assertThat(owed.getInteractionEventId()).isNotNull();

    // Reserved until the retry is due, then sent again, also past the lookback.
    announcement.announceEnded(now.plusSeconds(60));
    assertThat(announcedOf(List.of(own))).hasSize(1);
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(true);
    var later = now.plus(Duration.ofDays(3));
    announcement.announceEnded(later);
    announcement.announceEnded(later.plus(Duration.ofMinutes(5)));

    assertThat(announcedOf(List.of(own))).hasSize(2);
    var ids = ArgumentCaptor.forClass(String.class);
    verify(publisher, times(2)).deliverSessionInteraction(ids.capture(), any());
    assertThat(ids.getAllValues()).containsOnly(owed.getInteractionEventId());
    assertThat(appointments.findById(appointment.getId()))
        .map(SessionAppointment::getInteractionAnnouncedAt)
        .contains(later);
  }

  @Test
  void anAppointmentMovedWhileOwingItsEvent_Should_BeAnnouncedForItsNewEndOnly() {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    var appointment = appointment(own, Status.SCHEDULED, now.minus(Duration.ofMinutes(5)));
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(false);
    announcement.announceEnded(now);
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(true);
    var newEnd = now.plus(Duration.ofHours(2));
    transaction.executeWithoutResult(
        status -> appointments.findById(appointment.getId()).orElseThrow().setEndTime(newEnd));

    announcement.announceEnded(now.plus(Duration.ofHours(1)));
    assertThat(announcedOf(List.of(own))).hasSize(1);

    announcement.announceEnded(newEnd);
    assertThat(announcedOf(List.of(own))).hasSize(2);
  }

  @Test
  void twoReplicasAnnouncingAtOnce_Should_AnnounceEachAppointmentOnce() throws Exception {
    var own = session(counsellor, ConversationType.AGENCY_COUNSELLING);
    for (int minutes = 5; minutes < 25; minutes++) {
      appointment(own, Status.SCHEDULED, now.minus(Duration.ofMinutes(minutes)));
    }

    var pool = Executors.newFixedThreadPool(2);
    var start = new CountDownLatch(1);
    try {
      var first = CompletableFuture.supplyAsync(() -> announceAfter(start), pool);
      var second = CompletableFuture.supplyAsync(() -> announceAfter(start), pool);
      start.countDown();
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }

    var announced = announcedOf(List.of(own));
    assertThat(announced).hasSize(20);
    assertThat(announced).doesNotHaveDuplicates();
  }

  private int announceAfter(CountDownLatch start) {
    try {
      start.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    return announcement.announceEnded(now);
  }

  private List<SessionInteraction> announcedOf(List<Session> ofSessions) {
    var captor = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher, atLeast(0)).deliverSessionInteraction(anyString(), captor.capture());
    var ids = ofSessions.stream().map(Session::getId).toList();
    return captor.getAllValues().stream()
        .filter(interaction -> ids.contains(interaction.sessionId()))
        .toList();
  }

  private Session session(Consultant consultant, ConversationType type) {
    var session =
        transaction.execute(
            status -> {
              var asker = users.save(user());
              var row =
                  new Session(asker, 1, "12345", 1L, Session.SessionStatus.IN_PROGRESS, false);
              row.setTenantId(TENANT);
              row.setAgencyId(99L);
              row.setLanguageCode(LanguageCode.de);
              row.setIsConsultantDirectlySet(false);
              row.setConsultant(consultant);
              row.setConversationType(type);
              row.setCreateDate(LocalDateTime.now());
              row.setUpdateDate(LocalDateTime.now());
              row.setSupervisionOptedOut(false);
              return sessions.save(row);
            });
    created.add(session);
    return session;
  }

  private SessionAppointment appointment(Session session, Status status, Instant end) {
    return transaction.execute(
        state -> {
          var appointment = new SessionAppointment();
          appointment.setSession(sessions.findById(session.getId()).orElseThrow());
          appointment.setStatus(status);
          appointment.setStartTime(end.minus(Duration.ofHours(1)));
          appointment.setEndTime(end);
          appointment.setKind(SessionAppointment.Kind.VIDEO);
          return appointments.save(appointment);
        });
  }

  private static User user() {
    var id = "appointment-asker-" + UUID.randomUUID().toString().substring(0, 8);
    return User.builder()
        .userId(id)
        .username(id)
        .email(id + "@synthetic.oriso.test")
        .matrixUserId("@" + id + ":example")
        .tenantId(TENANT)
        .encourage2fa(true)
        .magicLinkLoginEnabled(false)
        .languageCode(LanguageCode.de)
        .createDate(LocalDateTime.now())
        .updateDate(LocalDateTime.now())
        .build();
  }

  private static Consultant consultant() {
    var id = UUID.randomUUID().toString();
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(TENANT);
    consultant.setCreateDate(LocalDateTime.now());
    consultant.setUpdateDate(LocalDateTime.now());
    consultant.setUsername("synthetic-" + id.substring(0, 8));
    consultant.setFirstName("Synthetic");
    consultant.setLastName("C" + id.substring(0, 8));
    consultant.setEmail(id.substring(0, 8) + "@synthetic.oriso.test");
    consultant.setConsultantAgencies(new HashSet<>());
    consultant.setConsultantMobileTokens(new HashSet<>());
    consultant.setEncourage2fa(true);
    consultant.setNotifyEnquiriesRepeating(true);
    consultant.setNotifyNewChatMessageFromAdviceSeeker(true);
    consultant.setWalkThroughEnabled(true);
    consultant.setTeamConsultant(false);
    consultant.setMagicLinkLoginEnabled(false);
    consultant.setLanguageCode(LanguageCode.de);
    consultant.setMatrixUserId("@synthetic-" + id.substring(0, 8) + ":synthetic.oriso.test");
    return consultant;
  }
}
