package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.DATABASE;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.USER_CONTENT;
import static java.util.Collections.emptyList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantMobileToken;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantMobileTokenRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

@ExtendWith(MockitoExtension.class)
public class DeleteDatabaseConsultantActionTest {

  @InjectMocks private DeleteDatabaseConsultantAction deleteDatabaseConsultantAction;

  @Mock private ConsultantRepository consultantRepository;

  @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;

  @Mock private SessionSupervisorRepository sessionSupervisorRepository;

  @Mock
  private de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge
      supervisionRoomPurge;

  @Mock private ConsultantMobileTokenRepository consultantMobileTokenRepository;

  @Mock private SessionOwnershipService sessionOwnershipService;

  @Mock private IdentityTombstoneService identityTombstoneService;

  @Mock
  private de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService
      deletionAuditService;

  private final ch.qos.logback.classic.Logger logger =
      (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DeleteDatabaseConsultantAction.class);
  private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

  @BeforeEach
  public void setup() {
    org.mockito.Mockito.lenient()
        .when(supervisionRoomPurge.prepareConsultantDeletion(any(), any()))
        .thenReturn(true);
    // The step deletes the row it loads inside its transaction; equality is by id.
    org.mockito.Mockito.lenient()
        .when(consultantRepository.findById(any()))
        .thenAnswer(
            call -> {
              var managed = new Consultant();
              managed.setId(call.getArgument(0));
              return java.util.Optional.of(managed);
            });
    logAppender.start();
    logger.addAppender(logAppender);
  }

  @AfterEach
  public void tearDown() {
    logger.detachAppender(logAppender);
  }

  @Test
  public void execute_Should_LeaveAnExecutedDeletionLogEntryBySystem_When_consultantIsDeleted() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setTenantId(5L);
    consultant.setDeletionLifecycleState(
        de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState
            .HARD_DELETE_IN_PROGRESS);

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>()));

    var order = inOrder(consultantRepository, deletionAuditService);
    order.verify(consultantRepository).delete(consultant);
    order
        .verify(deletionAuditService)
        .recordAsSystem(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType.CONSULTANT,
            "c-1",
            5L,
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome.EXECUTED);
  }

  /**
   * Keycloak or Matrix failed earlier in the workflow, the row is deleted all the same and cannot
   * be purged again. The log keeps the entry, but must not claim the account is gone (#1525).
   */
  @Test
  public void execute_Should_LogAPartialFailure_When_anEarlierStepOfTheWorkflowFailed() {
    var consultant = new Consultant();
    consultant.setId("c-2");
    consultant.setTenantId(5L);
    consultant.setDeletionLifecycleState(
        de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState
            .HARD_DELETE_IN_PROGRESS);
    var keycloakError =
        DeletionWorkflowError.builder()
            .deletionSourceType(CONSULTANT)
            .deletionTargetType(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.KEYCLOAK)
            .identifier("c-2")
            .reason("Keycloak unreachable")
            .build();

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>(List.of(keycloakError))));

    var order = inOrder(consultantRepository, deletionAuditService);
    order.verify(consultantRepository).delete(consultant);
    order
        .verify(deletionAuditService)
        .recordAsSystem(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType.CONSULTANT,
            "c-2",
            5L,
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome
                .PARTIAL_FAILURE);
  }

  @Test
  public void execute_Should_NotLogADeletion_When_aHalfCreatedAccountIsRolledBack() {
    // RollbackFacade removes a consultant whose creation failed; it never entered the deletion
    // lifecycle, so nobody deleted it and the log must not say SYSTEM did.
    var consultant = new Consultant();
    consultant.setId("c-rollback");

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>()));

    verify(consultantRepository).delete(consultant);
    verify(this.deletionAuditService, never()).recordAsSystem(any(), any(), any(), any());
  }

  @Test
  public void execute_Should_returnEmptyListAndPerformDeletion_When_consultantCanBeDeleted() {
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultantWithId(), emptyList());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(0));
    assertThat(
        logAppender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR), is(false));
  }

  @Test
  public void
      execute_Should_returnEmptyListAndPerformDeletionAndUnassignConsultantFromSession_When_consultantCanBeDeleted() {
    Session session = new Session();
    session.setConsultant(new Consultant());
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultantWithId(), emptyList());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    verify(sessionOwnershipService).clearOwnerFromSessions(any(), any());
    assertThat(workflowErrors, hasSize(0));
    assertThat(
        logAppender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR), is(false));
  }

  @Test
  public void execute_Should_NotLogAnExecutedDeletion_When_theRowCouldNotBeDeleted() {
    doThrow(new RuntimeException()).when(this.consultantRepository).delete(any(Consultant.class));

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultantWithId(), new ArrayList<>()));

    verify(this.deletionAuditService, never()).recordAsSystem(any(), any(), any(), any());
  }

  @Test
  public void execute_Should_returnExpectedWorkflowErrorAndLogError_When_deletionFails() {
    doThrow(new RuntimeException()).when(this.consultantRepository).delete(any(Consultant.class));
    Consultant consultant = new Consultant();
    consultant.setId("consultantId");
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(CONSULTANT));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is("consultantId"));
    assertThat(
        workflowErrors.get(0).getReason(), is("Unable to delete the counsellor in the database"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
    assertThat(
        logAppender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR), is(true));
  }

  @Test
  public void
      execute_Should_returnExpectedWorkflowErrorAndLogError_When_unassignmentOfSessionsFails() {
    doThrow(new RuntimeException())
        .when(this.sessionOwnershipService)
        .clearOwnerFromSessions(any(), any());
    Consultant consultant = new Consultant();
    consultant.setId("consultantId");
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(CONSULTANT));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is("consultantId"));
    assertThat(
        workflowErrors.get(0).getReason(),
        is("Unable to unassign the counsellor from their sessions"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
    assertThat(
        logAppender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR), is(true));
  }

  @Test
  public void execute_Should_deleteSupervisionsAndMobileTokensBeforeConsultant() {
    var consultant = new Consultant();
    consultant.setId("consultant id");
    var mobileToken = new ConsultantMobileToken();
    when(this.consultantMobileTokenRepository.findByConsultant(consultant))
        .thenReturn(List.of(mobileToken));
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    var inOrder =
        inOrder(
            this.supervisionRoomPurge,
            this.sessionSupervisorRepository,
            this.consultantMobileTokenRepository,
            this.consultantRepository);
    // #1117: a side room no other supervision points at is purged before its last rows go.
    inOrder.verify(this.supervisionRoomPurge).prepareConsultantDeletion(eq("consultant id"), any());
    inOrder.verify(this.sessionSupervisorRepository).deleteAllByConsultantId("consultant id");
    inOrder.verify(this.consultantMobileTokenRepository).deleteAll(List.of(mobileToken));
    inOrder.verify(this.consultantRepository).delete(consultant);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  /**
   * #1117: while Synapse has not finished purging a side room that would be left without any row,
   * the counsellor row and their supervision rows stay, so the next deletion run retries.
   */
  @Test
  public void execute_Should_keepConsultantAndSupervisions_When_aSideRoomIsNotPurgedYet() {
    var consultant = new Consultant();
    consultant.setId("consultant id");
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    when(supervisionRoomPurge.prepareConsultantDeletion(eq("consultant id"), any()))
        .thenAnswer(
            call -> {
              List<de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError>
                  errors = call.getArgument(1);
              errors.add(
                  de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError
                      .builder()
                      .deletionSourceType(CONSULTANT)
                      .reason("Supervision side room not purged yet")
                      .build());
              return false;
            });

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    verify(this.sessionSupervisorRepository, never()).deleteAllByConsultantId(any());
    verify(this.consultantRepository, never()).delete(any(Consultant.class));
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  /** One counsellor's failing side-room lookup must not end the whole nightly run. */
  @Test
  public void execute_Should_reportAndKeepTheRow_When_theSideRoomStepThrows() {
    var consultant = new Consultant();
    consultant.setId("consultant id");
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    when(supervisionRoomPurge.prepareConsultantDeletion(eq("consultant id"), any()))
        .thenThrow(new RuntimeException("db hiccup"));

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    verify(this.sessionSupervisorRepository, never()).deleteAllByConsultantId(any());
    verify(this.consultantRepository, never()).delete(any(Consultant.class));
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
    assertThat(
        workflowDTO.getDeletionWorkflowErrors().get(0).getReason(),
        is("Unable to purge the counsellor's supervision side rooms"));
  }

  @Test
  public void execute_Should_reportWorkflowError_When_supervisionDeletionFails() {
    var consultant = new Consultant();
    consultant.setId("consultant id");
    doThrow(new RuntimeException())
        .when(this.sessionSupervisorRepository)
        .deleteAllByConsultantId("consultant id");
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    var workflowErrors = workflowDTO.getDeletionWorkflowErrors();
    assertThat(workflowErrors, hasSize(1));
    assertThat(
        workflowErrors.get(0).getReason(), is("Unable to delete the counsellor's supervisions"));
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(CONSULTANT));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
  }

  /**
   * Drafts and the notification feed are keyed by the consultant and hold counselling content that
   * is not end-to-end encrypted. Deleting the account row while they are still there would orphan
   * them beyond any retry, so the row has to survive a failed cleanup (#983, KDG epic #1010).
   */
  @Test
  public void execute_Should_keepConsultantRow_When_unencryptedContentCleanupFailed() {
    var consultant = new Consultant();
    consultant.setId("consultant id");
    var workflowDTO =
        new ConsultantDeletionWorkflowDTO(
            consultant,
            new ArrayList<>(
                List.of(
                    DeletionWorkflowError.builder()
                        .deletionSourceType(CONSULTANT)
                        .deletionTargetType(USER_CONTENT)
                        .identifier("consultant id")
                        .reason("Could not delete event notifications")
                        .build())));

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    verify(this.consultantRepository, never()).delete(any(Consultant.class));
    verify(this.identityTombstoneService, never()).recordDeletedConsultant(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  /**
   * ORISO-Admin#1489: the username is unique, and a row whose delete failed kept it forever. It is
   * released first, so a failing row delete no longer blocks the name.
   */
  @Test
  public void execute_Should_ReleaseTheUsernameBeforeDeletingTheRow_When_consultantIsHardDeleted() {
    var consultant = consultantInHardDeletion("c-1489");

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>()));

    var order = inOrder(consultantRepository);
    order
        .verify(consultantRepository)
        .releaseUsernameOfDeletedConsultant("c-1489", "deleted:c-1489");
    order.verify(consultantRepository).delete(consultant);
  }

  @Test
  public void execute_Should_ReleaseTheUsername_When_theRowCannotBeDeleted() {
    var consultant = consultantInHardDeletion("c-blocked");
    org.mockito.Mockito.doThrow(new RuntimeException("foreign key"))
        .when(consultantRepository)
        .delete(consultant);
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    verify(consultantRepository)
        .releaseUsernameOfDeletedConsultant("c-blocked", "deleted:c-blocked");
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  @Test
  public void execute_Should_ReleaseTheUsername_When_userContentCleanupFailedAndTheRowIsKept() {
    var consultant = consultantInHardDeletion("c-content");
    var contentError =
        DeletionWorkflowError.builder()
            .deletionSourceType(CONSULTANT)
            .deletionTargetType(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType
                    .USER_CONTENT)
            .identifier("c-content")
            .reason("drafts")
            .build();

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>(List.of(contentError))));

    verify(consultantRepository)
        .releaseUsernameOfDeletedConsultant("c-content", "deleted:c-content");
    verify(consultantRepository, never()).delete(any(Consultant.class));
  }

  @Test
  public void execute_Should_StillDeleteTheRow_When_releasingTheUsernameFails() {
    var consultant = consultantInHardDeletion("c-release-fails");
    org.mockito.Mockito.when(consultantRepository.releaseUsernameOfDeletedConsultant(any(), any()))
        .thenThrow(new RuntimeException("db down"));
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.deleteDatabaseConsultantAction.execute(workflowDTO);

    verify(consultantRepository).delete(consultant);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  @Test
  public void execute_Should_NotTouchTheUsername_When_aHalfCreatedAccountIsRolledBack() {
    var consultant = new Consultant();
    consultant.setId("c-rollback");

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>()));

    verify(consultantRepository, never()).releaseUsernameOfDeletedConsultant(any(), any());
  }

  @Test
  public void execute_Should_KeepTheUsername_When_theMatrixAccountCouldNotBeDeactivated() {
    var consultant = consultantInHardDeletion("c-matrix-failed");
    consultant.setMatrixUserId("@old:matrix.example");
    var matrixError =
        DeletionWorkflowError.builder()
            .deletionSourceType(CONSULTANT)
            .deletionTargetType(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.MATRIX)
            .identifier("@old:matrix.example")
            .reason("deactivation failed")
            .build();

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>(List.of(matrixError))));

    verify(consultantRepository, never()).releaseUsernameOfDeletedConsultant(any(), any());
  }

  @Test
  public void execute_Should_KeepTheUsername_When_theKeycloakAccountCouldNotBeDeleted() {
    var consultant = consultantInHardDeletion("c-keycloak-failed");
    var keycloakError =
        DeletionWorkflowError.builder()
            .deletionSourceType(CONSULTANT)
            .deletionTargetType(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.KEYCLOAK)
            .identifier("c-keycloak-failed")
            .reason("Keycloak unreachable")
            .build();

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>(List.of(keycloakError))));

    verify(consultantRepository, never()).releaseUsernameOfDeletedConsultant(any(), any());
  }

  @Test
  public void execute_Should_ReleaseTheUsername_When_onlyAGroupChatRoomCouldNotBePurged() {
    var consultant = consultantInHardDeletion("c-room-failed");
    consultant.setMatrixUserId("@old:matrix.example");
    var roomError =
        DeletionWorkflowError.builder()
            .deletionSourceType(CONSULTANT)
            .deletionTargetType(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.MATRIX)
            .identifier("!room:matrix.example")
            .reason("Unable to delete Matrix room")
            .build();

    this.deleteDatabaseConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>(List.of(roomError))));

    verify(consultantRepository)
        .releaseUsernameOfDeletedConsultant("c-room-failed", "deleted:c-room-failed");
  }

  private static Consultant consultantInHardDeletion(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(5L);
    consultant.setDeletionLifecycleState(
        de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState
            .HARD_DELETE_IN_PROGRESS);
    return consultant;
  }

  private static Consultant consultantWithId() {
    var consultant = new Consultant();
    consultant.setId("c-test");
    return consultant;
  }
}
