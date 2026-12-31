package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverMatrixRepairTask;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Direction;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverMatrixRepairTaskRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ScheduledTaskClaimRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingKey;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimWriter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MariaDB proof for #1115: the retention job deletes finished handover records once the configured
 * period after their creation is over, keeps what still drives a workflow, covers every tenant and
 * legacy rows, runs once across two replicas and deletes nothing more on a rerun.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import({
  ScheduledTaskClaimService.class,
  ScheduledTaskClaimWriter.class,
  CaseHandoverRetentionMariaDbIT.ClockConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CaseHandoverRetentionMariaDbIT {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 9, 12, 0);
  private static final LocalDateTime OLD = NOW.minusDays(400);
  private static final LocalDateTime RECENT = NOW.minusDays(10);
  private static final String USER_ID = "retention-1115-asker";
  private static final String OWNER = "retention-1115-owner";
  private static final String COLLEAGUE = "retention-1115-colleague";
  private static final String OTHER = "retention-1115-other";

  @Autowired private CaseHandoverRequestRepository requests;
  @Autowired private CaseHandoverMatrixRepairTaskRepository repairTasks;
  @Autowired private SessionRepository sessionRepository;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private UserRepository userRepository;
  @Autowired private ScheduledTaskClaimRepository claimRepository;
  @Autowired private ScheduledTaskClaimService claimService;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private Clock clock;

  private final DeletionSettingsService deletionSettings = mock(DeletionSettingsService.class);
  private final List<Long> sessionIds = new ArrayList<>();
  private TransactionTemplate transactions;
  private CaseHandoverRetentionService retention;

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @BeforeEach
  void createCounsellors() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    transactions = new TransactionTemplate(transactionManager);
    retention =
        new CaseHandoverRetentionService(
            requests, repairTasks, deletionSettings, clock, transactionManager);
    retentionIs(Duration.ofDays(365));
    claimRepository.deleteById(CaseHandoverRetentionScheduler.TASK_NAME);
    transactions.executeWithoutResult(
        ignored -> {
          userRepository.save(
              User.builder()
                  .userId(USER_ID)
                  .username(USER_ID)
                  .email(USER_ID + "@example.invalid")
                  .languageFormal(false)
                  .encourage2fa(true)
                  .magicLinkLoginEnabled(false)
                  .languageCode(LanguageCode.de)
                  .tenantId(7L)
                  .notificationsEnabled(false)
                  .createDate(NOW)
                  .updateDate(NOW)
                  .build());
          for (String id : List.of(OWNER, COLLEAGUE, OTHER)) {
            consultantRepository.save(consultant(id));
          }
        });
  }

  @AfterEach
  void removeEverything() {
    transactions.executeWithoutResult(
        ignored -> {
          for (Long sessionId : sessionIds) {
            requests.deleteAllBySessionId(sessionId);
            repairTasks.deleteAll(
                repairTasks.findAll().stream()
                    .filter(task -> sessionId.equals(task.getSessionId()))
                    .toList());
            sessionRepository.deleteById(sessionId);
          }
          consultantRepository.deleteAllById(List.of(OWNER, COLLEAGUE, OTHER));
          userRepository.deleteById(USER_ID);
        });
    claimRepository.deleteById(CaseHandoverRetentionScheduler.TASK_NAME);
    TenantContext.clear();
  }

  @Test
  void deletesFinishedOldRecordsInEveryTenant_andKeepsWhatAWorkflowStillNeeds() {
    // Tenant 7: finished offer and pull with an empty explanation; a recent denial stays.
    Long tenantSeven = session(7L, OWNER);
    Long emptyDenial = row(tenantSeven, COLLEAGUE, Status.DENIED, null, null, OLD);
    Long emptyOffer = offer(tenantSeven, OTHER, Status.WITHDRAWN, OLD);
    Long recentDenial = row(tenantSeven, COLLEAGUE, Status.DENIED, null, null, RECENT);
    // A takeover its requester no longer owns cannot be reclaimed: finished.
    Long lostTakeover =
        row(tenantSeven, COLLEAGUE, Status.GRANTED, AccessType.TAKEOVER, "PLANNED_ABSENCE", OLD);

    // Tenant 8: a reclaimable takeover and a pending decision stay; the older expiry goes.
    Long tenantEight = session(8L, OWNER);
    Long reclaimable =
        row(tenantEight, OWNER, Status.GRANTED, AccessType.TAKEOVER, "PLANNED_ABSENCE", OLD);
    Long expired = row(tenantEight, COLLEAGUE, Status.EXPIRED, AccessType.CO_ACCESS, null, OLD);
    Long pending = row(tenantEight, COLLEAGUE, Status.PENDING, null, null, OLD.plusDays(1));

    // Legacy row without tenant: the latest record of a pair and of the takeovers stays while an
    // older one has to stay, so no older status or reclaim becomes current.
    Long legacy = session(null, OWNER);
    Long openCoAccess =
        row(legacy, COLLEAGUE, Status.GRANTED, AccessType.CO_ACCESS, null, OLD.minusDays(5));
    Long latestDenial = row(legacy, COLLEAGUE, Status.DENIED, null, null, OLD);
    Long olderTakeover =
        row(legacy, OWNER, Status.GRANTED, null, "PLANNED_ABSENCE", OLD.minusDays(20));
    // Finished (permanent reason), but the latest takeover: deleting it would let the older one
    // offer a reclaim again. Another requester, so only the takeover rule keeps it.
    Long permanentTakeover =
        row(legacy, COLLEAGUE, Status.GRANTED, null, "ASSIGNMENT_ENDED", OLD.minusDays(10));

    // A queued Matrix repair keeps that counsellor's records of the case.
    Long repair = session(7L, OWNER);
    Long underRepair = row(repair, COLLEAGUE, Status.EXPIRED, AccessType.CO_ACCESS, null, OLD);
    Long declined = row(repair, OTHER, Status.RECIPIENT_DECLINED, null, null, OLD);
    repairTask(repair, COLLEAGUE);

    retention.purgeExpired();

    assertThat(
            existing(
                emptyDenial,
                emptyOffer,
                recentDenial,
                lostTakeover,
                reclaimable,
                expired,
                pending,
                openCoAccess,
                latestDenial,
                olderTakeover,
                permanentTakeover,
                underRepair,
                declined))
        .containsExactlyInAnyOrder(
            recentDenial,
            reclaimable,
            pending,
            openCoAccess,
            latestDenial,
            olderTakeover,
            permanentTakeover,
            underRepair);
    assertThat(retention.purgeExpired()).as("rerun").isZero();
  }

  /**
   * Nothing but granted takeovers in these cases, so only that status makes the job look at them.
   */
  @Test
  void findsACaseThroughAGrantedTakeoverAlone_andKeepsAReclaimableOne() {
    Long finished =
        row(
            session(7L, OWNER),
            COLLEAGUE,
            Status.GRANTED,
            AccessType.TAKEOVER,
            "PLANNED_ABSENCE",
            OLD);
    Long reclaimable =
        row(session(7L, OWNER), OWNER, Status.GRANTED, AccessType.TAKEOVER, "PLANNED_ABSENCE", OLD);

    assertThat(retention.purgeExpired()).isEqualTo(1);
    assertThat(existing(finished, reclaimable)).containsExactly(reclaimable);
  }

  @Test
  void switchedOffItDeletesNothing() {
    Long tenantSeven = session(7L, OWNER);
    Long denial = row(tenantSeven, COLLEAGUE, Status.DENIED, null, null, OLD);
    retentionIs(null);

    assertThat(retention.purgeExpired()).isZero();
    assertThat(existing(denial)).containsExactly(denial);
  }

  @Test
  void aPeriodOfSecondsOrImmediatelyIsHonoured_andOpenWorkStays() {
    Long tenantSeven = session(7L, OWNER);
    Long older = row(tenantSeven, COLLEAGUE, Status.DENIED, null, null, NOW.minusSeconds(31));
    Long newer = row(tenantSeven, OTHER, Status.DENIED, null, null, NOW.minusSeconds(29));
    Long other = session(7L, OWNER);
    Long pending = row(other, COLLEAGUE, Status.PENDING, null, null, OLD);

    retentionIs(Duration.ofSeconds(30));
    retention.purgeExpired();
    assertThat(existing(older, newer, pending)).containsExactlyInAnyOrder(newer, pending);

    retentionIs(Duration.ZERO);
    retention.purgeExpired();
    assertThat(existing(older, newer, pending)).containsExactly(pending);
  }

  @Test
  void twoReplicasRunTheJobOnce() throws Exception {
    Long tenantSeven = session(7L, OWNER);
    Long denial = row(tenantSeven, COLLEAGUE, Status.DENIED, null, null, OLD);
    CaseHandoverRetentionService shared = spy(retention);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first =
          executor.submit(
              () -> {
                start.await();
                replica(shared).purgeExpiredRequests();
                return null;
              });
      var second =
          executor.submit(
              () -> {
                start.await();
                replica(shared).purgeExpiredRequests();
                return null;
              });
      start.countDown();
      first.get(30, TimeUnit.SECONDS);
      second.get(30, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    verify(shared, times(1)).purgeExpired();
    assertThat(existing(denial)).isEmpty();
  }

  private void retentionIs(Duration period) {
    when(deletionSettings.periodOf(DeletionSettingKey.CASE_HANDOVER_RETENTION))
        .thenReturn(Optional.ofNullable(period));
  }

  private CaseHandoverRetentionScheduler replica(CaseHandoverRetentionService service) {
    var scheduler = new CaseHandoverRetentionScheduler(service, claimService);
    setField(scheduler, "claimDuration", Duration.ofSeconds(50));
    return scheduler;
  }

  private List<Long> existing(Long... ids) {
    return transactions.execute(
        ignored ->
            requests.findAllById(List.of(ids)).stream().map(CaseHandoverRequest::getId).toList());
  }

  private Long session(Long tenantId, String ownerId) {
    Long id =
        transactions.execute(
            ignored ->
                sessionRepository
                    .save(
                        Session.builder()
                            .user(userRepository.findById(USER_ID).orElseThrow())
                            .consultant(consultantRepository.findById(ownerId).orElseThrow())
                            .tenantId(tenantId)
                            .agencyId(1115L)
                            .consultingTypeId(0)
                            .registrationType(REGISTERED)
                            .conversationType(ConversationType.AGENCY_COUNSELLING)
                            .postcode("00000")
                            .languageCode(LanguageCode.de)
                            .status(IN_PROGRESS)
                            .teamSession(false)
                            .isConsultantDirectlySet(false)
                            .createDate(NOW)
                            .updateDate(NOW)
                            .ownershipRevision(0L)
                            .rowVersion(0L)
                            .build())
                    .getId());
    sessionIds.add(id);
    return id;
  }

  private Long row(
      Long sessionId,
      String requesterId,
      Status status,
      AccessType accessType,
      String reasonCode,
      LocalDateTime createdAt) {
    return save(sessionId, requesterId, Direction.PULL, status, accessType, reasonCode, createdAt);
  }

  private Long offer(Long sessionId, String recipientId, Status status, LocalDateTime createdAt) {
    return save(sessionId, recipientId, Direction.PUSH, status, null, null, createdAt);
  }

  private Long save(
      Long sessionId,
      String requesterId,
      Direction direction,
      Status status,
      AccessType accessType,
      String reasonCode,
      LocalDateTime createdAt) {
    return transactions.execute(
        ignored -> {
          Session session = sessionRepository.findById(sessionId).orElseThrow();
          String reason =
              reasonCode != null
                  ? reasonCode
                  : accessType == AccessType.CO_ACCESS ? "ADVICE_REQUESTED" : "PLANNED_ABSENCE";
          return requests
              .save(
                  CaseHandoverRequest.builder()
                      .session(session)
                      .requesterConsultant(consultantRepository.findById(requesterId).orElseThrow())
                      .initiatorConsultant(
                          consultantRepository
                              .findById(direction == Direction.PUSH ? OWNER : requesterId)
                              .orElseThrow())
                      .previousConsultant(
                          status == Status.GRANTED && accessType != AccessType.CO_ACCESS
                              ? consultantRepository.findById(OTHER).orElseThrow()
                              : null)
                      .direction(direction)
                      .reasonCode(reason)
                      .reasonLabel(reason)
                      .explanation("")
                      .status(status)
                      .accessType(accessType)
                      .clientConsentRequired(false)
                      .clientConsent(CaseHandoverConsentMode.NONE)
                      .policyAuthority("TENANT")
                      .auditOutcome(status.name())
                      .createdAt(createdAt)
                      .tenantId(session.getTenantId())
                      .build())
              .getId();
        });
  }

  private void repairTask(Long sessionId, String requesterId) {
    transactions.executeWithoutResult(
        ignored ->
            repairTasks.save(
                CaseHandoverMatrixRepairTask.builder()
                    .action(CaseHandoverMatrixRepairAction.REMOVE)
                    .roomId("!retention-1115:matrix.test")
                    .memberId("@" + requesterId + ":matrix.test")
                    .sessionId(sessionId)
                    .requesterConsultantId(requesterId)
                    .createDate(NOW)
                    .build()));
  }

  private static Consultant consultant(String id) {
    return Consultant.builder()
        .id(id)
        .matrixUserId("@" + id + ":matrix.test")
        .username(id)
        .firstName(id)
        .lastName("Proof")
        .email(id + "@example.invalid")
        .encourage2fa(true)
        .magicLinkLoginEnabled(false)
        .notifyEnquiriesRepeating(true)
        .notifyNewChatMessageFromAdviceSeeker(true)
        .walkThroughEnabled(true)
        .languageCode(LanguageCode.de)
        .tenantId(7L)
        .status(ConsultantStatus.IN_PROGRESS)
        .createDate(NOW)
        .updateDate(NOW)
        .build();
  }

  @TestConfiguration
  static class ClockConfiguration {

    @Bean
    Clock clock() {
      return Clock.fixed(Instant.from(NOW.atOffset(ZoneOffset.UTC)), ZoneOffset.UTC);
    }
  }
}
