package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AdminFilter;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminListPreferencesDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminListSortDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyContactCoverageDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyContactCoverageRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyContactPersonAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDeletionPreviewDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDeletionResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyTypeDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerFilter;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerReactivationRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChangeConsultantTenantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAgencyResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantFilter;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantTenantChangeResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ContactAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAdminAgencyRelationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DeletionPauseRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GrantConsultantIdentityDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PatchAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.RootDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAdminResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionFilter;
import de.caritas.cob.userservice.api.adapters.web.dto.Sort;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantAdminLoginEmailsDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantContactPersonDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionBlockersDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateAgencyAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateContactPersonDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateTenantAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateTenantContactPersonDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserIdentitiesDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ViolationDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.AdminDtoMapper;
import de.caritas.cob.userservice.api.admin.facade.AdminUserFacade;
import de.caritas.cob.userservice.api.admin.facade.AskerUserAdminFacade;
import de.caritas.cob.userservice.api.admin.facade.ConsultantAdminFacade;
import de.caritas.cob.userservice.api.admin.facade.ConsultantDeletionFacade;
import de.caritas.cob.userservice.api.admin.hallink.RootDTOBuilder;
import de.caritas.cob.userservice.api.admin.report.service.ViolationReportGenerator;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyDeletionCascadeService;
import de.caritas.cob.userservice.api.admin.service.consultant.create.GrantConsultantIdentityService;
import de.caritas.cob.userservice.api.admin.service.contactperson.ContactPersonAdminService;
import de.caritas.cob.userservice.api.admin.service.listpreference.AdminListPreferenceService;
import de.caritas.cob.userservice.api.admin.service.listpreference.AdminListPreferenceService.ListSort;
import de.caritas.cob.userservice.api.admin.service.session.SessionAdminService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantDeletionBlockerService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantDeletionCascadeService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.PageBounds;
import de.caritas.cob.userservice.api.helper.PasswordPolicy;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.port.out.SearchFilter;
import de.caritas.cob.userservice.api.service.identity.UserIdentitiesService;
import de.caritas.cob.userservice.generated.api.adapters.web.controller.UseradminApi;
import io.swagger.annotations.Api;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Controller to handle all session admin requests. */
@RestController
@Validated
@RequiredArgsConstructor
@Slf4j
@Api(tags = "admin-user-controller")
public class UserAdminController implements UseradminApi {

  @org.springframework.beans.factory.annotation.Autowired
  private IdentityObservationHttpAdapter identityObservationHttpAdapter;

  @Override
  public ResponseEntity<
          de.caritas.cob.userservice.api.adapters.web.dto.IdentityObservationResponseDTO>
      observeIdentityOccupancy(
          de.caritas.cob.userservice.api.adapters.web.dto.IdentityObservationRequestDTO request) {
    return identityObservationHttpAdapter.observeIdentityOccupancy(request);
  }

  private final @NonNull SessionAdminService sessionAdminService;
  private final @NonNull ViolationReportGenerator violationReportGenerator;
  private final @NonNull ConsultantAdminFacade consultantAdminFacade;
  private final @NonNull ConsultantDeletionFacade consultantDeletionFacade;
  private final @NonNull AskerUserAdminFacade askerUserAdminFacade;
  private final @NonNull AdminUserFacade adminUserFacade;
  private final @NonNull AdminDtoMapper adminDtoMapper;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull GrantConsultantIdentityService grantConsultantIdentityService;
  private final @NonNull UserIdentitiesService userIdentitiesService;
  private final @NonNull AdminListPreferenceService adminListPreferenceService;
  private final @NonNull de.caritas.cob.userservice.api.service.accountinvite
          .ExistingAccountSetupIssuer
      accountSetupIssuer;
  private final @NonNull UserHelper userHelper;
  private final @NonNull TenantDeletionBlockerService tenantDeletionBlockerService;
  private final @NonNull AgencyDeletionCascadeService agencyDeletionCascadeService;
  private final @NonNull TenantDeletionCascadeService tenantDeletionCascadeService;
  private final @NonNull ContactPersonAdminService contactPersonAdminService;

  /** Never typed by anyone and valid until the setup link expires, so length costs nothing. */
  static final int SETUP_ONLY_PASSWORD_LENGTH = 32;

  /**
   * Creates the root hal based navigation entity.
   *
   * @return an entity containing the available navigation hal links
   */
  @Override
  public ResponseEntity<RootDTO> getRoot() {
    RootDTO rootDTO = new RootDTOBuilder().buildRootDTO();
    return ResponseEntity.ok(rootDTO);
  }

  /** The caller's own saved user-list sorts, keyed by tab (#1263). */
  @Override
  public ResponseEntity<AdminListPreferencesDTO> getOwnAdminListPreferences() {
    var sorts = new LinkedHashMap<String, AdminListSortDTO>();
    adminListPreferenceService
        .findOwnSorts(authenticatedUser.getUserId())
        .forEach(
            (tab, sort) ->
                sorts.put(tab, new AdminListSortDTO().field(sort.field()).order(sort.order())));
    return ResponseEntity.ok(new AdminListPreferencesDTO().sorts(sorts));
  }

  /** Saves the caller's last chosen sort for one user-list tab (#1263). */
  @Override
  public ResponseEntity<Void> putOwnAdminListSort(String tab, AdminListSortDTO sort) {
    adminListPreferenceService.saveOwnSort(
        authenticatedUser.getUserId(), tab, new ListSort(sort.getField(), sort.getOrder()));
    return ResponseEntity.noContent().build();
  }

  /**
   * Entry point to retrieve sessions.
   *
   * @param page Number of page where to start in the query (1 = first page) (required)
   * @param perPage Number of items which are being returned (required)
   * @param sessionFilter The filters to restrict results (optional)
   * @return an entity containing the filtered sessions
   */
  @Override
  public ResponseEntity<SessionAdminResultDTO> getSessions(
      Integer page, Integer perPage, SessionFilter sessionFilter) {
    PageBounds.directory(page, perPage);
    SessionAdminResultDTO sessionAdminResultDTO =
        this.sessionAdminService.findSessions(page, perPage, sessionFilter);
    return ResponseEntity.ok(sessionAdminResultDTO);
  }

  /**
   * Entry point to create a new consultant.
   *
   * @param createConsultantDTO (required)
   * @return {@link ConsultantAdminResponseDTO}
   */
  @Override
  public ResponseEntity<ConsultantAdminResponseDTO> createConsultant(
      CreateConsultantDTO createConsultantDTO) {

    // MATRIX MIGRATION: Capture plain username for Matrix user creation
    // CreateConsultantDTO doesn't use EncodeUsernameJsonDeserializer, so username is plain
    de.caritas.cob.userservice.api.helper.PlainCredentialsHolder.set(
        createConsultantDTO.getUsername(), null);

    createConsultantDTO.setEmail(createConsultantDTO.getEmail().toLowerCase(Locale.ROOT));
    // #1144: the setup e-mail is the way in, so the first password is one nobody knows. It is
    // generated here, not in the saga, because the setup issuer below needs the same value. An
    // empty password never gets here: the request validation answers 400.
    requireMinimumPasswordLength(createConsultantDTO.getPassword());
    if (createConsultantDTO.getPassword() == null) {
      createConsultantDTO.setPassword(userHelper.getRandomPassword(SETUP_ONLY_PASSWORD_LENGTH));
    }
    var consultant = consultantAdminFacade.createNewConsultant(createConsultantDTO);
    accountSetupIssuer.issueAfterCreation(
        de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole.COUNSELLOR,
        consultant.getEmbedded().getId(),
        createConsultantDTO.getPassword());

    return ResponseEntity.ok(consultant);
  }

  /**
   * Completes the chat (Matrix) provisioning of a consultant created while the chat server was
   * unreachable.
   *
   * <p>Idempotent: a consultant that already owns a chat identity is answered {@code 200} and left
   * unchanged. A chat server that is still down answers {@code 424}.
   *
   * @param consultantId the id of the consultant to repair (required)
   * @return {@link ConsultantAdminResponseDTO} carrying the resulting {@code chatIdentityStatus}
   */
  @Override
  public ResponseEntity<ConsultantAdminResponseDTO> repairConsultantChatIdentity(
      @PathVariable String consultantId) {
    return ResponseEntity.ok(this.consultantAdminFacade.repairConsultantChatIdentity(consultantId));
  }

  /**
   * Grants an existing admin user a full functional consultant identity (multi-identity
   * foundation). Mirrors {@link #createConsultant} and returns the created consultant identity.
   *
   * <p>Mapped to both {@code /useradmin/admins/{adminId}/grant-consultant-identity} (direct) and
   * the {@code /service}-prefixed variant (via API gateway) so internal service calls work without
   * relying on the gateway to strip the {@code /service} prefix.
   *
   * @param adminId the Keycloak id of the existing admin user (required)
   * @param grantConsultantIdentityDTO the consultant-specific attributes (required)
   * @return {@link ConsultantAdminResponseDTO}
   */
  @PostMapping(
      value = {
        "/useradmin/admins/{adminId}/grant-consultant-identity",
        "/service/useradmin/admins/{adminId}/grant-consultant-identity"
      },
      produces = "application/hal+json",
      consumes = "application/json")
  public ResponseEntity<ConsultantAdminResponseDTO> grantConsultantIdentity(
      @PathVariable String adminId,
      @Valid @RequestBody GrantConsultantIdentityDTO grantConsultantIdentityDTO) {
    var consultant =
        grantConsultantIdentityService.grantConsultantIdentityToAdmin(
            adminId, grantConsultantIdentityDTO);
    return ResponseEntity.ok(consultant);
  }

  /**
   * Returns which platform identities the given user currently holds (admin row, non-deleted
   * consultant row and Keycloak realm roles). Data source for the admin-panel "has rights
   * elsewhere" badge.
   *
   * <p>Mapped to both {@code /useradmin/users/{userId}/identities} (direct) and the {@code
   * /service}-prefixed variant (via API gateway).
   *
   * @param userId the Keycloak id of the user (required)
   * @return {@link UserIdentitiesDTO}
   */
  @GetMapping(
      value = {
        "/useradmin/users/{userId}/identities",
        "/service/useradmin/users/{userId}/identities"
      })
  public ResponseEntity<UserIdentitiesDTO> getUserIdentities(@PathVariable String userId) {
    return ResponseEntity.ok(this.userIdentitiesService.getUserIdentities(userId));
  }

  /**
   * GET /useradmin/report : Returns an generated report containing data integration violations.
   * [Authorization: Role: user-admin].
   *
   * @return generated {@link ViolationDTO} list
   */
  @Override
  public ResponseEntity<List<ViolationDTO>> generateViolationReport() {
    return ResponseEntity.ok(this.violationReportGenerator.generateReport());
  }

  /**
   * Entry point to create a new consultant [Authorization: Role: user-admin].
   *
   * @param consultantId Consultant Id (required)
   * @param createConsultantAgencyDTO (required)
   */
  @Override
  public ResponseEntity<Void> createConsultantAgency(
      @PathVariable String consultantId, CreateConsultantAgencyDTO createConsultantAgencyDTO) {
    this.consultantAdminFacade.createNewConsultantAgency(consultantId, createConsultantAgencyDTO);
    return new ResponseEntity<>(HttpStatus.CREATED);
  }

  @Override
  public ResponseEntity<Void> setConsultantAgencies(
      String consultantId, List<CreateConsultantAgencyDTO> agencyList) {
    this.consultantAdminFacade.setConsultantAgencies(consultantId, agencyList);
    return ResponseEntity.ok().build();
  }

  /**
   * Moves a consultant to another Träger; their cases stay with the old one [platform admin only].
   *
   * @param consultantId Consultant Id (required)
   * @param changeConsultantTenantDTO the new Träger, its centres and topics (required)
   */
  @Override
  public ResponseEntity<ConsultantTenantChangeResultDTO> changeConsultantTenant(
      @PathVariable String consultantId, ChangeConsultantTenantDTO changeConsultantTenantDTO) {
    return ResponseEntity.ok(
        consultantAdminFacade.changeConsultantTenant(consultantId, changeConsultantTenantDTO));
  }

  /**
   * Entry point to delete a consultant agency relation.
   *
   * @param consultantId Consultant Id (required)
   * @param agencyId Agency Id (required)
   */
  @Override
  public ResponseEntity<Void> deleteConsultantAgency(String consultantId, Long agencyId) {
    this.consultantAdminFacade.markConsultantAgencyForDeletion(consultantId, agencyId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  /**
   * Entry point to mark a consultant for deletion, with 48 hours to cancel. The delete dialog
   * deletes at once with {@link ConsultantDeletionController}.
   *
   * @param consultantId consultant id (required)
   */
  @DeleteMapping(
      value = {
        "/useradmin/consultants/{consultantId}",
        "/service/useradmin/consultants/{consultantId}"
      })
  @Override
  public ResponseEntity<Void> markConsultantForDeletion(
      @PathVariable String consultantId,
      @RequestParam(required = false, defaultValue = "false") Boolean forceDeleteSessions) {
    consultantDeletionFacade.requireDeletableWithoutDecision(consultantId);
    this.consultantAdminFacade.markConsultantForDeletion(consultantId, forceDeleteSessions);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @PostMapping(
      value = {
        "/useradmin/consultants/{consultantId}/deletion/pause",
        "/service/useradmin/consultants/{consultantId}/deletion/pause"
      })
  public ResponseEntity<Void> pauseConsultantDeletion(
      @PathVariable String consultantId,
      @Valid @RequestBody DeletionPauseRequestDTO deletionPauseRequestDTO) {
    this.consultantAdminFacade.pauseConsultantDeletion(
        consultantId,
        deletionPauseRequestDTO.getReason(),
        deletionPauseRequestDTO.getMonths(),
        authenticatedUser.getUserId());
    return new ResponseEntity<>(HttpStatus.OK);
  }

  /** Cancels a consultant deletion while it is still within the safeguard window. */
  @PostMapping(
      value = {
        "/useradmin/consultants/{consultantId}/deletion/cancel",
        "/service/useradmin/consultants/{consultantId}/deletion/cancel"
      })
  public ResponseEntity<Void> cancelConsultantDeletion(@PathVariable String consultantId) {
    this.consultantAdminFacade.cancelConsultantDeletion(consultantId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  /**
   * Entry point to update a consultant. Accepts the full {@link UpdateAdminConsultantDTO} including
   * an optional {@code topicIds} list that fully replaces the consultant's current topics (add new
   * ids, drop removed ids).
   *
   * <p>Mapped to both {@code /useradmin/consultants/{consultantId}} (direct) and {@code
   * /service/useradmin/consultants/{consultantId}} (via API gateway) so Postman and internal
   * service calls work without relying on the gateway to strip the {@code /service} prefix.
   *
   * @param consultantId consultant id (required)
   * @param updateConsultantDTO update payload (required)
   * @return {@link ConsultantAdminResponseDTO}
   */
  @PutMapping(
      value = {
        "/useradmin/consultants/{consultantId}",
        "/service/useradmin/consultants/{consultantId}"
      },
      produces = "application/hal+json",
      consumes = "application/json")
  @Override
  public ResponseEntity<ConsultantAdminResponseDTO> updateConsultant(
      @PathVariable String consultantId, UpdateAdminConsultantDTO updateConsultantDTO) {
    return ResponseEntity.ok(performUpdate(consultantId, updateConsultantDTO));
  }

  private ConsultantAdminResponseDTO performUpdate(
      String consultantId, UpdateAdminConsultantDTO updateConsultantDTO) {
    if (updateConsultantDTO.getEmail() != null) {
      updateConsultantDTO.setEmail(updateConsultantDTO.getEmail().toLowerCase(Locale.ROOT));
    }
    return consultantAdminFacade.updateConsultant(consultantId, updateConsultantDTO);
  }

  /**
   * Entry point to get a specific consultant.
   *
   * @param consultantId consultant id (required)
   * @return {@link ConsultantAdminResponseDTO}
   */
  @Override
  public ResponseEntity<ConsultantAdminResponseDTO> getConsultant(
      @PathVariable String consultantId) {
    ConsultantAdminResponseDTO responseDTO =
        this.consultantAdminFacade.findConsultant(consultantId);
    return ResponseEntity.ok(responseDTO);
  }

  /**
   * Entry point to retrieve consultants.
   *
   * @param page Number of page where to start in the query (1 &#x3D; first page) (required)
   * @param perPage Number of items which are being returned per page (required)
   * @param consultantFilter The filter parameters to search for. If no filter is set all consultant
   *     are being returned. (optional)
   * @return an entity containing the filtered sessions
   */
  @Override
  public ResponseEntity<ConsultantSearchResultDTO> getConsultants(
      Integer page, Integer perPage, ConsultantFilter consultantFilter, Sort sort) {
    PageBounds.directory(page, perPage);
    var resultDTO =
        this.consultantAdminFacade.findFilteredConsultants(page, perPage, consultantFilter, sort);
    return ResponseEntity.ok(resultDTO);
  }

  /**
   * GET /useradmin/agencies/{agencyId}/consultants: Returns all consultants for the agency.
   *
   * @param agencyId Agency Id (required)
   * @return {@link AgencyConsultantResponseDTO}
   */
  @Override
  public ResponseEntity<AgencyConsultantResponseDTO> getAgencyConsultants(String agencyId) {
    var resultDTO = this.consultantAdminFacade.findConsultantsForAgency(agencyId);
    return ResponseEntity.ok(resultDTO);
  }

  /**
   * GET /useradmin/consultant/{consultantId}/agencies: Returns all Agencies for the consultant with
   * given id.
   *
   * @param consultantId Consultant Id (required)
   * @return {@link ConsultantAgencyResponseDTO}s
   */
  @Override
  public ResponseEntity<ConsultantAgencyResponseDTO> getConsultantAgencies(
      @PathVariable String consultantId) {
    var consultantAgencies = this.consultantAdminFacade.findConsultantAgencies(consultantId);
    return ResponseEntity.ok(consultantAgencies);
  }

  /**
   * Entry point to handle consultant data when agency type changes.
   *
   * @param agencyId the id of the changed agency
   * @param agencyTypeDTO contains the target type
   */
  @Override
  public ResponseEntity<Void> changeAgencyType(Long agencyId, AgencyTypeDTO agencyTypeDTO) {
    this.consultantAdminFacade.changeAgencyType(agencyId, agencyTypeDTO);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  /**
   * Stamps the centre's unstamped cases before AgencyService changes its case sharing setting.
   *
   * @param agencyId the id of the agency whose setting changes
   */
  @Override
  public ResponseEntity<Void> stampCaseSharingBeforeSettingChange(Long agencyId) {
    this.consultantAdminFacade.stampCaseSharingBeforeSettingChange(agencyId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  /**
   * GET /useradmin/askers: advice seekers within the caller's reach, newest first.
   *
   * @param page page to return, 1-based (required)
   * @param perPage page size, at most 100 (required)
   * @param filter username, agency and (platform admins only) Träger
   * @return the page and the total number of matches
   */
  @Override
  public ResponseEntity<AskerSearchResultDTO> getAskers(
      Integer page, Integer perPage, AskerFilter filter) {
    return ResponseEntity.ok(askerUserAdminFacade.findAskers(page, perPage, filter));
  }

  /**
   * Entry point to mark a asker for deletion.
   *
   * @param askerId asker id (required)
   */
  @Override
  public ResponseEntity<Void> markAskerForDeletion(String askerId) {
    this.askerUserAdminFacade.markAskerForDeletion(askerId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @PostMapping(
      value = {
        "/useradmin/askers/{askerId}/deletion/pause",
        "/service/useradmin/askers/{askerId}/deletion/pause"
      })
  public ResponseEntity<Void> pauseAskerDeletion(
      @PathVariable String askerId,
      @Valid @RequestBody DeletionPauseRequestDTO deletionPauseRequestDTO) {
    this.askerUserAdminFacade.pauseAskerDeletion(
        askerId,
        deletionPauseRequestDTO.getReason(),
        deletionPauseRequestDTO.getMonths(),
        authenticatedUser.getUserId());
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @PostMapping(
      value = {
        "/useradmin/askers/deletion/reactivate",
        "/service/useradmin/askers/deletion/reactivate"
      },
      consumes = "application/json")
  public ResponseEntity<Void> reactivateAsker(
      @Valid @RequestBody AskerReactivationRequestDTO reactivationRequest) {
    askerUserAdminFacade.reactivateAsker(reactivationRequest);
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<AskerResponseDTO> getAsker(String askerId) {
    AskerResponseDTO response = this.askerUserAdminFacade.getAsker(askerId);
    return new ResponseEntity<>(response, HttpStatus.OK);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> createTenantAdmin(CreateAdminDTO createAgencyAdminDTO) {
    requireMinimumPasswordLength(createAgencyAdminDTO.getPassword());
    createAgencyAdminDTO.setEmail(createAgencyAdminDTO.getEmail().toLowerCase(Locale.ROOT));
    var admin = adminUserFacade.createNewTenantAdmin(createAgencyAdminDTO);

    return ResponseEntity.ok(admin);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> createAgencyAdmin(final CreateAdminDTO createAdminDTO) {
    // Same normalisation as every sibling here. Without it this was the one account path
    // that stored the address as typed, so the same person could end up with two
    // differently-cased identities depending on which screen created them.
    requireMinimumPasswordLength(createAdminDTO.getPassword());
    createAdminDTO.setEmail(createAdminDTO.getEmail().toLowerCase(Locale.ROOT));
    var admin = this.adminUserFacade.createNewAgencyAdmin(createAdminDTO);
    return ResponseEntity.ok(admin);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> getAgencyAdmin(final String adminId) {
    return new ResponseEntity<>(this.adminUserFacade.findAgencyAdmin(adminId), HttpStatus.OK);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> getTenantAdmin(final String adminId) {
    return new ResponseEntity<>(this.adminUserFacade.findTenantAdmin(adminId), HttpStatus.OK);
  }

  @Override
  public ResponseEntity<List<AdminResponseDTO>> getTenantAdmins(final Integer tenantId) {
    return new ResponseEntity<>(this.adminUserFacade.findTenantAdmins(tenantId), HttpStatus.OK);
  }

  @Override
  public ResponseEntity<List<TenantAdminLoginEmailsDTO>> getTenantAdminLoginEmails(
      List<Long> tenantIds) {
    return ResponseEntity.ok(adminUserFacade.findTenantAdminLoginEmails(tenantIds));
  }

  /** What still blocks deleting the Träger; asked by TenantService before it deletes (#1466). */
  @Override
  public ResponseEntity<TenantDeletionBlockersDTO> getTenantDeletionBlockers(final Long tenantId) {
    return ResponseEntity.ok(tenantDeletionBlockerService.findBlockers(tenantId));
  }

  /** What deleting the Beratungsstelle would delete (ORISO-Admin#1524). */
  @Override
  public ResponseEntity<AgencyDeletionPreviewDTO> getAgencyDeletionPreview(final Long agencyId) {
    return ResponseEntity.ok(agencyDeletionCascadeService.preview(agencyId));
  }

  /** Deletes what belongs to the Beratungsstelle; called by AgencyService (ORISO-Admin#1524). */
  @Override
  public ResponseEntity<AgencyDeletionResultDTO> markAgencyContentsForDeletion(
      final Long agencyId) {
    return ResponseEntity.ok(agencyDeletionCascadeService.cascade(agencyId));
  }

  /** Marks everything of the Träger for deletion; called by TenantService (ORISO-Admin#1525). */
  @Override
  public ResponseEntity<TenantDeletionResultDTO> markTenantContentsForDeletion(
      final Long tenantId) {
    return ResponseEntity.ok(tenantDeletionCascadeService.cascade(tenantId));
  }

  /** Contact person of a counselling centre (ORISO-Admin#1534). */
  @Override
  public ResponseEntity<AgencyContactPersonAdminDTO> getAgencyContactPerson(
      Long agencyId, Long tenantId) {
    return ResponseEntity.ok(contactPersonAdminService.getAgencyContactPerson(agencyId, tenantId));
  }

  @Override
  public ResponseEntity<AgencyContactPersonAdminDTO> updateAgencyContactPerson(
      Long agencyId, UpdateContactPersonDTO updateContactPersonDTO, Long tenantId) {
    return ResponseEntity.ok(
        contactPersonAdminService.updateAgencyContactPerson(
            agencyId, tenantId, updateContactPersonDTO));
  }

  @Override
  public ResponseEntity<List<ContactAdminDTO>> getAgencyContactPersonCandidates(
      Long agencyId, Long tenantId) {
    return ResponseEntity.ok(
        contactPersonAdminService.getAgencyContactPersonCandidates(agencyId, tenantId));
  }

  /** Träger default contact person and general contact e-mail (ORISO-Admin#1534). */
  @Override
  public ResponseEntity<TenantContactPersonDTO> getTenantContactPerson(Long tenantId) {
    return ResponseEntity.ok(contactPersonAdminService.getTenantContactPerson(tenantId));
  }

  @Override
  public ResponseEntity<TenantContactPersonDTO> updateTenantContactPerson(
      Long tenantId, UpdateTenantContactPersonDTO updateTenantContactPersonDTO) {
    return ResponseEntity.ok(
        contactPersonAdminService.updateTenantContactPerson(
            tenantId, updateTenantContactPersonDTO));
  }

  @Override
  public ResponseEntity<List<ContactAdminDTO>> getTenantContactPersonCandidates(Long tenantId) {
    return ResponseEntity.ok(contactPersonAdminService.getTenantContactPersonCandidates(tenantId));
  }

  /** Which centres have a contact person, for the admin dashboard (ORISO-Admin#1534). */
  @Override
  public ResponseEntity<List<AgencyContactCoverageDTO>> getAgencyContactCoverage(
      AgencyContactCoverageRequestDTO agencyContactCoverageRequestDTO) {
    return ResponseEntity.ok(
        contactPersonAdminService.getAgencyContactCoverage(agencyContactCoverageRequestDTO));
  }

  @Override
  public ResponseEntity<List<Long>> getAdminAgencies(@PathVariable String adminId) {
    var adminAgencies = this.adminUserFacade.findAgencyIdsOfAdminInCallerScope(adminId);
    return ResponseEntity.ok(adminAgencies);
  }

  @Override
  public ResponseEntity<AdminSearchResultDTO> getAgencyAdmins(
      final Integer page, final Integer perPage, final AdminFilter filter, final Sort sort) {
    PageBounds.directory(page, perPage);
    return new ResponseEntity<>(
        this.adminUserFacade.findFilteredAdminsAgency(page, perPage, filter, sort), HttpStatus.OK);
  }

  @Override
  public ResponseEntity<Void> deleteAgencyAdmin(final String adminId) {
    this.adminUserFacade.deleteAgencyAdmin(adminId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @Override
  public ResponseEntity<Void> deleteTenantAdmin(final String adminId) {
    this.adminUserFacade.deleteTenantAdmin(adminId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> updateAgencyAdmin(
      final String adminId, UpdateAgencyAdminDTO updateAgencyAdminDTO) {
    updateAgencyAdminDTO.setEmail(updateAgencyAdminDTO.getEmail().toLowerCase(Locale.ROOT));
    var admin = adminUserFacade.updateAgencyAdmin(adminId, updateAgencyAdminDTO);

    return new ResponseEntity<>(admin, HttpStatus.OK);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> updateTenantAdmin(
      final String adminId, UpdateTenantAdminDTO updateTenantAdminDTO) {
    updateTenantAdminDTO.setEmail(updateTenantAdminDTO.getEmail().toLowerCase(Locale.ROOT));
    var admin = adminUserFacade.updateTenantAdmin(adminId, updateTenantAdminDTO);

    return new ResponseEntity<>(admin, HttpStatus.OK);
  }

  @Override
  public ResponseEntity<Void> createAdminAgencyRelation(
      final String adminId, final CreateAdminAgencyRelationDTO createAdminAgencyRelationDTO) {
    this.adminUserFacade.createNewAdminAgencyRelation(adminId, createAdminAgencyRelationDTO);
    return new ResponseEntity<>(HttpStatus.CREATED);
  }

  @Override
  public ResponseEntity<Void> deleteAdminAgencyRelation(final String adminId, final Long agencyId) {
    this.adminUserFacade.deleteAdminAgencyRelation(adminId, agencyId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @Override
  public ResponseEntity<Void> setAdminAgenciesRelation(
      final String adminId, final List<CreateAdminAgencyRelationDTO> newAdminAgencyRelationDTOs) {
    this.adminUserFacade.setAdminAgenciesRelation(adminId, newAdminAgencyRelationDTOs);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  @Override
  public ResponseEntity<AdminResponseDTO> patchAdminData(PatchAdminDTO patchAdminDTO) {
    AdminResponseDTO adminResponseDTO = this.adminUserFacade.patchAdminUserData(patchAdminDTO);
    return new ResponseEntity<>(adminResponseDTO, HttpStatus.OK);
  }

  @Override
  public ResponseEntity<AdminSearchResultDTO> searchAgencyAdmins(
      String query,
      Integer page,
      Integer perPage,
      String field,
      String order,
      Long tenantId,
      List<Long> agencyId) {
    PageBounds.directory(page, perPage);
    String decodedInfix = determineDecodedInfix(query);
    var isAscending = order.equalsIgnoreCase("asc");
    var mappedField = adminDtoMapper.mappedFieldOf(field);
    var filter = new SearchFilter(tenantId, agencyId);
    var resultMap =
        adminUserFacade.findAgencyAdminsByInfix(
            decodedInfix, filter, page - 1, perPage, mappedField, isAscending);
    var result =
        adminDtoMapper.adminSearchResultOf(resultMap, query, page, perPage, field, order, filter);

    return ResponseEntity.ok(result);
  }

  @Override
  public ResponseEntity<AdminSearchResultDTO> searchTenantAdmins(
      String query, Integer page, Integer perPage, String field, String order, Long tenantId) {
    PageBounds.directory(page, perPage);
    String decodedInfix = determineDecodedInfix(query);
    var isAscending = order.equalsIgnoreCase("asc");
    var mappedField = adminDtoMapper.mappedFieldOf(field);
    var filter = new SearchFilter(tenantId, null);
    var resultMap =
        adminUserFacade.findTenantAdminsByInfix(
            decodedInfix, filter, page - 1, perPage, mappedField, isAscending);
    var result =
        adminDtoMapper.adminSearchResultOf(
            resultMap, query, page, perPage, field, order, filter, Admin.AdminType.TENANT);
    return ResponseEntity.ok(result);
  }

  /**
   * The published contract still says minLength 8, because raising it is a breaking change for
   * every generated client. The server enforces the one rule (16) here instead.
   */
  private static void requireMinimumPasswordLength(String password) {
    if (password != null && !PasswordPolicy.isLongEnough(password)) {
      throw new BadRequestException(
          "The password must be at least " + PasswordPolicy.MIN_LENGTH + " characters long");
    }
  }

  private String determineDecodedInfix(String query) {
    // Spring has already decoded the request parameter. A second pass corrupts literal % and +.
    return query.trim();
  }
}
