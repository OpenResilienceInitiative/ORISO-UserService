package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_ID_AIDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.apiclient.AgencyServiceApiControllerFactory;
import de.caritas.cob.userservice.api.conversation.facade.CreateAnonymousEnquiryFacade;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.port.out.ScheduledTaskClaimRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.testConfig.ApiControllerTestConfig;
import de.caritas.cob.userservice.api.testConfig.ConsultingTypeManagerTestConfig;
import de.caritas.cob.userservice.api.testConfig.KeycloakTestConfig;
import de.caritas.cob.userservice.api.testConfig.TestAgencyControllerApi;
import de.caritas.cob.userservice.api.testHelper.AccountInactivityPolicyHttpFixture;
import de.caritas.cob.userservice.api.testHelper.ChatRecoveryPolicyFixtures;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.WorkflowErrorMailService;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({
  KeycloakTestConfig.class,
  ApiControllerTestConfig.class,
  ConsultingTypeManagerTestConfig.class
})
class DeleteUserAnonymousSchedulerIT extends AccountInactivityPolicyHttpFixture {

  private static final String TASK_NAME = "anonymous-user-deletion";

  @Autowired private DeleteUserAnonymousScheduler deleteUserAnonymousScheduler;

  @Autowired private CreateAnonymousEnquiryFacade createAnonymousEnquiryFacade;

  @Autowired private SessionRepository sessionRepository;

  @Autowired private UserRepository userRepository;

  @Autowired private ScheduledTaskClaimRepository claimRepository;

  @Autowired private UserService userService;

  @Autowired private DeleteUserAccountService deleteUserAccountService;

  @Autowired
  private de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService
      taskClaimService;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.DeletionSettingRepository deletionSettings;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.ConfigurationChangeRepository
      configurationChanges;

  @Autowired
  private de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimRepository
      liveChatAccountClaims;

  @Autowired
  private de.caritas.cob.userservice.api.config.apiclient.TenantServiceApiControllerFactory
      ownerFactory;

  private de.caritas.cob.userservice.api.testHelper.DpaOwnerHttpFixtures dpaOwner;

  private static final long deletionPeriodInMinutes = 2880;

  @MockitoBean AgencyServiceApiControllerFactory agencyServiceApiControllerFactory;

  @MockitoBean MatrixSynapseService matrixSynapseService;

  @MockitoBean TenantService tenantService;

  @MockitoBean WorkflowErrorMailService workflowErrorMailService;

  @MockitoSpyBean UserAgencyRepository userAgencyRepository;

  private Session currentSession;

  @BeforeEach
  public void setup() throws MatrixCreateUserException {
    dpaOwner =
        de.caritas.cob.userservice.api.testHelper.DpaOwnerHttpFixtures.permitWithTenantLookup(
            ownerFactory, 1L);
    deleteSchedulerClaim();
    when(tenantService.getSingleTenancyTenantDataFresh())
        .thenReturn(ChatRecoveryPolicyFixtures.tenant());
    // One account per guest, as on a homeserver: users of earlier tests stay in the database.
    when(matrixSynapseService.createUser(anyString(), anyString(), anyString()))
        .thenAnswer(
            call -> {
              var matrixUserResponse = new MatrixCreateUserResponseDTO();
              matrixUserResponse.setUserId("@" + java.util.UUID.randomUUID() + ":matrix.test");
              return ResponseEntity.ok(matrixUserResponse);
            });
    when(matrixSynapseService.deactivateUser(anyString())).thenReturn(true);
    when(agencyServiceApiControllerFactory.createControllerApi())
        .thenReturn(
            new TestAgencyControllerApi(
                new de.caritas.cob.userservice.agencyserivce.generated.ApiClient()));
    var createAnonymousEnquiryDTO =
        new CreateAnonymousEnquiryDTO().consultingType(CONSULTING_TYPE_ID_AIDS);
    var responseDTO =
        createAnonymousEnquiryFacade.createAnonymousEnquiry(
            createAnonymousEnquiryDTO, false, nextRolledHandle());

    var sessionOptional = sessionRepository.findById(responseDTO.getSessionId());
    currentSession = sessionOptional.get();
  }

  private Session createAnotherAnonymousSession() {
    var responseDTO =
        createAnonymousEnquiryFacade.createAnonymousEnquiry(
            new CreateAnonymousEnquiryDTO().consultingType(CONSULTING_TYPE_ID_AIDS),
            false,
            nextRolledHandle());

    return sessionRepository.findById(responseDTO.getSessionId()).orElseThrow();
  }

  @AfterEach
  public void cleanDatabase() {
    dpaOwner.close();
    this.sessionRepository.deleteAll();
    liveChatAccountClaims.deleteAll();
    deleteSchedulerClaim();
  }

  private void deleteSchedulerClaim() {
    claimRepository.findById(TASK_NAME).ifPresent(claimRepository::delete);
    claimRepository
        .findById("anonymous-user-deletion-error-mail")
        .ifPresent(claimRepository::delete);
  }

  @Test
  void performDeletionWorkflow_Should_notDeleteUser_When_SessionIsNotDone() {
    deleteUserAnonymousScheduler.performDeletionWorkflow();

    assertSessionAndUserArePresent(currentSession.getId());
  }

  private void assertSessionAndUserArePresent(long sessionId) {
    var sessionOptional = sessionRepository.findById(sessionId);
    assertTrue(sessionOptional.isPresent());

    var userOptional = userService.getUser(sessionOptional.get().getUser().getUserId());
    assertTrue(userOptional.isPresent());
  }

  @Test
  void performDeletionWorkflow_Should_notDeleteUser_When_SessionAreDoneWithinDeletionPeriod() {
    currentSession.setStatus(SessionStatus.DONE);
    var oneMinuteBeforeDeletionPeriodIsOver =
        LocalDateTime.now().minusMinutes(deletionPeriodInMinutes).plusMinutes(2L);
    currentSession.setUpdateDate(oneMinuteBeforeDeletionPeriodIsOver);
    sessionRepository.save(currentSession);

    deleteUserAnonymousScheduler.performDeletionWorkflow();

    assertSessionAndUserArePresent(currentSession.getId());
  }

  @Test
  void
      performDeletionWorkflow_Should_deleteUser_When_UserSessionIsDoneAndOutsideOfDeletionPeriod() {
    prepareCurrentSessionForDeletion();

    deleteUserAnonymousScheduler.performDeletionWorkflow();

    assertSessionAndUserDoNotExistInDatabase(
        currentSession.getId(), currentSession.getUser().getUserId());
  }

  /**
   * The deletion transaction ends before notification starts, so a notification failure cannot
   * reach it. #746 additionally made that failure non-fatal for the scheduler run, so it is logged
   * rather than propagated; the deletion stays committed either way.
   */
  @Test
  void performDeletionWorkflow_Should_commitDeletionBeforeErrorNotificationFails() {
    prepareCurrentSessionForDeletion();
    when(matrixSynapseService.deactivateUser(anyString())).thenReturn(false);
    doThrow(new IllegalStateException("tenant unavailable"))
        .when(workflowErrorMailService)
        .buildAndSendErrorMail(anyList());

    assertDoesNotThrow(deleteUserAnonymousScheduler::performDeletionWorkflow);

    assertSessionIsGoneAndUserWaitsForRetry();
  }

  /** #1973: the row stays while the Matrix account is active, and the nightly run finishes it. */
  private void assertSessionIsGoneAndUserWaitsForRetry() {
    var userId = currentSession.getUser().getUserId();
    assertFalse(sessionRepository.findById(currentSession.getId()).isPresent());
    var keptUser = userRepository.findById(userId).orElseThrow();
    assertNotNull(keptUser.getDeleteDate());
    assertEquals(
        DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE, keptUser.getDeletionLifecycleState());

    doReturn(true).when(matrixSynapseService).deactivateUser(anyString());
    doNothing().when(workflowErrorMailService).buildAndSendErrorMail(anyList());
    deleteUserAccountService.deleteUserAccounts();

    assertFalse(userRepository.findById(userId).isPresent());
  }

  /** #1973: the deactivation went through unnoticed and someone else registered the name since. */
  @Test
  void nightlyRetry_Should_notDeactivateTheAccount_When_someoneElseHoldsItNow() {
    prepareCurrentSessionForDeletion();
    when(matrixSynapseService.deactivateUser(anyString())).thenReturn(false);
    deleteUserAnonymousScheduler.performDeletionWorkflow();
    var newHolder = new User("new-holder-1973", null, "new-holder", "new@example.invalid", false);
    newHolder.setMatrixUserId(currentSession.getUser().getMatrixUserId());
    userRepository.save(newHolder);
    org.mockito.Mockito.clearInvocations(matrixSynapseService);

    try {
      deleteUserAccountService.deleteUserAccounts();

      verify(matrixSynapseService, org.mockito.Mockito.never()).deactivateUser(anyString());
      assertFalse(userRepository.findById(currentSession.getUser().getUserId()).isPresent());
      assertTrue(userRepository.findById("new-holder-1973").isPresent());
    } finally {
      userRepository.deleteById("new-holder-1973");
    }
  }

  /** ADR-049 D2: a shorter period applies only to chats that end after it was saved. */
  @Test
  void performDeletionWorkflow_Should_keepTheOldPeriod_When_theChatEndedBeforeTheChange() {
    var key =
        de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingKey
            .LIVE_CHAT_RETENTION
            .getKey();
    var before = deletionSettings.findById(key);
    var change =
        configurationChanges.save(
            de.caritas.cob.userservice.api.model.ConfigurationChange.builder()
                .changedAt(LocalDateTime.now().minusHours(1))
                .settingKey(key)
                .settingGroup("DELETION")
                .changedByRole("PLATFORM_ADMIN")
                .oldValue("P2D")
                .newValue("PT0S")
                .appliesTo("NEW_ADVICE_SEEKERS")
                .build());
    deletionSettings.save(
        new de.caritas.cob.userservice.api.model.DeletionSetting(key, "PT0S", null, null));
    try {
      endedAt(currentSession, LocalDateTime.now().minusHours(30));
      var endedAfterTheChange = createAnotherAnonymousSession();
      endedAt(endedAfterTheChange, LocalDateTime.now().minusMinutes(5));

      deleteUserAnonymousScheduler.performDeletionWorkflow();

      assertSessionAndUserArePresent(currentSession.getId());
      assertSessionAndUserDoNotExistInDatabase(
          endedAfterTheChange.getId(), endedAfterTheChange.getUser().getUserId());
    } finally {
      configurationChanges.delete(change);
      deletionSettings.deleteById(key);
      before.ifPresent(deletionSettings::save);
    }
  }

  @Test
  void forgetExpired_Should_removeOnlyTheClaimsOfTheFamilyThatHaveRunOut() {
    var now = de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc();
    var expired = claim("family:expired", now.minusMinutes(1));
    var running = claim("family:running", now.plusMinutes(30));
    var other = claim("other:expired", now.minusMinutes(1));
    try {
      taskClaimService.forgetExpired("family:");

      assertThat(claimRepository.existsById(expired)).isFalse();
      assertThat(claimRepository.existsById(running)).isTrue();
      assertThat(claimRepository.existsById(other)).isTrue();
    } finally {
      claimRepository.deleteAllById(java.util.List.of(running, other));
    }
  }

  private String claim(String name, LocalDateTime until) {
    claimRepository.saveAndFlush(
        de.caritas.cob.userservice.api.model.ScheduledTaskClaim.builder()
            .taskName(name)
            .claimedAt(until.minusHours(1))
            .claimedUntil(until)
            .build());
    return name;
  }

  private void endedAt(Session session, LocalDateTime end) {
    session.setStatus(SessionStatus.DONE);
    session.setUpdateDate(end);
    sessionRepository.save(session);
  }

  private void prepareCurrentSessionForDeletion() {
    prepareForDeletion(currentSession);
  }

  private void prepareForDeletion(Session session) {
    session.setStatus(SessionStatus.DONE);
    var oneMinuteBeforeDeletionPeriodIsOver =
        LocalDateTime.now().minusMinutes(deletionPeriodInMinutes);
    session.setUpdateDate(oneMinuteBeforeDeletionPeriodIsOver);
    sessionRepository.save(session);
  }

  @Test
  void performDeletionWorkflow_Should_deleteOnlyTheLiveChat_When_theGuestKeptTheAccount() {
    // ORISO-Admin#1366 (Frank, 22 Dec 2026): the old live chat goes, the account and the written
    // counselling the person started since stay.
    var user = currentSession.getUser();
    currentSession.setMatrixRoomId("!live-chat:matrix.test");
    prepareCurrentSessionForDeletion();
    var written = sessionRepository.save(writtenCounsellingOf(user));
    keepAccountOf(user);
    when(matrixSynapseService.purgeRoom("!live-chat:matrix.test")).thenReturn(true);

    deleteUserAnonymousScheduler.performDeletionWorkflow();

    assertFalse(sessionRepository.findById(currentSession.getId()).isPresent());
    assertTrue(sessionRepository.findById(written.getId()).isPresent());
    assertTrue(userService.getUser(user.getUserId()).isPresent());
    verify(matrixSynapseService).purgeRoom("!live-chat:matrix.test");
    verify(matrixSynapseService, org.mockito.Mockito.never()).deactivateUser(anyString());
  }

  @Test
  void performDeletionWorkflow_Should_keepTheChatForARetry_When_itsRoomCannotBePurged() {
    currentSession.setMatrixRoomId("!stuck:matrix.test");
    prepareCurrentSessionForDeletion();
    keepAccountOf(currentSession.getUser());
    when(matrixSynapseService.purgeRoom("!stuck:matrix.test")).thenReturn(false);

    deleteUserAnonymousScheduler.performDeletionWorkflow();

    // Marked: the nightly deletion of marked sessions picks it up.
    assertTrue(
        sessionRepository.findAllByDeleteDateNotNull().stream()
            .anyMatch(session -> session.getId().equals(currentSession.getId())));
    verify(workflowErrorMailService).buildAndSendErrorMail(anyList());
  }

  private void keepAccountOf(User user) {
    liveChatAccountClaims.save(
        new de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaim(
            user.getUserId(),
            de.caritas.cob.userservice.api.service.livechat.LiveChatAccountLifecycle.PROMOTED));
  }

  private static Session writtenCounsellingOf(User user) {
    return Session.builder()
        .user(user)
        .consultingTypeId(1)
        .registrationType(Session.RegistrationType.REGISTERED)
        .postcode("12345")
        .agencyId(1L)
        .languageCode(com.neovisionaries.i18n.LanguageCode.de)
        .isConsultantDirectlySet(false)
        .status(SessionStatus.IN_ARCHIVE)
        .updateDate(LocalDateTime.now().minusDays(30))
        .createDate(LocalDateTime.now().minusDays(30))
        .build();
  }

  private void assertSessionAndUserDoNotExistInDatabase(Long sessionId, String userId) {
    var sessionOptional = sessionRepository.findById(sessionId);
    assertFalse(sessionOptional.isPresent());

    var userOptional = userService.getUser(userId);
    assertFalse(userOptional.isPresent());
  }

  @Test
  void performDeletionWorkflow_Should_deleteUser_When_UserSessionsAreNull() {
    currentSession.getUser().setSessions(null);
    userRepository.save(currentSession.getUser());
    prepareCurrentSessionForDeletion();

    deleteUserAnonymousScheduler.performDeletionWorkflow();

    assertSessionAndUserDoNotExistInDatabase(
        currentSession.getId(), currentSession.getUser().getUserId());
  }

  @Test
  void performDeletionWorkflow_Should_commitDeletion_When_errorNotificationDependencyFails() {
    prepareCurrentSessionForDeletion();
    when(matrixSynapseService.deactivateUser(anyString()))
        .thenThrow(new IllegalStateException("matrix deletion failed"));
    doThrow(new IllegalStateException("error notification failed"))
        .when(workflowErrorMailService)
        .buildAndSendErrorMail(anyList());

    assertDoesNotThrow(deleteUserAnonymousScheduler::performDeletionWorkflow);

    assertSessionIsGoneAndUserWaitsForRetry();
  }

  /**
   * Closes the PreDev failure mode behind #745: one user whose database delete fails must no longer
   * take the rest of the batch down with it.
   *
   * <p>The failure is provoked, not stubbed. With the preceding session deletes flushed and the
   * user detached, {@code DeleteDatabaseAskerAction} takes Hibernate's merge path and fails while
   * re-resolving the sessions removed moments earlier in the same run — the stack seen live.
   * Stubbing the repository would reproduce the shape but not the consequence, because only a
   * genuine failure marks the persistence context rollback-only.
   *
   * <p>Before the per-user transaction boundary, that rollback-only context discarded the whole
   * batch even though the notification exception was caught, so the next hourly run repeated every
   * user's irreversible Matrix and Keycloak calls. The poisoned user itself still cannot be
   * retained — its own transaction is doomed — but it is now the only one lost, and it is reported.
   */
  @Test
  void performDeletionWorkflow_Should_isolateFailedUser_When_databaseOriginFailurePoisonsIt() {
    var healthySession = createAnotherAnonymousSession();
    prepareForDeletion(currentSession);
    prepareForDeletion(healthySession);
    var poisonedUserId = currentSession.getUser().getUserId();
    var healthyUserId = healthySession.getUser().getUserId();
    poisonDatabaseDeleteOf(currentSession.getUser());
    doThrow(new IllegalStateException("error notification failed"))
        .when(workflowErrorMailService)
        .buildAndSendErrorMail(anyList());

    assertDoesNotThrow(deleteUserAnonymousScheduler::performDeletionWorkflow);

    assertDatabaseUserDeleteFailed();
    assertFalse(
        sessionRepository.findById(healthySession.getId()).isPresent(),
        "an unaffected user must still be deleted when another user in the batch fails");
    assertFalse(
        userService.getUser(healthyUserId).isPresent(),
        "an unaffected user must still be deleted when another user in the batch fails");
    assertTrue(
        sessionRepository.findById(currentSession.getId()).isPresent(),
        "the poisoned user's own transaction is doomed and stays uncommitted");
    assertTrue(userService.getUser(poisonedUserId).isPresent());
  }

  /**
   * Makes one user's database delete fail the way the database itself would.
   *
   * <p>A {@code user_agency} row is left behind by suppressing only that user's agency cleanup, so
   * the following user delete violates the restricting foreign key. Hibernate raises the error at
   * flush and marks the persistence context rollback-only, which is what a stubbed exception cannot
   * do and what makes this user's commit fail for real.
   */
  private void poisonDatabaseDeleteOf(User user) {
    userAgencyRepository.save(new UserAgency(user, 1L));
    doReturn(List.of())
        .when(userAgencyRepository)
        .findByUser(argThat(candidate -> user.getUserId().equals(candidate.getUserId())));
  }

  /**
   * Guards the reproduction itself: the workflow error handed to the notification step has to come
   * from the database delete of the user, otherwise this test would pass without exercising the
   * failure mode it exists for.
   */
  @SuppressWarnings("unchecked")
  private void assertDatabaseUserDeleteFailed() {
    var captor = ArgumentCaptor.forClass(List.class);
    verify(workflowErrorMailService).buildAndSendErrorMail(captor.capture());

    List<DeletionWorkflowError> workflowErrors = captor.getValue();
    assertTrue(
        workflowErrors.stream()
            .anyMatch(
                error ->
                    DeletionSourceType.ASKER.equals(error.getDeletionSourceType())
                        && DeletionTargetType.DATABASE.equals(error.getDeletionTargetType())
                        && "Unable to delete user".equals(error.getReason())),
        "expected a database user-delete workflow error, got: " + workflowErrors);
  }

  private static final java.util.concurrent.atomic.AtomicInteger HANDLE_SUFFIX =
      new java.util.concurrent.atomic.AtomicInteger(1000);

  /** ADR-041: the client rolls the guest name; the server never does. */
  private static String nextRolledHandle() {
    return "katze_mika_" + HANDLE_SUFFIX.getAndIncrement();
  }
}
