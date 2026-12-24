package de.caritas.cob.userservice.api.admin.service.consultant.create;

import static com.google.common.collect.Lists.newArrayList;
import static de.caritas.cob.userservice.api.config.auth.UserRole.CONSULTANT;
import static de.caritas.cob.userservice.api.config.auth.UserRole.GROUP_CHAT_CONSULTANT;
import static de.caritas.cob.userservice.api.helper.json.JsonSerializationUtils.serializeToJsonString;
import static java.util.Objects.*;
import static org.apache.commons.lang3.BooleanUtils.isTrue;
import static org.hibernate.validator.internal.util.CollectionHelper.asSet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.NotificationsSettingsDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.ConsultantResponseDTOBuilder;
import de.caritas.cob.userservice.api.admin.service.consultant.TransactionalStep;
import de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation.ConsultantAgencyRelationCreatorService;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.ConsultantTopicAgencyCompatibilityValidator;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.CreateConsultantDTOAbsenceInputAdapter;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.UserAccountInputValidator;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantAdminService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionInfo;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.rollback.RollbackFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAvatarKind;
import de.caritas.cob.userservice.api.model.ConsultantAvatars;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordUpdater;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.identity.CreatedIdentity;
import de.caritas.cob.userservice.api.service.ChatRecoveryEnrollmentPolicyService;
import de.caritas.cob.userservice.api.service.ChatRecoveryEnrollmentPolicyService.RecoveryPolicySnapshot;
import de.caritas.cob.userservice.api.service.ConsultantImportService.ImportRecord;
import de.caritas.cob.userservice.api.service.ConsultantPublicSlugService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.TenantDTO;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;

/** Creates consultants in the identity provider, Matrix and the application database. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CreateConsultantSaga {

  private final ChatRecoveryEnrollmentPolicyService chatRecoveryEnrollmentPolicyService;
  private final de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService
      inactivityEnrollment;
  private static final String CREATE_CONSULTANT = "createConsultant";
  private final @NonNull IdentityClient identityClient;
  private final @NonNull IdentityPasswordUpdater identityPasswordUpdater;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull ConsultantPublicSlugService consultantPublicSlugService;
  private final @NonNull UserHelper userHelper;
  private final @NonNull UserAccountInputValidator userAccountInputValidator;
  private final @NonNull TenantAdminService tenantAdminService;
  private final @NonNull MatrixUserClient matrixUserClient;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final @NonNull ConsultantAgencyRelationCreatorService
      consultantAgencyRelationCreatorService;
  private final @NonNull ConsultantTopicAgencyCompatibilityValidator
      consultantTopicAgencyCompatibilityValidator;

  private final @NonNull RollbackFacade rollbackFacade;

  @Value("${multitenancy.enabled}")
  private boolean multiTenancyEnabled;

  private final @NonNull AuthenticatedUser authenticatedUser;

  private final ObjectMapper objectMapper = new ObjectMapper();

  private Consultant createNewConsultantFromDto(CreateConsultantDTO createConsultantDTO) {
    setCurrentTenant(createConsultantDTO);
    validateTenantId(createConsultantDTO);
    ensureTenantIdResolved(createConsultantDTO);
    java.util.Map<Long, java.util.Set<Long>> topicIdsByAgencyId = null;
    if (createConsultantDTO.getAgencyIds() != null
        && !createConsultantDTO.getAgencyIds().isEmpty()) {
      topicIdsByAgencyId =
          consultantTopicAgencyCompatibilityValidator.validateGrantTopicsAgainstSelectedAgencies(
              createConsultantDTO.getTopicIds(),
              createConsultantDTO.getAgencyIds(),
              createConsultantDTO.getTenantId());
    }

    assertLicensesNotExceeded(createConsultantDTO);

    this.userAccountInputValidator.validateAbsence(
        new CreateConsultantDTOAbsenceInputAdapter(createConsultantDTO));

    ConsultantCreationInput consultantCreationInput =
        new CreateConsultantDTOCreationInputAdapter(createConsultantDTO)
            .withTopicIdsByAgencyId(topicIdsByAgencyId);

    var roles = asSet(CONSULTANT.getValue());
    addGroupChatConsultantRole(createConsultantDTO, roles);

    return createNewConsultant(consultantCreationInput, roles);
  }

  /**
   * Creates a new {@link Consultant} by {@link CreateConsultantDTO} in the database, identity
   * provider and Matrix.
   *
   * @param createConsultantDTO the input used for creation
   * @return the generated {@link Consultant}
   */
  @Transactional
  public ConsultantAdminResponseDTO createNewConsultant(CreateConsultantDTO createConsultantDTO)
      throws DistributedTransactionException {
    Consultant newConsultant = this.createNewConsultantFromDto(createConsultantDTO);

    // adminRemarks intentionally stays at the builder's fail-closed default (null) here.
    // ConsultantAdminService#createNewConsultant re-attaches the submitted remarks to the outgoing
    // response for tenant-level admins.
    return ConsultantResponseDTOBuilder.getInstance(newConsultant).buildResponseDTO();
  }

  private void validateTenantId(CreateConsultantDTO createConsultantDTO) {
    if (multiTenancyEnabled) {
      if (isGlobalTenantContext()) {
        if (createConsultantDTO.getTenantId() == null) {
          throw new BadRequestException(
              "TenantId must be set if consultant is created by superadmin");
        }
      } else {
        checkIfTenantIdMatch(createConsultantDTO);
      }
    }
  }

  private void checkIfTenantIdMatch(CreateConsultantDTO createConsultantDTO) {
    Long effectiveTenantId = resolveEffectiveTenantId();
    if (createConsultantDTO.getTenantId() != null
        && effectiveTenantId != null
        && !createConsultantDTO.getTenantId().equals(effectiveTenantId)) {
      log.error(
          "TenantId of createConsultantDTO {} does not match current tenant {}",
          createConsultantDTO.getTenantId(),
          effectiveTenantId);
      throw new BadRequestException(
          "TenantId of createConsultantDTO does not match current tenant");
    }
  }

  /**
   * Creates a new {@link Consultant} by {@link ImportRecord}.
   *
   * @param importRecord the input record from csv used by the importer service
   * @param roles the roles to add to given {@link Consultant}
   * @return the generated {@link Consultant}
   */
  @Transactional
  public Consultant createNewConsultant(ImportRecord importRecord, Set<String> roles) {
    ConsultantCreationInput consultantCreationInput =
        new ImportRecordCreationInputAdapter(importRecord);
    return createNewConsultant(consultantCreationInput, roles);
  }

  private Consultant createNewConsultant(
      ConsultantCreationInput consultantCreationInput, Set<String> roles) {

    RecoveryPolicySnapshot snapshot =
        chatRecoveryEnrollmentPolicyService.forNewConsultant(consultantCreationInput.getTenantId());
    var inactivityPolicy =
        inactivityEnrollment.capture(
            consultantCreationInput.getTenantId(),
            de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService.Group
                .CONSULTANT);
    refuseUsernameHeldByDeletion(consultantCreationInput);
    refuseUsernameOfErasedChatAccount(consultantCreationInput);
    String keycloakUserId = createKeycloakUser(consultantCreationInput);

    String password = consultantCreationInput.getPassword();
    if ((password == null || password.isEmpty())
        && consultantCreationInput.shouldGeneratePassword()) {
      password = userHelper.getRandomPassword();
      log.info("Using generated password for consultant import");
    } else if (password == null || password.isEmpty()) {
      throw new BadRequestException("Password is required for consultant creation");
    } else {
      log.info("Using the password of the creation request");
    }
    updateKeycloakPasswordOrRollback(consultantCreationInput, keycloakUserId, password);
    updateKeyloakRolesOrRollback(roles, keycloakUserId, consultantCreationInput);

    // MATRIX MIGRATION: Create Matrix user for consultant with a random password that is never
    // persisted. User-scoped Matrix tokens are minted via Synapse admin login-as-user.
    //
    // US#1779: the chat localpart is the plain username this consultant is being created with —
    // the same value the identity provider just received. It used to come from
    // PlainCredentialsHolder, read at the top of this method, but only the Admin "new counsellor"
    // request seeds that thread-local; the invite onboarding and the CSV import never do, so every
    // counsellor created there was stored without a chat account.
    String chatUsername = consultantCreationInput.getUserName();
    String matrixUserId = null;
    try {
      if (chatUsername != null && !chatUsername.isBlank()) {
        String matrixPassword = userHelper.getRandomPassword();
        // Privacy: the Matrix localpart and the resulting Matrix ID are user identifiers, and
        // application logs are aggregated, retained and backed up. Only the internal consultant id
        // (the Keycloak id this row is built from) and the outcome go into the log.
        log.info("Provisioning the chat account of consultant {}", keycloakUserId);
        // The Synapse displayname is readable by every member of a shared room, the advice seeker
        // included, so it must never be the real name. The resolver decides which name may go
        // there; the saga only hands it the inputs.
        String matrixDisplayName =
            consultantDisplayNameResolver.resolveMatrixDisplayName(
                consultantCreationInput.getDisplayName(), chatUsername);
        matrixUserId =
            matrixUserClient.createUserId(chatUsername, matrixPassword, matrixDisplayName);

        if (matrixUserId != null) {
          log.info("Provisioned the chat account of consultant {}", keycloakUserId);
        } else {
          log.warn(
              "Chat account provisioning for consultant {} answered without a user_id; the"
                  + " consultant is created without a chat identity and must be repaired via POST"
                  + " /useradmin/consultants/{}/chat-identity (#1194)",
              keycloakUserId,
              keycloakUserId);
        }
      } else {
        log.warn(
            "No username to derive the chat account from, skipping chat account provisioning"
                + " for consultant {}. The consultant is created without a chat identity and must"
                + " be repaired via POST /useradmin/consultants/{}/chat-identity (#1194)",
            keycloakUserId,
            keycloakUserId);
      }
    } catch (de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException e) {
      // The pre-check could not tell, but the account turned out erased. No repair can ever mint a
      // chat identity under this username, so creation is undone and answered as a taken name.
      log.warn(
          "The chat account behind the username of consultant {} was erased; creation is undone",
          keycloakUserId);
      rollbackCreateNewConsultant(
          buildConsultantDataForRollback(consultantCreationInput, keycloakUserId));
      throw new de.caritas.cob.userservice.api.exception.httpresponses
          .ErasedChatAccountUsernameException();
    } catch (Exception e) {
      // Not fatal: a chat outage must not stop onboarding. The consultant is stored with
      // chatIdentityStatus = MISSING and repaired via POST .../consultants/{id}/chat-identity.
      log.error(
          "Chat account provisioning failed for consultant {}; continuing without a chat identity."
              + " The consultant cannot be used for counselling until it is repaired via POST"
              + " /useradmin/consultants/{}/chat-identity",
          keycloakUserId,
          keycloakUserId,
          e);
    } finally {
      // Defensive: the saga no longer reads the holder, but a value a caller left in it must not
      // outlive this creation on a non-HTTP thread (PlainCredentialsCleanupFilter covers HTTP).
      de.caritas.cob.userservice.api.helper.PlainCredentialsHolder.clear();
    }

    var consultant =
        createConsultantInMariaDBOrRollback(
            consultantCreationInput, keycloakUserId, matrixUserId, snapshot, inactivityPolicy);

    assignAgenciesOrRollback(consultant, consultantCreationInput.getAgencyIds());
    return consultant;
  }

  private void assignAgenciesOrRollback(Consultant consultant, List<Long> agencyIds) {
    if (agencyIds == null) {
      return;
    }
    try {
      agencyIds.stream()
          .filter(java.util.Objects::nonNull)
          .distinct()
          .forEach(
              agencyId ->
                  consultantAgencyRelationCreatorService.createNewConsultantAgency(
                      consultant.getId(), new CreateConsultantAgencyDTO().agencyId(agencyId)));
    } catch (RuntimeException e) {
      rollbackCreateNewConsultant(releaseChatAccountWithoutErasure(consultant));
      throw e;
    }
  }

  /**
   * Deactivates the chat account this attempt provisioned without erasing it, before the rollback
   * runs the deletion workflow, which would erase it. An erased account is never reactivated
   * (Frank's decision of 21 Dec 2026), so erasure would take the username out of use for good; and
   * an account an earlier person left deactivated without erasure goes back to that state. The id
   * is taken off the rollback consultant either way, so the deletion workflow never erases it. When
   * the deactivation is not confirmed, the account stays behind unreferenced; the chat-identity
   * repair can adopt it.
   */
  private Consultant releaseChatAccountWithoutErasure(Consultant consultant) {
    var matrixUserId = consultant.getMatrixUserId();
    if (matrixUserId == null) {
      return consultant;
    }
    boolean deactivated;
    try {
      deactivated = matrixUserClient.deactivateWithoutErasure(matrixUserId);
    } catch (RuntimeException e) {
      deactivated = false;
    }
    if (!deactivated) {
      log.error(
          "Could not deactivate the chat account of consultant {} without erasure; it stays"
              + " behind unreferenced and is not erased, so its username stays usable",
          consultant.getId());
    }
    consultant.setMatrixUserId(null);
    return consultant;
  }

  private void updateKeycloakPasswordOrRollback(
      ConsultantCreationInput consultantCreationInput, String keycloakUserId, String password) {
    try {
      if (consultantCreationInput.isPasswordChangeRequired()) {
        identityPasswordUpdater.updateTemporaryPassword(keycloakUserId, password);
      } else {
        identityPasswordUpdater.updatePassword(keycloakUserId, password);
      }
    } catch (CustomValidationHttpStatusException e) {
      rollbackCreateNewConsultant(
          buildConsultantDataForRollback(consultantCreationInput, keycloakUserId));
      throw e;
    } catch (Exception e) {
      log.error(
          "Unable to update password or roles for user with encoded username {}",
          consultantCreationInput.getEncodedUsername());
      rollbackCreateNewConsultant(
          buildConsultantDataForRollback(consultantCreationInput, keycloakUserId));
      throw new DistributedTransactionException(
          e,
          DistributedTransactionInfo.builder()
              .name(CREATE_CONSULTANT)
              .completedTransactionalOperations(
                  newArrayList(TransactionalStep.CREATE_ACCOUNT_IN_KEYCLOAK))
              .failedStep(TransactionalStep.UPDATE_USER_PASSWORD_IN_KEYCLOAK)
              .build());
    }
  }

  private void updateKeyloakRolesOrRollback(
      Set<String> roles, String keycloakUserId, ConsultantCreationInput consultantCreationInput) {
    try {
      roles.forEach(roleName -> identityClient.updateRole(keycloakUserId, roleName));
    } catch (Exception e) {
      log.error(
          "Unable to update roles for user with keycloak id {}. Initiating user rollback.",
          keycloakUserId);
      rollbackCreateNewConsultant(
          buildConsultantDataForRollback(consultantCreationInput, keycloakUserId));
      throw new DistributedTransactionException(
          e,
          DistributedTransactionInfo.builder()
              .completedTransactionalOperations(
                  newArrayList(
                      TransactionalStep.CREATE_ACCOUNT_IN_KEYCLOAK,
                      TransactionalStep.UPDATE_USER_PASSWORD_IN_KEYCLOAK))
              .name(CREATE_CONSULTANT)
              .failedStep(TransactionalStep.UPDATE_USER_ROLES_IN_KEYCLOAK)
              .build());
    }
  }

  private Consultant createConsultantInMariaDBOrRollback(
      ConsultantCreationInput consultantCreationInput,
      String keycloakUserId,
      String matrixUserId,
      RecoveryPolicySnapshot snapshot,
      de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService.Policy
          inactivityPolicy) {
    var existing = consultantService.getConsultant(keycloakUserId);
    if (existing.isPresent()) return existing.get();
    Consultant consultant = buildConsultant(consultantCreationInput, keycloakUserId, matrixUserId);
    consultant.setChatRecoveryMode(snapshot.mode());
    consultant.setChatRecoveryPolicyRevision(snapshot.revision());
    try {
      inactivityEnrollment.enroll(keycloakUserId, consultant.getTenantId(), inactivityPolicy);
      return consultantService.saveConsultant(consultant);
    } catch (Exception e) {
      log.error(
          "Unable to create consultant with encoded username {} in database. Rolling back identity creation",
          consultantCreationInput.getEncodedUsername());
      rollbackCreateNewConsultant(releaseChatAccountWithoutErasure(consultant));

      throw new DistributedTransactionException(
          e,
          DistributedTransactionInfo.builder()
              .name(CREATE_CONSULTANT)
              .completedTransactionalOperations(
                  newArrayList(
                      TransactionalStep.CREATE_ACCOUNT_IN_KEYCLOAK,
                      TransactionalStep.UPDATE_USER_PASSWORD_IN_KEYCLOAK,
                      TransactionalStep.UPDATE_USER_ROLES_IN_KEYCLOAK))
              .failedStep(TransactionalStep.CREATE_CONSULTANT_IN_MARIADB)
              .build());
    }
  }

  private void setCurrentTenant(CreateConsultantDTO createConsultantDTO) {
    if (createConsultantDTO.getTenantId() == null) {
      Long effectiveTenantId = resolveEffectiveTenantId();
      if (effectiveTenantId != null && effectiveTenantId > 0) {
        createConsultantDTO.setTenantId(effectiveTenantId);
      }
    }
  }

  private void ensureTenantIdResolved(CreateConsultantDTO createConsultantDTO) {
    if (createConsultantDTO.getTenantId() != null) {
      return;
    }
    Long effectiveTenantId = resolveEffectiveTenantId();
    if (effectiveTenantId != null && effectiveTenantId > 0) {
      createConsultantDTO.setTenantId(effectiveTenantId);
      return;
    }
    if (isGlobalTenantContext()) {
      throw new BadRequestException("TenantId must be set if consultant is created by superadmin");
    }
  }

  /**
   * A counsellor in deletion keeps their username until the hard deletion has run after the
   * read-only safeguard window (the deletion can still be cancelled until then). Say so instead of
   * the plain "username taken" the identity provider or the unique key would answer (#1489).
   */
  private void refuseUsernameHeldByDeletion(ConsultantCreationInput consultantCreationInput) {
    if (consultantService.isUsernameHeldByDeletedConsultant(
        consultantCreationInput.getEncodedUsername())) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.USERNAME_IN_DELETION, HttpStatus.CONFLICT);
    }
  }

  /**
   * A username whose chat account was erased is taken for good: that account is never reactivated,
   * because reactivation would bring the earlier person's messages back under their name (Frank's
   * decision of 21 Dec 2026). The admin is answered as for any taken username and chooses another
   * one, before anything is created. A lookup that cannot answer lets creation go on; the
   * reactivation itself refuses an account whose erased status it cannot read.
   */
  private void refuseUsernameOfErasedChatAccount(ConsultantCreationInput consultantCreationInput) {
    if (matrixUserClient.isHeldByErasedAccount(consultantCreationInput.getUserName())) {
      throw new de.caritas.cob.userservice.api.exception.httpresponses
          .ErasedChatAccountUsernameException();
    }
  }

  private String createKeycloakUser(ConsultantCreationInput consultantCreationInput) {
    // MATRIX MIGRATION: Use PLAIN username for Keycloak (Keycloak rejects encrypted usernames)
    String plainUsername = consultantCreationInput.getUserName();

    UserDTO userDto =
        buildUserDTO(
            plainUsername,
            consultantCreationInput.getEmail(),
            consultantCreationInput.getTenantId());

    this.userAccountInputValidator.validateUserDTO(userDto);

    CreatedIdentity response =
        identityClient.createUser(
            userDto, consultantCreationInput.getFirstName(), consultantCreationInput.getLastName());

    return CreatedIdentity.requireUserId(response);
  }

  private static Consultant buildConsultantDataForRollback(
      ConsultantCreationInput consultantCreationInput, String keycloakUserId) {
    return Consultant.builder()
        .id(keycloakUserId)
        .tenantId(consultantCreationInput.getTenantId())
        .username(consultantCreationInput.getEncodedUsername())
        .firstName(consultantCreationInput.getFirstName())
        .lastName(consultantCreationInput.getLastName())
        .email(consultantCreationInput.getEmail())
        .magicLinkLoginEnabled(false)
        .build();
  }

  private Consultant buildConsultant(
      ConsultantCreationInput consultantCreationInput, String keycloakUserId, String matrixUserId) {

    var consultant =
        Consultant.builder()
            .id(keycloakUserId)
            .idOld(consultantCreationInput.getIdOld())
            .username(consultantCreationInput.getEncodedUsername())
            .firstName(consultantCreationInput.getFirstName())
            .lastName(consultantCreationInput.getLastName())
            .email(consultantCreationInput.getEmail())
            .absent(isTrue(consultantCreationInput.isAbsent()))
            .absenceMessage(consultantCreationInput.getAbsenceMessage())
            .displayName(consultantCreationInput.getDisplayName())
            .internalDisplayName(consultantCreationInput.getInternalDisplayName())
            .salutation(consultantCreationInput.getSalutation())
            .position(consultantCreationInput.getPosition())
            .title(consultantCreationInput.getTitle())
            .adminRemarks(consultantCreationInput.getAdminRemarks())
            .teamConsultant(consultantCreationInput.isTeamConsultant())
            .matrixUserId(matrixUserId)
            .encourage2fa(true)
            .twoFactorRequired(consultantCreationInput.isTwoFactorRequired())
            .passwordChangeRequired(consultantCreationInput.isPasswordChangeRequired())
            .magicLinkLoginEnabled(false)
            .notifyEnquiriesRepeating(true)
            .notifyNewChatMessageFromAdviceSeeker(true)
            .languageFormal(consultantCreationInput.isLanguageFormal())
            .languages(Set.of())
            .createDate(consultantCreationInput.getCreateDate())
            .updateDate(consultantCreationInput.getUpdateDate())
            .tenantId(consultantCreationInput.getTenantId())
            .status(ConsultantStatus.CREATED)
            .walkThroughEnabled(false)
            .languageCode(LanguageCode.de)
            .notificationsEnabled(true)
            .notificationsSettings(serializeToJsonString(allActiveNotifications()))
            .build();

    consultant.assignInitialTopics(
        consultantCreationInput.getTopicIds(), consultantCreationInput.getTopicIdsByAgencyId());
    // Normalised in one shared place so a half avatar choice can never be persisted.
    ConsultantAvatars.apply(
        consultant,
        ConsultantAvatarKind.fromNameOrNull(consultantCreationInput.getAvatarKind()),
        consultantCreationInput.getAvatarId());
    consultantPublicSlugService.applyAdminSlug(consultant, consultantCreationInput.getPublicSlug());
    return consultant;
  }

  private NotificationsSettingsDTO allActiveNotifications() {
    NotificationsSettingsDTO notificationsSettingsDTO = new NotificationsSettingsDTO();
    notificationsSettingsDTO.setReassignmentNotificationEnabled(true);
    notificationsSettingsDTO.setInitialEnquiryNotificationEnabled(true);
    notificationsSettingsDTO.setAppointmentNotificationEnabled(true);
    notificationsSettingsDTO.setNewChatMessageNotificationEnabled(true);
    return notificationsSettingsDTO;
  }

  private UserDTO buildUserDTO(String username, String email, Long tenantId) {
    UserDTO userDto = new UserDTO();
    // MATRIX MIGRATION: Don't encrypt username here - use it as-is (already plain from
    // getUserName())
    userDto.setUsername(username);
    userDto.setEmail(email);
    userDto.setTenantId(tenantId);
    return userDto;
  }

  /**
   * Enforces the tenant's licensed user limit, when one is configured.
   *
   * <p>{@code TenantDTO.licensing} is optional in the tenant admin contract: every tenant created
   * through the invite flow has {@code licensing_allowed_users = NULL} — only the seed tenant
   * carries a number. A missing cap therefore means <em>no limit</em> and must not refuse creation;
   * unboxing it straight into the comparison used to kill consultant creation for every new tenant
   * with a bare 500, and the previous {@code assert nonNull(...)} guard never executed in
   * production because the JVM strips assertions unless it is started with {@code -ea}.
   *
   * <p>Only states in which the limit cannot be established at all refuse creation: an unresolvable
   * tenant id is a plain 400, and an unreadable tenant is reported as a named {@code
   * TENANT_LICENSING_NOT_CONFIGURED} 400 that the admin UI can render — silently treating a
   * TenantService outage as "unlimited" would let creations slip past a limit that is merely
   * unreadable at that moment.
   */
  private void assertLicensesNotExceeded(CreateConsultantDTO createConsultantDTO) {
    if (!multiTenancyEnabled) {
      return;
    }

    var tenantId = createConsultantDTO.getTenantId();
    if (isNull(tenantId)) {
      // ensureTenantIdResolved only throws for a superadmin (global) context, so a request whose
      // tenant is in neither the body, the access token nor the tenant context reaches here with
      // nothing resolved. Everything below is tenant-scoped: the lookup would be a doomed remote
      // call with a null id, and its failure would then be misreported as a licensing problem.
      throw new BadRequestException(
          "TenantId could not be resolved for the consultant to be created");
    }

    TenantDTO tenant;
    try {
      tenant = tenantAdminService.getTenantById(tenantId);
    } catch (RestClientException exception) {
      log.warn(
          "TenantService could not be reached for tenant {}; refusing consultant creation because"
              + " its licensed user limit cannot be established.",
          tenantId,
          exception);
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.TENANT_LICENSING_NOT_CONFIGURED);
    }
    if (isNull(tenant)) {
      log.warn(
          "TenantService returned no tenant {}; refusing consultant creation because its licensed"
              + " user limit cannot be established.",
          tenantId);
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.TENANT_LICENSING_NOT_CONFIGURED);
    }

    // No configured limit means no limit — the invite-flow default, see the javadoc above.
    var licensing = tenant.getLicensing();
    Integer allowedNumberOfUsers = isNull(licensing) ? null : licensing.getAllowedNumberOfUsers();
    if (isNull(allowedNumberOfUsers)) {
      return;
    }

    // Licenses are counted per tenant, so always scope the active-consultant count to the
    // target tenant. Relying on the ambient tenant filter for the current context counts
    // consultants across all tenants, which falsely triggers NUMBER_OF_LICENSES_EXCEEDED when a
    // tenant admin creates a consultant.
    long numberOfActiveConsultants = consultantService.getNumberOfActiveConsultants(tenantId);
    if (numberOfActiveConsultants >= allowedNumberOfUsers) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.NUMBER_OF_LICENSES_EXCEEDED);
    }
  }

  private void addGroupChatConsultantRole(
      CreateConsultantDTO createConsultantDTO, Set<String> roles) {
    if (Boolean.TRUE.equals(createConsultantDTO.getIsGroupchatConsultant())) {
      roles.add(GROUP_CHAT_CONSULTANT.getValue());
    }
  }

  public void rollbackCreateNewConsultant(Consultant newConsultant) {
    log.info("Rollback creation of consultant with id {}", newConsultant.getId());
    rollbackFacade.rollbackConsultantAccount(newConsultant);
  }

  private boolean isGlobalTenantContext() {
    Long effectiveTenantId = resolveEffectiveTenantId();
    return effectiveTenantId != null && effectiveTenantId == 0L;
  }

  private Long resolveEffectiveTenantId() {
    Long tokenTenantId = getTenantIdFromAccessToken();
    if (tokenTenantId != null) {
      return tokenTenantId;
    }
    return TenantContext.getCurrentTenant();
  }

  private Long getTenantIdFromAccessToken() {
    try {
      String accessToken = authenticatedUser.getAccessToken();
      if (accessToken == null || accessToken.isBlank()) {
        return null;
      }
      String[] tokenParts = accessToken.split("\\.");
      if (tokenParts.length < 2) {
        return null;
      }
      String payload =
          new String(Base64.getUrlDecoder().decode(tokenParts[1]), StandardCharsets.UTF_8);
      JsonNode payloadNode = objectMapper.readTree(payload);
      JsonNode tenantIdNode = payloadNode.get("tenantId");
      if (tenantIdNode == null || tenantIdNode.isNull()) {
        return null;
      }
      if (tenantIdNode.isNumber()) {
        return tenantIdNode.asLong();
      }
      if (tenantIdNode.isTextual()) {
        String tenantIdText = tenantIdNode.asText();
        if (tenantIdText.isBlank()) {
          return null;
        }
        return Long.parseLong(tenantIdText);
      }
      return null;
    } catch (Exception exception) {
      return null;
    }
  }
}
