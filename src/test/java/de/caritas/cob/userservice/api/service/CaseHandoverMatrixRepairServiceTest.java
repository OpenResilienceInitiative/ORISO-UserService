package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.CaseHandoverMatrixRepairTask;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.CaseHandoverMatrixRepairTaskRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

@ExtendWith(MockitoExtension.class)
class CaseHandoverMatrixRepairServiceTest {

  @Mock private CaseHandoverMatrixRepairTaskRepository repository;
  @Mock private CaseHandoverRequestRepository handoverRequestRepository;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private de.caritas.cob.userservice.api.port.out.SessionRepository sessionRepository;

  @Mock
  private de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository
      sessionSupervisorRepository;

  @Mock private PlatformTransactionManager transactionManager;
  @Mock private TransactionStatus transactionStatus;

  private final io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
      new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

  private CaseHandoverMatrixRepairService service;

  @BeforeEach
  void setUp() {
    // lenient: enqueueLeaves/cancelPendingLeaves join the caller's transaction and open none.
    org.mockito.Mockito.lenient()
        .when(transactionManager.getTransaction(any()))
        .thenReturn(transactionStatus);
    service =
        new CaseHandoverMatrixRepairService(
            repository,
            handoverRequestRepository,
            matrixSynapseService,
            sessionRepository,
            sessionSupervisorRepository,
            Clock.fixed(Instant.parse("2026-09-14T10:00:00Z"), ZoneOffset.UTC),
            transactionManager,
            meters);
    ReflectionTestUtils.setField(service, "maxAttempts", 100);
    ReflectionTestUtils.setField(service, "retryBackoff", Duration.ofMinutes(1));
  }

  @Test
  void enqueueRemovalPersistsFreshCredentialsReferenceOutsideTheRolledBackHandover() {
    service.enqueueRemoval(
        "!room:matrix", "@requester:matrix", "@operator:matrix", 123L, "requester");

    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository).saveAndFlush(captor.capture());
    assertThat(captor.getValue().getAction()).isEqualTo(CaseHandoverMatrixRepairAction.REMOVE);
    assertThat(captor.getValue().getRoomId()).isEqualTo("!room:matrix");
    assertThat(captor.getValue().getMemberId()).isEqualTo("@requester:matrix");
    assertThat(captor.getValue().getOperatorId()).isEqualTo("@operator:matrix");
    assertThat(captor.getValue().getSessionId()).isEqualTo(123L);
    assertThat(captor.getValue().getRequesterConsultantId()).isEqualTo("requester");
    assertThat(captor.getValue().getCreateDate())
        .isEqualTo(LocalDateTime.parse("2026-09-14T10:00:00"));
  }

  @Test
  void enqueueRemovalInCurrentTransactionSavesThroughTheCallersTransactionOnly() {
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.empty());

    service.enqueueRemovalInCurrentTransaction(
        "!side:matrix", "@sup:matrix", "@operator:matrix", 123L);

    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository).save(captor.capture());
    verify(repository, org.mockito.Mockito.never()).saveAndFlush(any());
    verify(transactionManager, org.mockito.Mockito.never()).getTransaction(any());
    assertThat(captor.getValue().getAction()).isEqualTo(CaseHandoverMatrixRepairAction.REMOVE);
    assertThat(captor.getValue().getRoomId()).isEqualTo("!side:matrix");
    assertThat(captor.getValue().getMemberId()).isEqualTo("@sup:matrix");
    assertThat(captor.getValue().getOperatorId()).isEqualTo("@operator:matrix");
    assertThat(captor.getValue().getSessionId()).isEqualTo(123L);
    assertThat(captor.getValue().getRequesterConsultantId())
        .isEqualTo(CaseHandoverMatrixRepairService.SUPERVISION_REMOVAL_REQUESTER);
  }

  @Test
  void enqueueRemovalInCurrentTransactionReactivatesAnExistingTask() {
    var exhausted =
        CaseHandoverMatrixRepairTask.builder()
            .id(7L)
            .action(CaseHandoverMatrixRepairAction.REMOVE)
            .roomId("!side:matrix")
            .memberId("@sup:matrix")
            .sessionId(100L)
            .requesterConsultantId("x")
            .attemptCount(100)
            .generation(4)
            .createDate(LocalDateTime.parse("2026-09-14T08:00:00"))
            .build();
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(exhausted));

    service.enqueueRemovalInCurrentTransaction(
        "!side:matrix", "@sup:matrix", "@operator:matrix", 123L);

    assertThat(exhausted.getAttemptCount()).isZero();
    assertThat(exhausted.getGeneration()).isEqualTo(5);
    assertThat(exhausted.getOperatorId()).isEqualTo("@operator:matrix");
    verify(repository).save(exhausted);
  }

  @Test
  void enqueueRemovalReactivatesAnExhaustedDuplicateTask() {
    var exhausted =
        CaseHandoverMatrixRepairTask.builder()
            .id(7L)
            .action(CaseHandoverMatrixRepairAction.REMOVE)
            .roomId("!room:matrix")
            .memberId("@requester:matrix")
            .sessionId(100L)
            .requesterConsultantId("old-requester")
            .operatorId("@old-operator:matrix")
            .attemptCount(100)
            .generation(4)
            .lastAttemptAt(LocalDateTime.parse("2026-09-14T09:00:00"))
            .createDate(LocalDateTime.parse("2026-09-14T08:00:00"))
            .build();
    org.mockito.Mockito.doThrow(new DataIntegrityViolationException("duplicate"))
        .doReturn(exhausted)
        .when(repository)
        .saveAndFlush(any(CaseHandoverMatrixRepairTask.class));
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!room:matrix", "@requester:matrix"))
        .thenReturn(Optional.of(exhausted));
    service.enqueueRemoval(
        "!room:matrix", "@requester:matrix", "@new-operator:matrix", 123L, "requester");

    assertThat(exhausted.getAttemptCount()).isZero();
    assertThat(exhausted.getGeneration()).isEqualTo(5);
    assertThat(exhausted.getLastAttemptAt()).isNull();
    assertThat(exhausted.getSessionId()).isEqualTo(123L);
    assertThat(exhausted.getRequesterConsultantId()).isEqualTo("requester");
    assertThat(exhausted.getOperatorId()).isEqualTo("@new-operator:matrix");
  }

  @Test
  void enqueueRemovalRethrowsAnUnrelatedIntegrityViolation() {
    doThrow(new DataIntegrityViolationException("not the repair uniqueness constraint"))
        .when(repository)
        .saveAndFlush(any(CaseHandoverMatrixRepairTask.class));
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!room:matrix", "@requester:matrix"))
        .thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                service.enqueueRemoval(
                    "!room:matrix", "@requester:matrix", "@operator:matrix", 123L, "requester"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void processRemovalUsesAFreshTokenAndDeletesSuccessfulTask() {
    var task =
        CaseHandoverMatrixRepairTask.builder()
            .id(9L)
            .action(CaseHandoverMatrixRepairAction.REMOVE)
            .roomId("!room:matrix")
            .memberId("@requester:matrix")
            .sessionId(123L)
            .requesterConsultantId("requester")
            .operatorId("@operator:matrix")
            .build();
    when(repository.findById(9L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(9L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@operator:matrix")).thenReturn("fresh-token");
    when(matrixSynapseService.removeUserFromRoom(
            "!room:matrix", "@requester:matrix", "fresh-token"))
        .thenReturn(true);

    service.process(9L);

    verify(repository).delete(task);
  }

  private CaseHandoverMatrixRepairTask powerRaiseTask() {
    return CaseHandoverMatrixRepairTask.builder()
        .id(11L)
        .action(CaseHandoverMatrixRepairAction.POWER_RAISE)
        .roomId("!room:matrix")
        .memberId("@requester:matrix")
        .sessionId(123L)
        .requesterConsultantId("requester")
        .build();
  }

  private de.caritas.cob.userservice.api.model.Session sessionOwnedBy(String consultantId) {
    var owner = new de.caritas.cob.userservice.api.model.Consultant();
    owner.setId(consultantId);
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setConsultant(owner);
    return session;
  }

  @Test
  void stagePowerRaisePersistsATaskInTheCallersTransaction() {
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.POWER_RAISE, "!room:matrix", "@requester:matrix"))
        .thenReturn(java.util.Optional.empty());
    when(repository.saveAndFlush(org.mockito.ArgumentMatchers.any()))
        .thenAnswer(
            invocation -> {
              CaseHandoverMatrixRepairTask saved = invocation.getArgument(0);
              saved.setId(42L);
              return saved;
            });

    var staged = service.stagePowerRaise("!room:matrix", "@requester:matrix", 123L, "requester");

    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository).saveAndFlush(captor.capture());
    assertThat(captor.getValue().getAction()).isEqualTo(CaseHandoverMatrixRepairAction.POWER_RAISE);
    assertThat(captor.getValue().getMemberId()).isEqualTo("@requester:matrix");
    assertThat(captor.getValue().getRequesterConsultantId()).isEqualTo("requester");
    assertThat(staged.id()).isEqualTo(42L);
    // No REQUIRES_NEW transaction: the row must share the takeover's fate.
    verify(transactionManager, org.mockito.Mockito.never()).getTransaction(any());
  }

  @Test
  void stagePowerRaiseReactivatesAnExistingTaskWithANewGeneration() {
    var existing = powerRaiseTask();
    existing.setAttemptCount(7);
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.POWER_RAISE, "!room:matrix", "@requester:matrix"))
        .thenReturn(java.util.Optional.of(existing));
    when(repository.saveAndFlush(existing)).thenReturn(existing);

    var staged = service.stagePowerRaise("!room:matrix", "@requester:matrix", 123L, "requester");

    assertThat(existing.getAttemptCount()).isZero();
    assertThat(staged.generation()).isEqualTo(existing.getGeneration());
    assertThat(existing.getGeneration()).isEqualTo(1L);
  }

  @Test
  void processPowerRaiseRetriesTheRaiseAndDeletesTheTaskOnSuccess() {
    var task = powerRaiseTask();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(sessionRepository.findByIdForUpdate(123L))
        .thenReturn(Optional.of(sessionOwnedBy("requester")));
    when(matrixSynapseService.makeRoomAdmin("!room:matrix", "@requester:matrix")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).makeRoomAdmin("!room:matrix", "@requester:matrix");
    verify(repository).delete(task);
  }

  @Test
  void processPowerRaiseKeepsTheTaskWhileTheRaiseStillFails() {
    var task = powerRaiseTask();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(sessionRepository.findByIdForUpdate(123L))
        .thenReturn(Optional.of(sessionOwnedBy("requester")));
    when(matrixSynapseService.makeRoomAdmin("!room:matrix", "@requester:matrix")).thenReturn(false);

    service.process(11L);

    assertThat(task.getAttemptCount()).isEqualTo(1);
    verify(repository, org.mockito.Mockito.never()).delete(task);
  }

  @Test
  void processPowerRaiseDropsTheTaskWhenAnotherCounsellorOwnsTheCaseNow() {
    var task = powerRaiseTask();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(sessionRepository.findByIdForUpdate(123L))
        .thenReturn(Optional.of(sessionOwnedBy("someone-else")));

    service.process(11L);

    verify(matrixSynapseService, org.mockito.Mockito.never()).makeRoomAdmin(any(), any());
    verify(repository).delete(task);
  }

  @Test
  void processRetainsFailedTaskForBackedOffRetry() {
    var task =
        CaseHandoverMatrixRepairTask.builder()
            .id(9L)
            .action(CaseHandoverMatrixRepairAction.JOIN)
            .roomId("!room:matrix")
            .memberId("@requester:matrix")
            .sessionId(123L)
            .requesterConsultantId("requester")
            .build();
    when(repository.findById(9L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(9L)).thenReturn(Optional.of(task));
    when(handoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(
            java.util.List.of(
                CaseHandoverRequest.builder()
                    .status(CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT)
                    .build()));
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("fresh-token");
    when(matrixSynapseService.joinRoom("!room:matrix", "fresh-token")).thenReturn(false);

    service.process(9L);

    assertThat(task.getAttemptCount()).isEqualTo(1);
    assertThat(task.getLastAttemptAt()).isEqualTo(LocalDateTime.parse("2026-09-14T10:00:00"));
    verify(repository).save(task);
  }

  @Test
  void staleRemovalTaskCannotRevokeANewerActiveGrant() {
    var task =
        CaseHandoverMatrixRepairTask.builder()
            .id(10L)
            .action(CaseHandoverMatrixRepairAction.REMOVE)
            .roomId("!room:matrix")
            .memberId("@requester:matrix")
            .sessionId(123L)
            .requesterConsultantId("requester")
            .operatorId("@operator:matrix")
            .build();
    when(repository.findById(10L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(10L)).thenReturn(Optional.of(task));
    when(handoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(
            java.util.List.of(
                CaseHandoverRequest.builder().status(CaseHandoverRequest.Status.GRANTED).build()));

    service.process(10L);

    verify(matrixSynapseService, org.mockito.Mockito.never())
        .removeUserFromRoom(any(), any(), any());
    verify(repository).delete(task);
  }

  private CaseHandoverMatrixRepairTask supervisionRemoval() {
    return CaseHandoverMatrixRepairTask.builder()
        .id(11L)
        .action(CaseHandoverMatrixRepairAction.REMOVE)
        .roomId("!side:matrix")
        .memberId("@sup:matrix")
        .sessionId(123L)
        .requesterConsultantId(CaseHandoverMatrixRepairService.SUPERVISION_REMOVAL_REQUESTER)
        .operatorId("@creator:matrix")
        .build();
  }

  // --- ORISO-Frontend#2386: a supervisor whose client-room invite was rate-limited ---

  private static final de.caritas.cob.userservice.api.adapters.matrix.MatrixRoomClient.QuietInvite
      INVITED = de.caritas.cob.userservice.api.adapters.matrix.MatrixRoomClient.QuietInvite.INVITED;

  private CaseHandoverMatrixRepairTask supervisorObservation() {
    return CaseHandoverMatrixRepairTask.builder()
        .id(12L)
        .action(CaseHandoverMatrixRepairAction.OBSERVE)
        .roomId("!client:matrix")
        .memberId("@sup:matrix")
        .sessionId(123L)
        .requesterConsultantId(CaseHandoverMatrixRepairService.SUPERVISION_OBSERVE_REQUESTER)
        .operatorId("@counsellor:matrix")
        .build();
  }

  private CaseHandoverMatrixRepairTask processing(CaseHandoverMatrixRepairTask task) {
    when(repository.findById(task.getId())).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(task.getId())).thenReturn(Optional.of(task));
    return task;
  }

  /** The active supervision rows of the session name this side room. */
  private void activeSupervisionUses(String sideRoomId) {
    var supervision = new SessionSupervisor();
    supervision.setMatrixRoomId(sideRoomId);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(123L))
        .thenReturn(List.of(supervision));
  }

  private void clientRoomIs(String roomId, String ownerMatrixId) {
    var owner = new Consultant();
    owner.setMatrixUserId(ownerMatrixId);
    var session = new Session();
    session.setMatrixRoomId(roomId);
    session.setConsultant(owner);
    when(sessionRepository.findById(123L)).thenReturn(Optional.of(session));
  }

  private void supervisorActive(Boolean first, Boolean... next) {
    when(sessionSupervisorRepository
            .existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserIdAndSupervisorConsultantDeletionImmediateFalse(
                123L, "@sup:matrix"))
        .thenReturn(first, next);
  }

  /** The supervision REMOVE task the observation handed the room to, if any. */
  private Optional<CaseHandoverMatrixRepairTask> handedOverRemoval() {
    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository, org.mockito.Mockito.atLeast(0)).save(captor.capture());
    return captor.getAllValues().stream()
        .filter(saved -> saved.getAction() == CaseHandoverMatrixRepairAction.REMOVE)
        .findFirst();
  }

  private void assertHandedOverToRemoval() {
    var removal = handedOverRemoval();
    assertThat(removal).as("a supervision REMOVE task for the client room").isPresent();
    assertThat(removal.get().getRoomId()).isEqualTo("!client:matrix");
    assertThat(removal.get().getMemberId()).isEqualTo("@sup:matrix");
    assertThat(removal.get().getOperatorId()).isEqualTo("@counsellor:matrix");
    assertThat(removal.get().getRequesterConsultantId())
        .isEqualTo(CaseHandoverMatrixRepairService.SUPERVISION_REMOVAL_REQUESTER);
  }

  @Test
  void enqueueSupervisorObservationWritesInTheCallersTransactionWhenThereIsOne() {
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.OBSERVE, "!client:matrix", "@sup:matrix"))
        .thenReturn(Optional.empty());
    org.springframework.transaction.support.TransactionSynchronizationManager
        .setActualTransactionActive(true);
    try {
      service.enqueueSupervisorObservation(
          "!client:matrix", "@sup:matrix", 123L, "@counsellor:matrix");
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .setActualTransactionActive(false);
    }

    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository).save(captor.capture());
    // Same transaction as the supervision row: no separate commit the worker could see first.
    verify(repository, org.mockito.Mockito.never()).saveAndFlush(any());
    verify(transactionManager, org.mockito.Mockito.never()).getTransaction(any());
    assertThat(captor.getValue().getAction()).isEqualTo(CaseHandoverMatrixRepairAction.OBSERVE);
    assertThat(captor.getValue().getRoomId()).isEqualTo("!client:matrix");
    assertThat(captor.getValue().getMemberId()).isEqualTo("@sup:matrix");
    assertThat(captor.getValue().getOperatorId()).isEqualTo("@counsellor:matrix");
    assertThat(captor.getValue().getRequesterConsultantId())
        .isEqualTo(CaseHandoverMatrixRepairService.SUPERVISION_OBSERVE_REQUESTER);
  }

  @Test
  void enqueueSupervisorObservationCommitsOnItsOwnWithoutACallerTransaction() {
    service.enqueueSupervisorObservation(
        "!client:matrix", "@sup:matrix", 123L, "@counsellor:matrix");

    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository).saveAndFlush(captor.capture());
    assertThat(captor.getValue().getAction()).isEqualTo(CaseHandoverMatrixRepairAction.OBSERVE);
  }

  @Test
  void observationInvitesAnActiveSupervisorReadOnlyAndJoinsThem() {
    var task = processing(supervisorObservation());
    supervisorActive(true, true);
    when(matrixSynapseService.loginAsUserAccessToken("@counsellor:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.inviteObserverQuietly("!client:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(INVITED);
    when(matrixSynapseService.setUserPowerLevelQuietly(
            "!client:matrix", "@sup:matrix", 10, "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!client:matrix", "tok-sup")).thenReturn(true);

    service.process(12L);

    verify(matrixSynapseService).joinRoom("!client:matrix", "tok-sup");
    verify(repository).delete(task);
    assertThat(handedOverRemoval()).isEmpty();
  }

  @Test
  void observationOfASupervisorWhoIsNoLongerActiveHandsTheRoomToTheSupervisionRemoval() {
    var task = processing(supervisorObservation());
    supervisorActive(false);
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!client:matrix", "@sup:matrix"))
        .thenReturn(Optional.empty());

    service.process(12L);

    // No invite; the removal task kicks (retracting any invite from an earlier attempt) and
    // restores a supervisor who is added again meanwhile.
    verify(matrixSynapseService, org.mockito.Mockito.never())
        .inviteObserverQuietly(any(), any(), any());
    verify(matrixSynapseService, org.mockito.Mockito.never()).leaveRoom(any(), any());
    assertHandedOverToRemoval();
    verify(repository).delete(task);
  }

  @Test
  void observationStaysQueuedWhileMatrixStillRateLimitsTheInvite() {
    var task = processing(supervisorObservation());
    supervisorActive(true, true);
    when(matrixSynapseService.loginAsUserAccessToken("@counsellor:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.inviteObserverQuietly("!client:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(
            de.caritas.cob.userservice.api.adapters.matrix.MatrixRoomClient.QuietInvite
                .RATE_LIMITED);

    service.process(12L);

    verify(matrixSynapseService, org.mockito.Mockito.never())
        .setUserPowerLevelQuietly(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any());
    verify(matrixSynapseService, org.mockito.Mockito.never()).joinRoom(any(), any());
    verify(repository, org.mockito.Mockito.never()).delete(any());
    assertThat(task.getAttemptCount()).isEqualTo(1);
  }

  @Test
  void observationStaysQueuedWhenObserverPowerCannotBeSet() {
    var task = processing(supervisorObservation());
    supervisorActive(true, true);
    when(matrixSynapseService.loginAsUserAccessToken("@counsellor:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.inviteObserverQuietly("!client:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(INVITED);
    when(matrixSynapseService.setUserPowerLevelQuietly(
            "!client:matrix", "@sup:matrix", 10, "tok-op"))
        .thenReturn(false);

    service.process(12L);

    // Never join, and never complete, without verified read-only power.
    verify(matrixSynapseService, org.mockito.Mockito.never()).joinRoom(any(), any());
    verify(repository, org.mockito.Mockito.never()).delete(any());
    assertThat(task.getAttemptCount()).isEqualTo(1);
  }

  @Test
  void observationHandsOverToRemovalWhenTheSupervisorIsRemovedAfterAFailedJoin() {
    var task = processing(supervisorObservation());
    supervisorActive(true, false);
    when(matrixSynapseService.loginAsUserAccessToken("@counsellor:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.inviteObserverQuietly("!client:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(INVITED);
    when(matrixSynapseService.setUserPowerLevelQuietly(
            "!client:matrix", "@sup:matrix", 10, "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!client:matrix", "tok-sup")).thenReturn(false);
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!client:matrix", "@sup:matrix"))
        .thenReturn(Optional.empty());

    service.process(12L);

    // The invite went out before the removal: the removal task now owns retracting it.
    assertHandedOverToRemoval();
    verify(repository).delete(task);
  }

  @Test
  void observationHandsOverToRemovalWhenTheSupervisorWasRemovedDuringTheJoin() {
    var task = processing(supervisorObservation());
    supervisorActive(true, false);
    when(matrixSynapseService.loginAsUserAccessToken("@counsellor:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.inviteObserverQuietly("!client:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(INVITED);
    when(matrixSynapseService.setUserPowerLevelQuietly(
            "!client:matrix", "@sup:matrix", 10, "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!client:matrix", "tok-sup")).thenReturn(true);
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!client:matrix", "@sup:matrix"))
        .thenReturn(Optional.empty());

    service.process(12L);

    // Never keep a client-room membership on the strength of the check before the join; the
    // removal task kicks and restores a supervisor who was re-added meanwhile.
    verify(matrixSynapseService, org.mockito.Mockito.never()).leaveRoom(any(), any());
    assertHandedOverToRemoval();
    verify(repository).delete(task);
  }

  @Test
  void cancelPendingRemovalsDeletesTheSupervisionKicksOfThatSupervisorAndSession() {
    service.cancelPendingRemovals(123L, "@sup:matrix");

    verify(repository)
        .deleteByActionAndRequesterConsultantIdAndSessionIdAndMemberId(
            CaseHandoverMatrixRepairAction.REMOVE,
            CaseHandoverMatrixRepairService.SUPERVISION_REMOVAL_REQUESTER,
            123L,
            "@sup:matrix");
  }

  @Test
  void staleSupervisionRemovalNeverKicksASupervisorWhoIsActiveAgain() {
    var task = supervisionRemoval();
    activeSupervisionUses("!side:matrix");
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(sessionSupervisorRepository
            .existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserIdAndSupervisorConsultantDeletionImmediateFalse(
                123L, "@sup:matrix"))
        .thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService, org.mockito.Mockito.never())
        .removeUserFromRoom(any(), any(), any());
    verify(matrixSynapseService, org.mockito.Mockito.never()).leaveRoom(any(), any());
    verify(repository).delete(task);
  }

  @Test
  void supervisorReAddedDuringRemovalIsInvitedAndJoinedAgainAfterTheKick() throws Exception {
    var task = supervisionRemoval();
    activeSupervisionUses("!side:matrix");
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(sessionSupervisorRepository
            .existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserIdAndSupervisorConsultantDeletionImmediateFalse(
                123L, "@sup:matrix"))
        .thenReturn(false, false, true);
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!side:matrix", "tok-sup")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).inviteUserToRoom("!side:matrix", "@sup:matrix", "tok-op");
    verify(matrixSynapseService).joinRoom("!side:matrix", "tok-sup");
    verify(repository).delete(task);
  }

  @Test
  void supervisionRemovalLeavesWithTheSupervisorsOwnTokenWhenTheOperatorCannotKick() {
    var task = supervisionRemoval();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(false);
    when(matrixSynapseService.isOutOfRoom("!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(false));
    when(matrixSynapseService.leaveRoom("!side:matrix", "tok-sup")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).leaveRoom("!side:matrix", "tok-sup");
    verify(repository).delete(task);
  }

  @Test
  void supervisionRemovalCompletesWithTheSupervisorsOwnTokenWhenTheOperatorTokenIsUnavailable() {
    var task = supervisionRemoval();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn(null);
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.isOutOfRoom("!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(false));
    when(matrixSynapseService.leaveRoom("!side:matrix", "tok-sup")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService, org.mockito.Mockito.never())
        .removeUserFromRoom(any(), any(), any());
    verify(matrixSynapseService).leaveRoom("!side:matrix", "tok-sup");
    verify(repository).delete(task);
  }

  @Test
  void supervisionRemovalStaysQueuedWhileAnOpenInviteRemains() {
    // A deferred observation may have invited the supervisor (ORISO-Frontend#2386). Joined
    // members do not list an invite, so the removal must read the member state instead.
    var task = supervisionRemoval();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(false);
    when(matrixSynapseService.isOutOfRoom("!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(false));
    when(matrixSynapseService.leaveRoom("!side:matrix", "tok-sup")).thenReturn(false);

    service.process(11L);

    verify(matrixSynapseService, org.mockito.Mockito.never()).getRoomMembers(any());
    verify(repository, org.mockito.Mockito.never()).delete(any());
    assertThat(task.getAttemptCount()).isEqualTo(1);
  }

  @Test
  void supervisionRemovalCompletesOnceTheMemberStateShowsThemOut() {
    var task = supervisionRemoval();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(false);
    when(matrixSynapseService.isOutOfRoom("!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(true));

    service.process(11L);

    verify(repository).delete(task);
  }

  @Test
  void joinRepairRemovesMembershipWhenAccessExpiresDuringJoin() {
    var task =
        CaseHandoverMatrixRepairTask.builder()
            .id(11L)
            .action(CaseHandoverMatrixRepairAction.JOIN)
            .roomId("!room:matrix")
            .memberId("@requester:matrix")
            .sessionId(123L)
            .requesterConsultantId("requester")
            .build();
    var active = CaseHandoverRequest.builder().status(CaseHandoverRequest.Status.GRANTED).build();
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    when(handoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(java.util.List.of(active), java.util.List.of());
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("fresh-token");
    when(matrixSynapseService.joinRoom("!room:matrix", "fresh-token")).thenReturn(true);
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(java.util.List.of("@requester:matrix")));
    when(matrixSynapseService.leaveRoom("!room:matrix", "fresh-token")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).leaveRoom("!room:matrix", "fresh-token");
    verify(repository).delete(task);
  }

  @Test
  void staleWorkerResultCannotDeleteAReactivatedGeneration() {
    var reactivated =
        CaseHandoverMatrixRepairTask.builder().id(12L).generation(2).attemptCount(0).build();
    when(repository.findByIdForUpdate(12L)).thenReturn(Optional.of(reactivated));

    service.recordResult(12L, 1, true);

    verify(repository, org.mockito.Mockito.never()).delete(any());
    verify(repository, org.mockito.Mockito.never()).save(any());
  }

  @Test
  void enqueueLeavesQueuesOneDurableTaskPerRoomInsideTheCallersTransaction() {
    when(repository.findByActionAndMemberId(CaseHandoverMatrixRepairAction.LEAVE, "@mover:matrix"))
        .thenReturn(java.util.List.of());

    int queued =
        service.enqueueLeaves(
            "@mover:matrix",
            "mover",
            java.util.List.of(
                new CaseHandoverMatrixRepairService.RoomRef(1L, "!a:matrix"),
                new CaseHandoverMatrixRepairService.RoomRef(2L, "!b:matrix"),
                new CaseHandoverMatrixRepairService.RoomRef(3L, "!a:matrix")));

    assertThat(queued).isEqualTo(2);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Iterable<CaseHandoverMatrixRepairTask>> saved =
        ArgumentCaptor.forClass(Iterable.class);
    verify(repository).saveAll(saved.capture());
    assertThat(saved.getValue())
        .extracting(
            CaseHandoverMatrixRepairTask::getAction,
            CaseHandoverMatrixRepairTask::getRoomId,
            CaseHandoverMatrixRepairTask::getMemberId,
            CaseHandoverMatrixRepairTask::getSessionId,
            CaseHandoverMatrixRepairTask::getRequesterConsultantId,
            CaseHandoverMatrixRepairTask::getOperatorId)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                CaseHandoverMatrixRepairAction.LEAVE,
                "!a:matrix",
                "@mover:matrix",
                1L,
                "mover",
                null),
            org.assertj.core.groups.Tuple.tuple(
                CaseHandoverMatrixRepairAction.LEAVE,
                "!b:matrix",
                "@mover:matrix",
                2L,
                "mover",
                null));
    // A REQUIRES_NEW write would outlive a rolled-back move and kick the counsellor out anyway.
    verify(repository, org.mockito.Mockito.never())
        .saveAndFlush(any(CaseHandoverMatrixRepairTask.class));
  }

  @Test
  void enqueueLeavesReactivatesAnExhaustedTaskOfAnEarlierMove() {
    var exhausted =
        CaseHandoverMatrixRepairTask.builder()
            .id(5L)
            .action(CaseHandoverMatrixRepairAction.LEAVE)
            .roomId("!a:matrix")
            .memberId("@mover:matrix")
            .sessionId(1L)
            .requesterConsultantId("mover")
            .attemptCount(100)
            .generation(2)
            .lastAttemptAt(LocalDateTime.parse("2026-09-13T09:00:00"))
            .createDate(LocalDateTime.parse("2026-09-13T08:00:00"))
            .build();
    when(repository.findByActionAndMemberId(CaseHandoverMatrixRepairAction.LEAVE, "@mover:matrix"))
        .thenReturn(java.util.List.of(exhausted));

    int queued =
        service.enqueueLeaves(
            "@mover:matrix",
            "mover",
            java.util.List.of(new CaseHandoverMatrixRepairService.RoomRef(1L, "!a:matrix")));

    assertThat(queued).isEqualTo(1);
    assertThat(exhausted.getAttemptCount()).isZero();
    assertThat(exhausted.getLastAttemptAt()).isNull();
    assertThat(exhausted.getGeneration()).isEqualTo(3);
    assertThat(exhausted.getCreateDate()).isEqualTo(LocalDateTime.parse("2026-09-14T10:00:00"));
    verify(repository).save(exhausted);
  }

  @Test
  void cancelPendingLeavesDropsOnlyTheMembersLeavesInThatTenant() {
    service.cancelPendingLeavesInTenant("@mover:matrix", 8L);

    verify(repository)
        .deleteByActionAndMemberIdInTenant(
            CaseHandoverMatrixRepairAction.LEAVE, "@mover:matrix", 8L);
  }

  @Test
  void processLeaveMakesTheMemberLeaveWithTheirOwnTokenEvenWhileAnEarlierGrantIsActive() {
    var task = leaveTask(11L);
    when(repository.findById(11L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.of(task));
    // An earlier co-access grant would make a REMOVE task a no-op. The move ends it.
    org.mockito.Mockito.lenient()
        .when(
            handoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
                123L, "mover"))
        .thenReturn(
            java.util.List.of(
                CaseHandoverRequest.builder().status(CaseHandoverRequest.Status.GRANTED).build()));
    when(matrixSynapseService.loginAsUserAccessToken("@mover:matrix")).thenReturn("own-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(java.util.List.of("@mover:matrix", "@colleague:matrix")));
    when(matrixSynapseService.ensureAdminHoldsRoomPower(
            "!room:matrix", "@mover:matrix", "own-token"))
        .thenReturn(true);
    when(matrixSynapseService.leaveRoom("!room:matrix", "own-token")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).leaveRoom("!room:matrix", "own-token");
    verify(repository).delete(task);
  }

  @Test
  void processLeaveIsDoneWhenTheMemberIsNotInTheRoomAnymore() {
    var task = leaveTask(12L);
    when(repository.findById(12L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(12L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@mover:matrix")).thenReturn("own-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(java.util.List.of("@colleague:matrix")));

    service.process(12L);

    verify(matrixSynapseService, org.mockito.Mockito.never()).leaveRoom(any(), any());
    verify(repository).delete(task);
  }

  @Test
  void processLeaveKeepsTheTaskForRetryWhileMatrixRefusesTheLeave() {
    var task = leaveTask(13L);
    when(repository.findById(13L)).thenReturn(Optional.of(task));
    when(repository.findByIdForUpdate(13L)).thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@mover:matrix")).thenReturn("own-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(java.util.List.of("@mover:matrix")));
    when(matrixSynapseService.ensureAdminHoldsRoomPower(
            "!room:matrix", "@mover:matrix", "own-token"))
        .thenReturn(true);
    when(matrixSynapseService.leaveRoom("!room:matrix", "own-token")).thenReturn(false);

    service.process(13L);

    assertThat(task.getAttemptCount()).isEqualTo(1);
    verify(repository).save(task);
    verify(repository, org.mockito.Mockito.never()).delete(task);
  }

  /** #1421 finding 4: a revocation that is given up must not fail silently. */
  @Test
  void aLeaveThatUsedItsLastAttemptIsLoggedAsWarningWithoutPersonalDataAndCounted() {
    var task = leaveTask(21L);
    task.setAttemptCount(99);
    when(repository.findByIdForUpdate(21L)).thenReturn(Optional.of(task));
    var logs =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(CaseHandoverMatrixRepairService.class);
    logs.start();
    logger.addAppender(logs);
    try {
      service.recordResult(21L, 0, false);
    } finally {
      logger.detachAppender(logs);
    }

    assertThat(task.getAttemptCount()).isEqualTo(100);
    assertThat(meters.counter("userservice.matrix.leave.exhausted").count()).isEqualTo(1.0);
    assertThat(logs.list)
        .filteredOn(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
        .singleElement()
        .satisfies(
            event -> {
              var message = event.getFormattedMessage();
              assertThat(message).contains("123").contains("100");
              // Neither the chat account, nor the room, nor the counsellor's id.
              assertThat(message)
                  .doesNotContain("@mover:matrix")
                  .doesNotContain("!room:matrix")
                  .doesNotContain("mover");
            });
  }

  @Test
  void aLeaveThatStillHasAttemptsLeftIsNeitherWarnedAboutNorCounted() {
    var task = leaveTask(22L);
    task.setAttemptCount(98);
    when(repository.findByIdForUpdate(22L)).thenReturn(Optional.of(task));

    service.recordResult(22L, 0, false);

    assertThat(task.getAttemptCount()).isEqualTo(99);
    assertThat(meters.find("userservice.matrix.leave.exhausted").counter()).isNull();
  }

  @Test
  void aSucceededLeaveIsNotCounted() {
    var task = leaveTask(23L);
    task.setAttemptCount(99);
    when(repository.findByIdForUpdate(23L)).thenReturn(Optional.of(task));

    service.recordResult(23L, 0, true);

    assertThat(meters.find("userservice.matrix.leave.exhausted").counter()).isNull();
  }

  @Test
  void anExhaustedTaskOfAnotherActionIsNotCountedAsAFailedRevocation() {
    var task = leaveTask(24L);
    task.setAction(CaseHandoverMatrixRepairAction.JOIN);
    task.setAttemptCount(99);
    when(repository.findByIdForUpdate(24L)).thenReturn(Optional.of(task));

    service.recordResult(24L, 0, false);

    assertThat(meters.find("userservice.matrix.leave.exhausted").counter()).isNull();
  }

  private static CaseHandoverMatrixRepairTask leaveTask(long id) {
    return CaseHandoverMatrixRepairTask.builder()
        .id(id)
        .action(CaseHandoverMatrixRepairAction.LEAVE)
        .roomId("!room:matrix")
        .memberId("@mover:matrix")
        .sessionId(123L)
        .requesterConsultantId("mover")
        .build();
  }

  @Test
  void staleRemovalNeverKicksAFormerOwnerWhoOwnsTheCaseAgain() {
    var task = processing(supervisionRemoval());
    activeSupervisionUses("!side:matrix");
    when(sessionRepository.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
            123L, "@sup:matrix"))
        .thenReturn(true);

    service.process(11L);

    org.mockito.Mockito.verifyNoInteractions(matrixSynapseService);
    verify(repository).delete(task);
  }

  @Test
  void formerOwnerWhoTakesTheCaseBackDuringTheRemovalIsJoinedAgain() throws Exception {
    var task = processing(supervisionRemoval());
    activeSupervisionUses("!side:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(sessionRepository.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
            123L, "@sup:matrix"))
        .thenReturn(false, false, true);
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!side:matrix", "tok-sup")).thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).joinRoom("!side:matrix", "tok-sup");
    verify(repository).delete(task);
  }

  /**
   * The run outlived its scheduler lease: another instance removed the member for a newer handover
   * and deleted the task, and only then does the late restore of this run let the member back in.
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void formerOwnerWhoHandsTheCaseOnDuringTheRestoreIsQueuedForRemovalAgain(boolean joinConfirmed)
      throws Exception {
    activeSupervisionUses("!side:matrix");
    when(repository.findById(11L)).thenReturn(Optional.of(supervisionRemoval()));
    when(repository.findByIdForUpdate(11L)).thenReturn(Optional.empty());
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.empty());
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(sessionRepository.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
            123L, "@sup:matrix"))
        .thenReturn(false, false, true, false);
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!side:matrix", "tok-sup")).thenReturn(joinConfirmed);

    service.process(11L);

    verify(matrixSynapseService).joinRoom("!side:matrix", "tok-sup");
    var removal = handedOverRemoval();
    assertThat(removal).as("a new durable removal of the former owner").isPresent();
    assertThat(removal.get().getId()).isNull();
    assertThat(removal.get().getRoomId()).isEqualTo("!side:matrix");
    assertThat(removal.get().getMemberId()).isEqualTo("@sup:matrix");
    assertThat(removal.get().getSessionId()).isEqualTo(123L);
    assertThat(removal.get().getRequesterConsultantId())
        .isEqualTo(CaseHandoverMatrixRepairService.SUPERVISION_REMOVAL_REQUESTER);
  }

  @Test
  void removalIsNotDeletedWhenTheCaseIsHandedOnDuringTheRestore() {
    var task = processing(supervisionRemoval());
    activeSupervisionUses("!side:matrix");
    when(repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.REMOVE, "!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(task));
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(sessionRepository.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
            123L, "@sup:matrix"))
        .thenReturn(false, false, true, false);
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom("!side:matrix", "tok-sup")).thenReturn(true);

    service.process(11L);

    verify(repository, org.mockito.Mockito.never()).delete(any());
    assertThat(task.getGeneration()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void formerOwnerWhoTakesTheCaseBackDuringTheSelfLeaveIsLetInByTheAdmin(boolean letIn) {
    var task = processing(supervisionRemoval());
    activeSupervisionUses("!side:matrix");
    clientRoomIs("!client:matrix", "@sup:matrix");
    takesTheCaseBackDuringTheSelfLeave();
    when(matrixSynapseService.getRoomMembers("!side:matrix"))
        .thenReturn(Optional.of(List.of("@sup:matrix", "@other:matrix")));
    when(matrixSynapseService.forceJoinUserToRoom(
            "!side:matrix", "@sup:matrix", List.of("@other:matrix")))
        .thenReturn(letIn);

    service.process(11L);

    var order = org.mockito.Mockito.inOrder(matrixSynapseService);
    order.verify(matrixSynapseService).leaveRoom("!side:matrix", "tok-sup");
    order
        .verify(matrixSynapseService)
        .forceJoinUserToRoom("!side:matrix", "@sup:matrix", List.of("@other:matrix"));
    verify(repository, org.mockito.Mockito.times(letIn ? 1 : 0)).delete(task);
    assertThat(task.getAttemptCount()).isEqualTo(letIn ? 0 : 1);
  }

  @Test
  void formerOwnerWhoOwnsTheCaseAgainStillLeavesTheRoomOfAnEndedSupervision() {
    var task = processing(supervisionRemoval());
    clientRoomIs("!client:matrix", "@sup:matrix");
    activeSupervisionUses("!newside:matrix");
    when(sessionRepository.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
            123L, "@sup:matrix"))
        .thenReturn(true);
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).removeUserFromRoom("!side:matrix", "@sup:matrix", "tok-op");
    assertNobodyWasLetIn();
    verify(repository).delete(task);
  }

  /** Removals are queued for every side room of the case, also for one the member never joined. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void takingTheCaseBackNeverOpensTheRoomOfAnEndedSupervisionToSomebodyWhoWasNeverInIt(
      boolean operatorHasToken) {
    var task = processing(supervisionRemoval());
    clientRoomIs("!client:matrix", "@sup:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix"))
        .thenReturn(operatorHasToken ? "tok-op" : null);
    when(matrixSynapseService.isOutOfRoom("!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(true));
    var ownsTheCase =
        when(
            sessionRepository
                .existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
                    123L, "@sup:matrix"));
    if (operatorHasToken) {
      ownsTheCase.thenReturn(false, false, true);
    } else {
      ownsTheCase.thenReturn(false, true);
    }

    service.process(11L);

    assertNobodyWasLetIn();
    verify(repository).delete(task);
  }

  @Test
  void activeSupervisorStillLeavesAFormerClientRoomOfTheCase() {
    var task = processing(clientRoomRemoval());
    clientRoomIs("!newclient:matrix", "@owner:matrix");
    activeSupervisionUses("!side:matrix");
    supervisorActive(true);
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn("tok-op");
    when(matrixSynapseService.removeUserFromRoom("!client:matrix", "@sup:matrix", "tok-op"))
        .thenReturn(true);

    service.process(11L);

    verify(matrixSynapseService).removeUserFromRoom("!client:matrix", "@sup:matrix", "tok-op");
    assertNobodyWasLetIn();
    verify(repository).delete(task);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void reAddedSupervisorWhoCannotReturnToTheClientRoomIsHandedToTheObservation(
      boolean operatorHasToken) {
    var task = processing(clientRoomRemoval());
    clientRoomIs("!client:matrix", "@owner:matrix");
    kickedOrLeavesTheClientRoom(operatorHasToken);
    supervisorActive(false, false, true);

    service.process(11L);

    verify(matrixSynapseService, org.mockito.Mockito.never())
        .forceJoinUserToRoom(any(), any(), any());
    var captor = ArgumentCaptor.forClass(CaseHandoverMatrixRepairTask.class);
    verify(repository).saveAndFlush(captor.capture());
    var observation = captor.getValue();
    assertThat(observation.getAction()).isEqualTo(CaseHandoverMatrixRepairAction.OBSERVE);
    assertThat(observation.getRoomId()).isEqualTo("!client:matrix");
    assertThat(observation.getMemberId()).isEqualTo("@sup:matrix");
    assertThat(observation.getSessionId()).isEqualTo(123L);
    assertThat(observation.getOperatorId()).isEqualTo("@owner:matrix");
    verify(repository).delete(task);
  }

  @Test
  void theOwnerIsNeverMadeAReadOnlyObserverOfTheirOwnClientRoom() {
    var task = processing(clientRoomRemoval());
    clientRoomIs("!client:matrix", "@sup:matrix");
    kickedOrLeavesTheClientRoom(false);
    supervisorActive(false, false, true);

    service.process(11L);

    verify(matrixSynapseService, org.mockito.Mockito.never())
        .forceJoinUserToRoom(any(), any(), any());
    verify(repository, org.mockito.Mockito.never()).saveAndFlush(any());
    verify(repository, org.mockito.Mockito.never()).delete(any());
    assertThat(task.getAttemptCount()).isEqualTo(1);
  }

  private CaseHandoverMatrixRepairTask clientRoomRemoval() {
    var task = supervisionRemoval();
    task.setRoomId("!client:matrix");
    return task;
  }

  private void kickedOrLeavesTheClientRoom(boolean operatorHasToken) {
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix"))
        .thenReturn(operatorHasToken ? "tok-op" : null);
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    if (operatorHasToken) {
      when(matrixSynapseService.removeUserFromRoom("!client:matrix", "@sup:matrix", "tok-op"))
          .thenReturn(true);
      when(matrixSynapseService.joinRoom("!client:matrix", "tok-sup")).thenReturn(false);
    } else {
      when(matrixSynapseService.isOutOfRoom("!client:matrix", "@sup:matrix"))
          .thenReturn(Optional.of(false));
      when(matrixSynapseService.leaveRoom("!client:matrix", "tok-sup")).thenReturn(true);
    }
  }

  private void assertNobodyWasLetIn() {
    verify(matrixSynapseService, org.mockito.Mockito.never()).joinRoom(any(), any());
    verify(matrixSynapseService, org.mockito.Mockito.never())
        .forceJoinUserToRoom(any(), any(), any());
  }

  /** The operator cannot mint a token, so the member leaves the room on their own. */
  private void takesTheCaseBackDuringTheSelfLeave() {
    when(matrixSynapseService.loginAsUserAccessToken("@creator:matrix")).thenReturn(null);
    when(matrixSynapseService.loginAsUserAccessToken("@sup:matrix")).thenReturn("tok-sup");
    when(matrixSynapseService.isOutOfRoom("!side:matrix", "@sup:matrix"))
        .thenReturn(Optional.of(false));
    when(sessionRepository.existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
            123L, "@sup:matrix"))
        .thenReturn(false, false, true);
    when(matrixSynapseService.leaveRoom("!side:matrix", "tok-sup")).thenReturn(true);
  }
}
