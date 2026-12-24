package de.caritas.cob.userservice.api.admin.service.consultant.create;

import static de.caritas.cob.userservice.api.config.auth.UserRole.CONSULTANT;
import static de.caritas.cob.userservice.api.config.auth.UserRole.GROUP_CHAT_CONSULTANT;
import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.NUMBER_OF_LICENSES_EXCEEDED;
import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.PASSWORD_NOT_VALID;
import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.TENANT_LICENSING_NOT_CONFIGURED;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation.ConsultantAgencyRelationCreatorService;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.ConsultantTopicAgencyCompatibilityValidator;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantAdminService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.facade.rollback.RollbackFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.MatrixRealNameGuard;
import de.caritas.cob.userservice.api.helper.PlainCredentialsHolder;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordUpdater;
import de.caritas.cob.userservice.api.port.out.identity.CreatedIdentity;
import de.caritas.cob.userservice.api.service.ChatRecoveryEnrollmentPolicyService;
import de.caritas.cob.userservice.api.service.ChatRecoveryEnrollmentPolicyService.RecoveryPolicySnapshot;
import de.caritas.cob.userservice.api.service.ConsultantImportService.ImportRecord;
import de.caritas.cob.userservice.api.service.ConsultantPublicSlugService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.Licensing;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.TenantDTO;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.hibernate.validator.internal.util.CollectionHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class CreateConsultantSagaTest {
  @Mock
  private de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService
      inactivityEnrollment;

  @org.mockito.Mock private ChatRecoveryEnrollmentPolicyService chatRecoveryEnrollmentPolicyService;

  @org.junit.jupiter.api.BeforeEach
  void recoveryPolicyFixture() {
    org.mockito.Mockito.lenient()
        .when(chatRecoveryEnrollmentPolicyService.forNewAsker(org.mockito.ArgumentMatchers.any()))
        .thenReturn(new RecoveryPolicySnapshot("LOGIN_PASSWORD", 3));
    org.mockito.Mockito.lenient()
        .when(
            chatRecoveryEnrollmentPolicyService.forNewConsultant(
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(new RecoveryPolicySnapshot("LOGIN_PASSWORD", 3));
    org.mockito.Mockito.lenient()
        .when(
            chatRecoveryEnrollmentPolicyService.forExistingIdentity(
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(new RecoveryPolicySnapshot("RECOVERY_KEY", 0));
  }

  private static final String KEYCLOAK_USER_ID = "keycloak-user-id";
  private static final String VALID_USERNAME = "validUsername";
  private static final String VALID_EMAIL = "valid@emailaddress.de";
  private static final String VALID_PASSWORD = "ValidPass1!";

  @InjectMocks private CreateConsultantSaga createConsultantSaga;

  @Mock private IdentityClient identityClient;
  @Mock private IdentityPasswordUpdater identityPasswordUpdater;
  @Mock private ConsultantPublicSlugService consultantPublicSlugService;
  @Mock private ConsultantService consultantService;
  @Mock private UserHelper userHelper;

  @Mock
  private de.caritas.cob.userservice.api.admin.service.consultant.validation
          .UserAccountInputValidator
      userAccountInputValidator;

  @Mock private TenantAdminService tenantAdminService;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private ConsultantAgencyRelationCreatorService consultantAgencyRelationCreatorService;

  @Mock
  private ConsultantTopicAgencyCompatibilityValidator consultantTopicAgencyCompatibilityValidator;

  @Mock private RollbackFacade rollbackFacade;
  @Mock private AuthenticatedUser authenticatedUser;

  // The resolver is the single place that decides which name may reach Matrix (ADR-002 §2), so the
  // saga tests exercise the real rule instead of a mock that would answer null.
  @Spy
  private ConsultantDisplayNameResolver consultantDisplayNameResolver =
      new ConsultantDisplayNameResolver();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", false);
    PlainCredentialsHolder.clear();
    TenantContext.clear();
  }

  @AfterEach
  void tearDown() {
    PlainCredentialsHolder.clear();
    TenantContext.clear();
  }

  @Test
  void unavailableRecoveryPolicyStopsBeforeIdentityCreation() {
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException(
                de.caritas.cob.userservice.api.exception.httpresponses.customheader
                    .HttpStatusExceptionReason.CHAT_RECOVERY_POLICY_UNAVAILABLE,
                org.springframework.http.HttpStatus.BAD_GATEWAY))
        .when(chatRecoveryEnrollmentPolicyService)
        .forNewConsultant(any());
    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException
            .class,
        () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));
    verify(identityClient, never()).createUser(any(), any(), any());
    verify(consultantService, never()).saveConsultant(any());
  }

  /**
   * ORISO-Admin#1489: a counsellor in deletion keeps the username until the hard deletion ran. The
   * admin is told so, and no identity is created that would have to be rolled back.
   */
  @Test
  void createNewConsultant_Should_refuseWithUsernameInDeletion_When_aDeletedCounsellorHoldsIt() {
    org.mockito.Mockito.when(consultantService.isUsernameHeldByDeletedConsultant(any()))
        .thenReturn(true);

    var exception =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    assertThat(
        exception.getCustomHttpHeaders().getFirst("X-Reason"),
        is(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.USERNAME_IN_DELETION
                .name()));
    verify(identityClient, never()).createUser(any(), any(), any());
    verify(consultantService, never()).saveConsultant(any());
  }

  /**
   * Frank's decision (21 Dec 2026): a username whose chat account was erased is taken, the same as
   * a name Keycloak already holds. The admin chooses another one; nothing is created first.
   */
  @Test
  void createNewConsultant_Should_refuseWithUsernameNotAvailable_When_anErasedChatAccountHoldsIt()
      throws Exception {
    var dto = validCreateConsultantDto();
    org.mockito.Mockito.when(matrixSynapseService.isHeldByErasedAccount(dto.getUsername()))
        .thenReturn(true);

    var exception =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .ErasedChatAccountUsernameException.class,
            () -> createConsultantSaga.createNewConsultant(dto));

    assertThat(exception.getHttpStatus(), is(HttpStatus.CONFLICT));
    assertThat(
        exception.getCustomHttpHeaders().getFirst("X-Reason"),
        is(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.USERNAME_NOT_AVAILABLE
                .name()));
    verify(identityClient, never()).createUser(any(), any(), any());
    verify(matrixSynapseService, never()).createUserId(any(), any(), any());
    verify(consultantService, never()).saveConsultant(any());
  }

  /**
   * The pre-check could not tell (the lookup failed), but reactivation found the account erased.
   * The consultant would be left without a chat identity that no repair can mint, so creation is
   * undone and answered like a taken name.
   */
  @Test
  void createNewConsultant_Should_rollBackAndRefuse_When_theChatAccountTurnsOutErased()
      throws Exception {
    stubKeycloakUserCreation();
    PlainCredentialsHolder.set(VALID_USERNAME, null);
    when(userHelper.getRandomPassword()).thenReturn("MatrixPass1!");
    when(matrixSynapseService.createUserId(any(), any(), any()))
        .thenThrow(
            new de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException(
                "erased"));

    var exception =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .ErasedChatAccountUsernameException.class,
            () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    assertThat(exception.getHttpStatus(), is(HttpStatus.CONFLICT));
    assertThat(
        exception.getCustomHttpHeaders().getFirst("X-Reason"),
        is(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.USERNAME_NOT_AVAILABLE
                .name()));
    verify(rollbackFacade).rollbackConsultantAccount(any(Consultant.class));
    verify(consultantService, never()).saveConsultant(any());
  }

  @Test
  void createNewConsultant_Should_returnResponse_When_happyPath() throws Exception {
    stubHappyPath();

    var response = createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    org.junit.jupiter.api.Assertions.assertEquals(
        "LOGIN_PASSWORD", captured.getValue().getChatRecoveryMode());
    org.junit.jupiter.api.Assertions.assertEquals(
        3L, captured.getValue().getChatRecoveryPolicyRevision());
    assertThat(response, notNullValue());
    assertThat(response.getEmbedded(), notNullValue());
    assertThat(response.getEmbedded().getId(), is(KEYCLOAK_USER_ID));
    verify(identityClient).updateRole(KEYCLOAK_USER_ID, CONSULTANT.getValue());
  }

  @Test
  void createNewConsultant_Should_persistTheSecondFactorRequirement() throws Exception {
    // The admin API is the "an administrator picks the password and hands it over"
    // path, so the counsellor owes a second factor before the account is usable.
    stubHappyPath();

    createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(captured.getValue().getTwoFactorRequired(), is(true));
  }

  @Test
  void createNewConsultant_Should_startWithProductToursSwitchedOff() throws Exception {
    // #1526: tours are opt-in; the counsellor switches them on under Profile -> Help.
    stubHappyPath();

    createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(captured.getValue().getWalkThroughEnabled(), is(false));
  }

  @Test
  void createNewConsultant_Should_persistThePasswordChangeRequirement() throws Exception {
    // The administrator chose this password and passed it on, so it is a shared
    // secret until the counsellor replaces it.
    stubHappyPath();

    createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(captured.getValue().getPasswordChangeRequired(), is(true));
    verify(identityPasswordUpdater).updateTemporaryPassword(KEYCLOAK_USER_ID, VALID_PASSWORD);
  }

  @Test
  void createNewConsultant_Should_persistTheAvatarChoice() throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setAvatarKind(CreateConsultantDTO.AvatarKindEnum.ICON);
    dto.setAvatarId("motif-24");

    createConsultantSaga.createNewConsultant(dto);

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(
        captured.getValue().getAvatarKind(),
        is(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.ICON));
    assertThat(captured.getValue().getAvatarId(), is("motif-24"));
  }

  @Test
  void createNewConsultant_Should_notPersistAHalfAvatarChoice() throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setAvatarKind(CreateConsultantDTO.AvatarKindEnum.ICON);
    dto.setAvatarId(null);

    createConsultantSaga.createNewConsultant(dto);

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(
        captured.getValue().getAvatarKind(),
        is(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.INITIALS));
    assertThat(captured.getValue().getAvatarId(), nullValue());
  }

  @Test
  void createNewConsultant_Should_dropAMotifIdThatBelongsToNoIcon() throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setAvatarKind(CreateConsultantDTO.AvatarKindEnum.INITIALS);
    dto.setAvatarId("motif-24");

    createConsultantSaga.createNewConsultant(dto);

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(
        captured.getValue().getAvatarKind(),
        is(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.INITIALS));
    assertThat(captured.getValue().getAvatarId(), nullValue());
  }

  @Test
  void createNewConsultant_Should_AssignAllRequestedAgenciesBeforeReturning() throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setAgencyIds(List.of(5L, 9L));

    createConsultantSaga.createNewConsultant(dto);

    ArgumentCaptor<CreateConsultantAgencyDTO> agencyCaptor =
        ArgumentCaptor.forClass(CreateConsultantAgencyDTO.class);
    verify(consultantAgencyRelationCreatorService, times(2))
        .createNewConsultantAgency(eq(KEYCLOAK_USER_ID), agencyCaptor.capture());
    assertThat(
        agencyCaptor.getAllValues().stream().map(CreateConsultantAgencyDTO::getAgencyId).toList(),
        is(List.of(5L, 9L)));
  }

  @Test
  void createNewConsultant_Should_ValidateAgencyAndTopicTopologyBeforeCreatingIdentity() {
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(3L);
    dto.setTopicIds(List.of(7L));
    dto.setAgencyIds(List.of(5L));
    doThrow(new BadRequestException("invalid topology"))
        .when(consultantTopicAgencyCompatibilityValidator)
        .validateGrantTopicsAgainstSelectedAgencies(List.of(7L), List.of(5L), 3L);

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));

    verify(identityClient, never()).createUser(any(), anyString(), anyString());
  }

  @Test
  void createNewConsultant_Should_StoreTopicsPerSelectedCentre() throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTopicIds(List.of(7L, 8L));
    dto.setAgencyIds(List.of(5L, 9L));
    when(consultantTopicAgencyCompatibilityValidator.validateGrantTopicsAgainstSelectedAgencies(
            any(), any(), any()))
        .thenReturn(java.util.Map.of(5L, java.util.Set.of(7L, 8L), 9L, java.util.Set.of(7L)));

    createConsultantSaga.createNewConsultant(dto);

    ArgumentCaptor<de.caritas.cob.userservice.api.model.Consultant> captured =
        ArgumentCaptor.forClass(de.caritas.cob.userservice.api.model.Consultant.class);
    verify(consultantService).saveConsultant(captured.capture());
    assertThat(
        captured.getValue().getConsultantTopics().stream()
            .map(ct -> ct.getAgencyId() + ":" + ct.getTopicId())
            .collect(java.util.stream.Collectors.toSet()),
        is(java.util.Set.of("5:7", "5:8", "9:7")));
  }

  @Test
  void createNewConsultant_Should_PreserveLegacyTopicOnlyRequestsWithoutAgencyIds()
      throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTopicIds(List.of(7L));

    createConsultantSaga.createNewConsultant(dto);

    verify(consultantTopicAgencyCompatibilityValidator, never())
        .validateGrantTopicsAgainstSelectedAgencies(any(), any(), any());
  }

  @Test
  void createNewConsultant_Should_RollBackIdentityWhenAgencyAssignmentFails() throws Exception {
    stubKeycloakUserCreation();
    when(consultantService.saveConsultant(any(Consultant.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setAgencyIds(List.of(5L));
    doThrow(new BadRequestException("relation failed"))
        .when(consultantAgencyRelationCreatorService)
        .createNewConsultantAgency(eq(KEYCLOAK_USER_ID), any(CreateConsultantAgencyDTO.class));

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));

    verify(rollbackFacade).rollbackConsultantAccount(any(Consultant.class));
  }

  /**
   * The chat account was provisioned (perhaps reactivated) by this attempt. Rolling it back through
   * the deletion workflow would erase it, and an erased name can never be used again (Frank's
   * decision, 21 Dec 2026). It is deactivated without erasure instead, which also puts back an
   * account an earlier person left deactivated.
   */
  @Test
  void createNewConsultant_Should_deactivateTheNewChatAccountWithoutErasure_When_rolledBack()
      throws Exception {
    stubKeycloakUserCreation();
    givenMatrixProvisioningIsReachable();
    when(matrixSynapseService.deactivateWithoutErasure(
            "@" + VALID_USERNAME + ":matrix.example.org"))
        .thenReturn(true);
    when(consultantService.saveConsultant(any(Consultant.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setAgencyIds(List.of(5L));
    doThrow(new BadRequestException("relation failed"))
        .when(consultantAgencyRelationCreatorService)
        .createNewConsultantAgency(eq(KEYCLOAK_USER_ID), any(CreateConsultantAgencyDTO.class));

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));

    verify(matrixSynapseService)
        .deactivateWithoutErasure("@" + VALID_USERNAME + ":matrix.example.org");
    var rolledBack = ArgumentCaptor.forClass(Consultant.class);
    verify(rollbackFacade).rollbackConsultantAccount(rolledBack.capture());
    assertThat(rolledBack.getValue().getMatrixUserId(), nullValue());
  }

  /**
   * Even when the non-erasing deactivation is not confirmed, the rollback must not reach the
   * deletion workflow's erasing deactivation: that would take the username out of use for good. The
   * account stays behind unreferenced; the chat-identity repair can adopt it.
   */
  @Test
  void createNewConsultant_Should_neverHandTheNewChatAccountToTheErasingRollback()
      throws Exception {
    stubKeycloakUserCreation();
    givenMatrixProvisioningIsReachable();
    when(matrixSynapseService.deactivateWithoutErasure(anyString())).thenReturn(false);
    when(consultantService.saveConsultant(any(Consultant.class)))
        .thenThrow(new RuntimeException("db down"));

    assertThrows(
        DistributedTransactionException.class,
        () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    var rolledBack = ArgumentCaptor.forClass(Consultant.class);
    verify(rollbackFacade).rollbackConsultantAccount(rolledBack.capture());
    assertThat(rolledBack.getValue().getMatrixUserId(), nullValue());
  }

  @Test
  void createNewConsultant_Should_throwBadRequest_When_passwordMissing() {
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setPassword(null);
    stubKeycloakUserCreation();

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));
  }

  @Test
  void createNewConsultant_Should_throwCustomValidation_When_passwordUpdateFails() {
    stubKeycloakUserCreation();
    doThrow(new CustomValidationHttpStatusException(PASSWORD_NOT_VALID, HttpStatus.BAD_REQUEST))
        .when(identityPasswordUpdater)
        .updateTemporaryPassword(anyString(), anyString());

    assertThrows(
        CustomValidationHttpStatusException.class,
        () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    verify(rollbackFacade).rollbackConsultantAccount(any(Consultant.class));
    verify(identityClient, never()).updateRole(anyString(), anyString());
  }

  @Test
  void createNewConsultant_Should_throwDistributedTransaction_When_roleUpdateFails()
      throws Exception {
    stubKeycloakUserCreation();
    doThrow(new RuntimeException("role update failed"))
        .when(identityClient)
        .updateRole(anyString(), anyString());

    assertThrows(
        DistributedTransactionException.class,
        () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    verify(rollbackFacade).rollbackConsultantAccount(any(Consultant.class));
  }

  @Test
  void createNewConsultant_Should_throwDistributedTransaction_When_saveConsultantFails()
      throws Exception {
    stubKeycloakUserCreation();
    doThrow(new RuntimeException("db down")).when(consultantService).saveConsultant(any());

    assertThrows(
        DistributedTransactionException.class,
        () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    verify(rollbackFacade).rollbackConsultantAccount(any(Consultant.class));
  }

  @Test
  void createNewConsultant_Should_persistTheConsultant_When_matrixProvisioningFails()
      throws Exception {
    // The tolerance this asserts is deliberate: the integration suite and the E2E suite run
    // without a Synapse, and making a chat outage fatal turned 10 of them red. What the previous
    // version of this test did NOT do was exercise it - and for a sharper reason than the review
    // supposed: the saga then read PlainCredentialsHolder before anything populated it, so the
    // Matrix branch was skipped and the mock never touched. Since US#1779 the saga takes the chat
    // username from the creation input, so the failure branch is reached on every path.
    stubHappyPath();
    when(matrixSynapseService.createUserId(any(), any(), any()))
        .thenThrow(new MatrixCreateUserException("Synapse is unreachable"));

    var response = createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    assertThat(response.getEmbedded().getId(), is(KEYCLOAK_USER_ID));
    verify(matrixSynapseService).createUserId(any(), any(), any());
    ArgumentCaptor<Consultant> consultantCaptor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(consultantCaptor.capture());
    assertThat(consultantCaptor.getValue().getMatrixUserId(), is((String) null));
    verify(rollbackFacade, never()).rollbackConsultantAccount(any(Consultant.class));
  }

  @Test
  void createNewConsultant_Should_persistTheConsultant_When_matrixAnswersWithoutAUserId()
      throws Exception {
    stubHappyPath();
    when(matrixSynapseService.createUserId(any(), any(), any())).thenReturn(null);

    var response = createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    assertThat(response.getEmbedded().getId(), is(KEYCLOAK_USER_ID));
    verify(matrixSynapseService).createUserId(any(), any(), any());
    ArgumentCaptor<Consultant> consultantCaptor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(consultantCaptor.capture());
    assertThat(consultantCaptor.getValue().getMatrixUserId(), is((String) null));
  }

  @Test
  void createNewConsultant_Should_addGroupChatRole_When_flagEnabled() throws Exception {
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setIsGroupchatConsultant(true);

    createConsultantSaga.createNewConsultant(dto);

    verify(identityClient).updateRole(KEYCLOAK_USER_ID, CONSULTANT.getValue());
    verify(identityClient).updateRole(KEYCLOAK_USER_ID, GROUP_CHAT_CONSULTANT.getValue());
  }

  @Test
  void createNewConsultant_Should_generatePassword_When_importRecordHasNoPassword()
      throws Exception {
    ImportRecord importRecord = validImportRecord();
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("GeneratedPass1!");

    Consultant consultant =
        createConsultantSaga.createNewConsultant(
            importRecord, CollectionHelper.asSet(CONSULTANT.getValue()));

    assertThat(consultant, notNullValue());
    org.junit.jupiter.api.Assertions.assertEquals(
        "LOGIN_PASSWORD", consultant.getChatRecoveryMode());
    org.junit.jupiter.api.Assertions.assertEquals(3L, consultant.getChatRecoveryPolicyRevision());
    // The generated password is temporary: the counsellor must replace it at first login.
    verify(identityPasswordUpdater).updateTemporaryPassword(KEYCLOAK_USER_ID, "GeneratedPass1!");
  }

  @Test
  void createNewConsultant_Should_requireASecondFactor_When_importingConsultants()
      throws Exception {
    // Every new staff account must set up 2FA, imported ones included.
    ImportRecord importRecord = validImportRecord();
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("GeneratedPass1!");

    Consultant consultant =
        createConsultantSaga.createNewConsultant(
            importRecord, CollectionHelper.asSet(CONSULTANT.getValue()));

    assertThat(consultant.getTwoFactorRequired(), is(true));
  }

  @Test
  void createNewConsultant_Should_requireAPasswordChange_When_importingConsultants()
      throws Exception {
    ImportRecord importRecord = validImportRecord();
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("GeneratedPass1!");

    Consultant consultant =
        createConsultantSaga.createNewConsultant(
            importRecord, CollectionHelper.asSet(CONSULTANT.getValue()));

    assertThat(consultant.getPasswordChangeRequired(), is(true));
  }

  @Test
  void rollbackCreateNewConsultant_Should_delegateToRollbackFacade() {
    Consultant consultant = new Consultant();
    consultant.setId(KEYCLOAK_USER_ID);

    createConsultantSaga.rollbackCreateNewConsultant(consultant);

    verify(rollbackFacade).rollbackConsultantAccount(consultant);
  }

  @Test
  void createNewConsultant_Should_throwLicensesExceeded_When_multiTenancyEnabledAndLimitReached() {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(1L);
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(1L);
    var tenant = new TenantDTO().licensing(new Licensing().allowedNumberOfUsers(1));
    when(tenantAdminService.getTenantById(1L)).thenReturn(tenant);
    when(consultantService.getNumberOfActiveConsultants(1L)).thenReturn(1L);

    var ex =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> createConsultantSaga.createNewConsultant(dto));

    assertThat(
        ex.getCustomHttpHeaders().get("X-Reason").get(0), is(NUMBER_OF_LICENSES_EXCEEDED.name()));
    verify(identityClient, never()).createUser(any(), anyString(), anyString());
  }

  @Test
  void createNewConsultant_Should_throwBadRequest_When_tenantIdCannotBeResolvedAtAll() {
    // Neither the body, the access token nor the tenant context carries a tenant, and the context
    // is not the global one - so ensureTenantIdResolved returns without setting or throwing.
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(null);

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));

    verifyNoInteractions(tenantAdminService);
    verify(identityClient, never()).createUser(any(), anyString(), anyString());
  }

  @Test
  void createNewConsultant_Should_proceedUnlimited_When_tenantCarriesNoLicensingBlock()
      throws Exception {
    // Invite-flow tenants carry no licensing block at all: no configured limit means no limit.
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(1L);
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(1L);
    when(tenantAdminService.getTenantById(1L)).thenReturn(new TenantDTO());

    var response = createConsultantSaga.createNewConsultant(dto);

    assertThat(response, notNullValue());
    verify(consultantService, never()).getNumberOfActiveConsultants(1L);
  }

  @Test
  void createNewConsultant_Should_proceedUnlimited_When_tenantLicensingCarriesNoUserLimit()
      throws Exception {
    // `licensing_allowed_users = NULL` is the invite-flow default, not a configuration error.
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(1L);
    stubHappyPath();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(1L);
    when(tenantAdminService.getTenantById(1L))
        .thenReturn(new TenantDTO().licensing(new Licensing()));

    var response = createConsultantSaga.createNewConsultant(dto);

    assertThat(response, notNullValue());
    verify(consultantService, never()).getNumberOfActiveConsultants(1L);
  }

  @Test
  void createNewConsultant_Should_reportUnconfiguredLicensing_When_tenantServiceIsUnreachable() {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(1L);
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(1L);
    when(tenantAdminService.getTenantById(1L))
        .thenThrow(new org.springframework.web.client.RestClientException("tenant service down"));

    var ex =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> createConsultantSaga.createNewConsultant(dto));

    assertThat(
        ex.getCustomHttpHeaders().get("X-Reason").get(0),
        is(TENANT_LICENSING_NOT_CONFIGURED.name()));
    verify(identityClient, never()).createUser(any(), anyString(), anyString());
  }

  @Test
  void createNewConsultant_Should_reportUnconfiguredLicensing_When_tenantLookupYieldsNothing() {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(1L);
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(1L);
    when(tenantAdminService.getTenantById(1L)).thenReturn(null);

    var ex =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> createConsultantSaga.createNewConsultant(dto));

    assertThat(
        ex.getCustomHttpHeaders().get("X-Reason").get(0),
        is(TENANT_LICENSING_NOT_CONFIGURED.name()));
    verify(consultantService, never()).getNumberOfActiveConsultants(1L);
  }

  @Test
  void createNewConsultant_Should_throwBadRequest_When_superadminCreatesWithoutTenantId() {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(0L);
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(null);

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));
  }

  @Test
  void createNewConsultant_Should_throwBadRequest_When_tenantIdDoesNotMatchContext() {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    TenantContext.setCurrentTenant(2L);
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(99L);

    assertThrows(BadRequestException.class, () -> createConsultantSaga.createNewConsultant(dto));
  }

  @Test
  void createNewConsultant_Should_resolveTenantIdFromAccessToken_When_contextMissing()
      throws Exception {
    ReflectionTestUtils.setField(createConsultantSaga, "multiTenancyEnabled", true);
    when(authenticatedUser.getAccessToken()).thenReturn(jwtWithTenantId(5L));
    var tenant = new TenantDTO().licensing(new Licensing().allowedNumberOfUsers(10));
    when(tenantAdminService.getTenantById(5L)).thenReturn(tenant);
    when(consultantService.getNumberOfActiveConsultants(5L)).thenReturn(0L);
    stubHappyPath();

    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setTenantId(null);

    createConsultantSaga.createNewConsultant(dto);

    assertThat(dto.getTenantId(), is(5L));
  }

  @Test
  void createNewConsultant_Should_throwDistributedTransaction_When_passwordUpdateThrowsGeneric()
      throws Exception {
    stubKeycloakUserCreation();
    doThrow(new RuntimeException("keycloak down"))
        .when(identityPasswordUpdater)
        .updateTemporaryPassword(anyString(), anyString());

    var ex =
        assertThrows(
            DistributedTransactionException.class,
            () -> createConsultantSaga.createNewConsultant(validCreateConsultantDto()));

    assertThat(
        ex.getCustomHttpHeaders().get("X-Reason").get(0),
        is("DISTRIBUTED_TRANSACTION_FAILED_ON_STEP_UPDATE_USER_PASSWORD_IN_KEYCLOAK"));
    verify(rollbackFacade).rollbackConsultantAccount(any(Consultant.class));
  }

  // ADR-002 §2 / #1200: the Matrix displayname is never the counsellor's real name.
  // The advice seeker shares the room and reads every member's displayname from /joined_members.

  @Test
  void createNewConsultant_Should_provisionMatrixWithThePublicDisplayName() throws Exception {
    stubHappyPath();
    givenMatrixProvisioningIsReachable();
    CreateConsultantDTO dto = validCreateConsultantDto();
    dto.setDisplayName("Frau M.");

    createConsultantSaga.createNewConsultant(dto);

    MatrixRealNameGuard.assertNoRealNameReachedMatrix(matrixSynapseService, "First", "Last");
    assertThat(capturedMatrixDisplayName(), is("Frau M."));
  }

  @Test
  void createNewConsultant_Should_provisionMatrixWithTheUsername_When_noDisplayNameIsSet()
      throws Exception {
    stubHappyPath();
    givenMatrixProvisioningIsReachable();

    createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    MatrixRealNameGuard.assertNoRealNameReachedMatrix(matrixSynapseService, "First", "Last");
    // The Matrix ID already carries the username, so this adds no new information.
    assertThat(capturedMatrixDisplayName(), is(VALID_USERNAME));
    assertThat(capturedMatrixDisplayName(), is(not("First Last")));
  }

  /**
   * US#1779: the invite onboarding path (CounsellorInviteProvisioningService) never seeds
   * PlainCredentialsHolder, and PlainCredentialsCleanupFilter clears it on every request. The saga
   * must still create the chat account from the username it was given.
   */
  @Test
  void createNewConsultant_Should_provisionTheChatAccount_When_noPlainCredentialsWereSeeded()
      throws Exception {
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("MatrixPass1!");
    when(matrixSynapseService.createUserId(anyString(), anyString(), anyString()))
        .thenReturn("@" + VALID_USERNAME + ":matrix.example.org");

    createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    verify(matrixSynapseService).createUserId(eq(VALID_USERNAME), anyString(), anyString());
    ArgumentCaptor<Consultant> consultantCaptor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(consultantCaptor.capture());
    assertThat(
        consultantCaptor.getValue().getMatrixUserId(),
        is("@" + VALID_USERNAME + ":matrix.example.org"));
  }

  /** US#1779: the CSV import path never seeds the holder either. */
  @Test
  void createNewConsultant_Should_provisionTheChatAccount_When_importedWithoutPlainCredentials()
      throws Exception {
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("MatrixPass1!");
    when(matrixSynapseService.createUserId(anyString(), anyString(), anyString()))
        .thenReturn("@" + VALID_USERNAME + ":matrix.example.org");
    ImportRecord importRecord = validImportRecord();

    var consultant =
        createConsultantSaga.createNewConsultant(
            importRecord, CollectionHelper.asSet(CONSULTANT.getValue()));

    verify(matrixSynapseService).createUserId(eq(VALID_USERNAME), anyString(), anyString());
    assertThat(consultant.getMatrixUserId(), is("@" + VALID_USERNAME + ":matrix.example.org"));
  }

  /**
   * A value left in the thread-local by an earlier request on the same worker thread must never
   * name the chat account of the counsellor being created now: the localpart is the username this
   * consultant is created with, and nothing else.
   */
  @Test
  void createNewConsultant_Should_useTheCreatedUsername_When_theHolderCarriesAStaleUsername()
      throws Exception {
    PlainCredentialsHolder.set("someoneElse", null);
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("MatrixPass1!");
    when(matrixSynapseService.createUserId(anyString(), anyString(), anyString()))
        .thenReturn("@" + VALID_USERNAME + ":matrix.example.org");

    createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    verify(matrixSynapseService).createUserId(eq(VALID_USERNAME), anyString(), anyString());
    verify(matrixSynapseService, never()).createUserId(eq("someoneElse"), anyString(), anyString());
    assertThat(PlainCredentialsHolder.get(), is(nullValue()));
  }

  @Test
  void createNewConsultant_Should_stillSucceed_When_matrixProvisioningFails() throws Exception {
    stubHappyPath();
    when(userHelper.getRandomPassword()).thenReturn("MatrixPass1!");
    when(matrixSynapseService.createUserId(anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("synapse down"));

    var response = createConsultantSaga.createNewConsultant(validCreateConsultantDto());

    assertThat(response.getEmbedded().getId(), is(KEYCLOAK_USER_ID));
    ArgumentCaptor<Consultant> consultantCaptor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(consultantCaptor.capture());
    assertThat(consultantCaptor.getValue().getMatrixUserId(), is(nullValue()));
    verify(rollbackFacade, never()).rollbackConsultantAccount(any(Consultant.class));
  }

  private void givenMatrixProvisioningIsReachable() throws Exception {
    when(userHelper.getRandomPassword()).thenReturn("MatrixPass1!");
    when(matrixSynapseService.createUserId(anyString(), anyString(), anyString()))
        .thenReturn("@" + VALID_USERNAME + ":matrix.example.org");
  }

  private String capturedMatrixDisplayName() throws Exception {
    ArgumentCaptor<String> displayNameCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService)
        .createUserId(anyString(), anyString(), displayNameCaptor.capture());
    return displayNameCaptor.getValue();
  }

  private void stubHappyPath() throws Exception {
    stubKeycloakUserCreation();
    when(consultantService.saveConsultant(any(Consultant.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
  }

  private void stubKeycloakUserCreation() {
    when(identityClient.createUser(any(), anyString(), anyString()))
        .thenAnswer(
            invocation -> {
              CreatedIdentity response = new CreatedIdentity();
              response.setUserId(KEYCLOAK_USER_ID);
              return response;
            });
  }

  private CreateConsultantDTO validCreateConsultantDto() {
    CreateConsultantDTO dto = new CreateConsultantDTO();
    dto.setUsername(VALID_USERNAME);
    dto.setEmail(VALID_EMAIL);
    dto.setPassword(VALID_PASSWORD);
    dto.setFirstname("First");
    dto.setLastname("Last");
    dto.setIsGroupchatConsultant(false);
    return dto;
  }

  private ImportRecord validImportRecord() {
    ImportRecord importRecord = new ImportRecord();
    importRecord.setUsername(VALID_USERNAME);
    importRecord.setUsernameEncoded("encoded-" + VALID_USERNAME);
    importRecord.setEmail(VALID_EMAIL);
    importRecord.setFirstName("First");
    importRecord.setLastName("Last");
    return importRecord;
  }

  private String jwtWithTenantId(long tenantId) {
    String header =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
    String payload =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                String.format("{\"tenantId\":%d}", tenantId).getBytes(StandardCharsets.UTF_8));
    return header + "." + payload + ".signature";
  }
}
