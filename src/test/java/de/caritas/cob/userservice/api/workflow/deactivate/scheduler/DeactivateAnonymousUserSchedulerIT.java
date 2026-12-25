package de.caritas.cob.userservice.api.workflow.deactivate.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.apiclient.AgencyServiceApiControllerFactory;
import de.caritas.cob.userservice.api.conversation.facade.CreateAnonymousEnquiryFacade;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ScheduledTaskClaimRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.testConfig.ApiControllerTestConfig;
import de.caritas.cob.userservice.api.testConfig.KeycloakTestConfig;
import de.caritas.cob.userservice.api.testConfig.TestAgencyControllerApi;
import de.caritas.cob.userservice.api.testHelper.AccountInactivityPolicyHttpFixture;
import de.caritas.cob.userservice.api.testHelper.ChatRecoveryPolicyFixtures;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({KeycloakTestConfig.class, ApiControllerTestConfig.class})
class DeactivateAnonymousUserSchedulerIT extends AccountInactivityPolicyHttpFixture {

  private static final String TASK_NAME = "anonymous-user-deactivation";

  @Autowired private DeactivateAnonymousUserScheduler deactivateAnonymousUserScheduler;

  @Autowired private CreateAnonymousEnquiryFacade createAnonymousEnquiryFacade;

  @Autowired private SessionRepository sessionRepository;

  @Autowired private ScheduledTaskClaimRepository claimRepository;

  @Autowired private UserService userService;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.ConsultantRepository consultantRepository;

  @Autowired
  private de.caritas.cob.userservice.api.config.apiclient.TenantServiceApiControllerFactory
      ownerFactory;

  private de.caritas.cob.userservice.api.testHelper.DpaOwnerHttpFixtures dpaOwner;

  @Autowired private ActionsRegistry actionsRegistry;

  @MockitoBean AgencyServiceApiControllerFactory agencyServiceApiControllerFactory;

  @MockitoBean MatrixSynapseService matrixSynapseService;

  @MockitoBean TenantService tenantService;

  @Value("${user.anonymous.deactivateworkflow.periodMinutes}")
  private long deactivatePeriodInMinutes;

  private Session currentSession;

  @BeforeEach
  public void setup() throws MatrixCreateUserException {
    dpaOwner =
        de.caritas.cob.userservice.api.testHelper.DpaOwnerHttpFixtures.permitWithTenantLookup(
            ownerFactory, 1L);
    deleteSchedulerClaim();
    when(tenantService.getSingleTenancyTenantDataFresh())
        .thenReturn(ChatRecoveryPolicyFixtures.tenant());
    var matrixUserResponse = new MatrixCreateUserResponseDTO();
    matrixUserResponse.setUserId("@anonymous:matrix.test");
    when(matrixSynapseService.createUser(anyString(), anyString(), anyString()))
        .thenReturn(ResponseEntity.ok(matrixUserResponse));
    when(matrixSynapseService.deactivateUser(anyString())).thenReturn(true);
    when(agencyServiceApiControllerFactory.createControllerApi())
        .thenReturn(
            new TestAgencyControllerApi(
                new de.caritas.cob.userservice.agencyserivce.generated.ApiClient()));
    var createAnonymousEnquiryDTO = new CreateAnonymousEnquiryDTO().consultingType(12);
    var responseDTO =
        createAnonymousEnquiryFacade.createAnonymousEnquiry(
            createAnonymousEnquiryDTO, false, nextRolledHandle());

    var sessionOptional = sessionRepository.findById(responseDTO.getSessionId());
    currentSession = sessionOptional.get();
  }

  @AfterEach
  public void cleanDatabase() {
    dpaOwner.close();
    this.sessionRepository.deleteAll();
    deleteSchedulerClaim();
  }

  private void deleteSchedulerClaim() {
    claimRepository.findById(TASK_NAME).ifPresent(claimRepository::delete);
  }

  @Test
  void performDeactivationWorkflow_Should_notDeleteUser_When_SessionIsNotInProgress() {
    var currentStatus = currentSession.getStatus();
    deactivateAnonymousUserScheduler.performDeactivationWorkflow();

    assertSessionAndUserArePresent(currentSession.getId());
    var sessionFromDb = sessionRepository.findById(currentSession.getId());
    assertEquals(currentSession, sessionFromDb.get());
  }

  private void assertSessionAndUserArePresent(long sessionId) {
    var sessionOptional = sessionRepository.findById(sessionId);
    assertTrue(sessionOptional.isPresent());

    var userOptional = userService.getUser(sessionOptional.get().getUser().getUserId());
    assertTrue(userOptional.isPresent());
  }

  @Test
  void performDeletionWorkflow_Should_putSessionToDone_When_SessionAreDoneWithinDeletionPeriod() {
    currentSession.setStatus(SessionStatus.IN_PROGRESS);
    var oneMinuteBeforeDeletionPeriodIsOver =
        LocalDateTime.now().minusMinutes(deactivatePeriodInMinutes).plusMinutes(1L);
    currentSession.setUpdateDate(oneMinuteBeforeDeletionPeriodIsOver);
    sessionRepository.save(currentSession);

    deactivateAnonymousUserScheduler.performDeactivationWorkflow();

    assertSessionAndUserArePresent(currentSession.getId());
    var sessionFromDb = sessionRepository.findById(currentSession.getId());
    assertEquals(currentSession, sessionFromDb.get());
  }

  @Test
  void
      performDeactivationWorkflow_Should_deleteUser_When_UserSessionIsDoneAndOutsideOfDeletionPeriod() {
    prepareCurrentSessionForDeactivation();

    deactivateAnonymousUserScheduler.performDeactivationWorkflow();

    assertSessionAndUserArePresent(currentSession.getId());
    var sessionFromDb = sessionRepository.findById(currentSession.getId());
    assertEquals(SessionStatus.DONE, sessionFromDb.get().getStatus());
  }

  @Test
  void performDeactivationWorkflow_Should_endAnAcceptedLiveChatInTheArchive() {
    // Product rule (Frank, Dec 2026): a guest's Live Chat that a counsellor accepted and that ends
    // goes straight to that counsellor's archive, also when the six-hour stale end ends it.
    currentSession.setConsultant(
        consultantRepository.findById("5674839f-d0a3-47e2-8f9c-bb49fc2ddbbe").orElseThrow());
    prepareCurrentSessionForDeactivation();

    deactivateAnonymousUserScheduler.performDeactivationWorkflow();

    var sessionFromDb = sessionRepository.findById(currentSession.getId());
    assertEquals(SessionStatus.IN_ARCHIVE, sessionFromDb.get().getStatus());
  }

  private void prepareCurrentSessionForDeactivation() {
    currentSession.setStatus(SessionStatus.IN_PROGRESS);
    var timeToDeactivation = LocalDateTime.now().minusMinutes(deactivatePeriodInMinutes);
    currentSession.setUpdateDate(timeToDeactivation);
    sessionRepository.save(currentSession);
  }

  private static final java.util.concurrent.atomic.AtomicInteger HANDLE_SUFFIX =
      new java.util.concurrent.atomic.AtomicInteger(1000);

  /** ADR-041: the client rolls the guest name; the server never does. */
  private static String nextRolledHandle() {
    return "katze_mika_" + HANDLE_SUFFIX.getAndIncrement();
  }
}
