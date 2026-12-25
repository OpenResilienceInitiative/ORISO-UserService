package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverMatrixRepairTask;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverMatrixRepairTaskRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** No outer test transaction. Each assertion reads committed state after the worker returns. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("testing")
@Import(TenantFixtures.class)
@WithTenant(1)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CaseHandoverPowerRestoreTest {
  private static final LocalDateTime ATTEMPT = LocalDateTime.of(2026, 12, 17, 12, 0);
  private static final String ROOM = "!case:synthetic.test";
  private static final int PRIOR_POWER = 50;

  @Autowired private TenantFixtures fixtures;
  @Autowired private CaseHandoverMatrixRepairTaskRepository tasks;
  @Autowired private CaseHandoverRequestRepository requests;
  @Autowired private SessionRepository sessions;
  @Autowired private UserRepository users;
  @Autowired private SessionSupervisorRepository supervisors;
  @Autowired private PlatformTransactionManager transactions;

  private final MatrixSynapseService matrix = mock(MatrixSynapseService.class);
  private Consultant owner;
  private Consultant member;
  private User seeker;
  private Session session;

  @BeforeEach
  void setUp() {
    owner = fixtures.consultant(1);
    member = fixtures.consultant(1);
    String id = UUID.randomUUID().toString();
    seeker =
        users.save(
            User.builder()
                .userId(id)
                .username(id)
                .email(id + "@example.invalid")
                .languageFormal(false)
                .encourage2fa(true)
                .magicLinkLoginEnabled(false)
                .languageCode(LanguageCode.de)
                .tenantId(1L)
                .notificationsEnabled(false)
                .createDate(ATTEMPT)
                .updateDate(ATTEMPT)
                .build());
    session =
        sessions.save(
            Session.builder()
                .user(seeker)
                .consultant(owner)
                .tenantId(1L)
                .agencyId(1L)
                .consultingTypeId(1)
                .registrationType(Session.RegistrationType.REGISTERED)
                .conversationType(ConversationType.AGENCY_COUNSELLING)
                .postcode("00000")
                .languageCode(LanguageCode.de)
                .status(Session.SessionStatus.IN_PROGRESS)
                .teamSession(false)
                .isConsultantDirectlySet(false)
                .createDate(ATTEMPT)
                .updateDate(ATTEMPT)
                .build());
    when(matrix.loginAsUserAccessToken(owner.getMatrixUserId())).thenReturn("owner-token");
  }

  @AfterEach
  void cleanUp() {
    if (session != null) {
      tasks.deleteAllById(
          tasks.findAll().stream()
              .filter(task -> session.getId().equals(task.getSessionId()))
              .map(CaseHandoverMatrixRepairTask::getId)
              .toList());
      requests.deleteAll(
          requests.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
              session.getId(), member.getId()));
      sessions.deleteById(session.getId());
    }
    if (seeker != null) {
      users.deleteById(seeker.getUserId());
    }
    fixtures.removeAll();
  }

  @ParameterizedTest
  @CsvSource({"-1, true", "0, false", "1, false", ", true"})
  void restoreUnlessResolvedInTheSameSecondOrLater(Integer seconds, boolean restore) {
    var task = queueFailedRollback(ATTEMPT, PRIOR_POWER);
    // Expired, created earlier and unrelated to the failed operation. Only resolvedAt can win.
    requests.saveAndFlush(
        CaseHandoverRequest.builder()
            .session(session)
            .requesterConsultant(member)
            .initiatorConsultant(member)
            .operationId(UUID.randomUUID())
            .tenantId(1L)
            .reasonCode("ADVICE_REQUESTED")
            .reasonLabel("Advice")
            .explanation("Synthetic request")
            .clientConsentRequired(false)
            .clientConsent(CaseHandoverConsentMode.NONE)
            .policyAuthority("test")
            .auditOutcome("ACCESS_EXPIRED")
            .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
            .status(CaseHandoverRequest.Status.EXPIRED)
            .createdAt(ATTEMPT.minusHours(1))
            .resolvedAt(seconds == null ? null : ATTEMPT.plusSeconds(seconds))
            .expiresAt(ATTEMPT.minusMinutes(1))
            .build());
    allowRestore(PRIOR_POWER);

    at(ATTEMPT.plusMinutes(2)).process(task.getId());

    if (restore) {
      verifyRestore(PRIOR_POWER);
    } else {
      verifyNoInteractions(matrix);
    }
    assertThat(tasks.findById(task.getId())).isEmpty();
  }

  @Test
  void aNewOwnershipRevisionRetiresTheOldRestoreWithoutTouchingMatrix() {
    var task = queueFailedRollback(ATTEMPT, PRIOR_POWER);
    // Keep the same owner and room so only the ownership revision can invalidate this repair.
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              var current = sessions.findByIdForUpdate(session.getId()).orElseThrow();
              current.setOwnershipRevision(current.getOwnershipRevision() + 1);
            });
    allowRestore(PRIOR_POWER);

    at(ATTEMPT.plusMinutes(2)).process(task.getId());

    verifyNoInteractions(matrix);
    assertThat(tasks.findById(task.getId())).isEmpty();
  }

  @Test
  void failedRestoreBacksOffThenSucceedsOnceDespiteDuplicateDelivery() {
    var task = queueFailedRollback(ATTEMPT, PRIOR_POWER);
    var id = task.getId();
    var worker = at(ATTEMPT.plusSeconds(5));
    worker.process(id);
    verifyRestore(PRIOR_POWER);
    var failed = tasks.findById(id).orElseThrow();
    assertThat(failed.getAttemptCount()).isOne();
    assertThat(failed.getLastAttemptAt()).isEqualTo(ATTEMPT.plusSeconds(5));
    assertThat(failed.getGeneration()).isEqualTo(task.getGeneration());
    assertThat(at(ATTEMPT.plusSeconds(65)).pendingTaskIds()).doesNotContain(id);

    var retry = at(ATTEMPT.plusSeconds(66));
    assertThat(retry.pendingTaskIds()).contains(id);
    clearInvocations(matrix);
    allowRestore(PRIOR_POWER);
    retry.process(id);
    assertThat(tasks.findById(id)).isEmpty();
    retry.process(id);
    verifyRestore(PRIOR_POWER);
    assertThat(tasks.findById(id)).isEmpty();
  }

  @Test
  void staleResultsCannotDeleteOrDelayAReactivatedRestore() {
    var first = queueFailedRollback(ATTEMPT, PRIOR_POWER);
    var worker = at(ATTEMPT.plusSeconds(2));
    worker.process(first.getId());
    verifyRestore(PRIOR_POWER);
    clearInvocations(matrix);
    var next = queueFailedRollback(ATTEMPT.plusSeconds(3), 25);
    assertThat(next.getId()).isEqualTo(first.getId());
    assertThat(next.getGeneration()).isEqualTo(first.getGeneration() + 1);
    assertThat(next.getAttemptOperationId()).isNotEqualTo(first.getAttemptOperationId());

    assertThat(next.getAttemptCount()).isZero();
    assertThat(next.getLastAttemptAt()).isNull();
    assertThat(next.getPreviousPowerLevel()).isEqualTo(25);

    for (boolean repaired : List.of(false, true)) {
      worker.recordResult(first.getId(), first.getGeneration(), repaired);
      assertThat(tasks.findById(next.getId()))
          .as("replacement after stale result repaired=%s", repaired)
          .get()
          .usingRecursiveComparison()
          .isEqualTo(next);
    }

    allowRestore(25);
    at(ATTEMPT.plusSeconds(4)).process(next.getId());
    verifyRestore(25);
    assertThat(tasks.findById(next.getId())).isEmpty();
  }

  private CaseHandoverMatrixRepairTask queueFailedRollback(LocalDateTime time, int power) {
    var operation = UUID.randomUUID();
    var service = at(time.plusNanos(750_000_000));
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              service.registerPowerRollback(
                  ROOM,
                  member.getMatrixUserId(),
                  session.getId(),
                  member.getId(),
                  power,
                  session.getOwnershipRevision(),
                  operation);
              status.setRollbackOnly();
            });
    // The Matrix double refuses the immediate restore. The compensation must survive rollback.
    verifyRestore(power);
    clearInvocations(matrix);
    var ids = service.pendingTaskIds();
    assertThat(ids).hasSize(1);
    var saved = tasks.findById(ids.getFirst()).orElseThrow();
    assertThat(saved.getAction()).isEqualTo(CaseHandoverMatrixRepairAction.POWER_RESTORE);
    assertThat(saved.getAttemptOperationId()).isEqualTo(operation);
    assertThat(saved.getCreateDate()).isEqualTo(time);
    return saved;
  }

  private void allowRestore(int power) {
    when(matrix.restoreUserPowerLevel(ROOM, member.getMatrixUserId(), -1, power, "owner-token"))
        .thenReturn(true);
  }

  private void verifyRestore(int power) {
    verify(matrix).loginAsUserAccessToken(owner.getMatrixUserId());
    verify(matrix).restoreUserPowerLevel(ROOM, member.getMatrixUserId(), -1, power, "owner-token");
    verifyNoMoreInteractions(matrix);
  }

  private CaseHandoverMatrixRepairService at(LocalDateTime instant) {
    var clock = Clock.fixed(instant.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
    var service =
        new CaseHandoverMatrixRepairService(
            tasks,
            requests,
            matrix,
            sessions,
            supervisors,
            clock,
            transactions,
            new SimpleMeterRegistry());
    ReflectionTestUtils.setField(service, "maxAttempts", 100);
    ReflectionTestUtils.setField(service, "retryBackoff", Duration.ofMinutes(1));
    return service;
  }
}
