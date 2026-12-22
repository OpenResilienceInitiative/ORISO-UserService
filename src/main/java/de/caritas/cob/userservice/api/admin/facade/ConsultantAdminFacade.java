package de.caritas.cob.userservice.api.admin.facade;

import static de.caritas.cob.userservice.api.adapters.web.dto.AgencyTypeDTO.AgencyTypeEnum.DEFAULT_AGENCY;
import static de.caritas.cob.userservice.api.adapters.web.dto.AgencyTypeDTO.AgencyTypeEnum.TEAM_AGENCY;
import static java.util.Objects.nonNull;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyTypeDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChangeConsultantTenantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAgencyResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantFilter;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantTenantChangeResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.Sort;
import de.caritas.cob.userservice.api.adapters.web.dto.Sort.FieldEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.Sort.OrderEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateConsultantDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope.Target;
import de.caritas.cob.userservice.api.admin.service.agency.ConsultantAgencyAdminService;
import de.caritas.cob.userservice.api.admin.service.consultant.ConsultantAdminFilterService;
import de.caritas.cob.userservice.api.admin.service.consultant.ConsultantAdminService;
import de.caritas.cob.userservice.api.admin.service.consultant.ConsultantTenantChangeService;
import de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation.ConsultantAgencyRelationCreatorService;
import de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation.CreateConsultantAgencyDTOInputAdapter;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityService;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Facade to encapsulate admin functions for consultants. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ConsultantAdminFacade {

  private final @NonNull ConsultantAdminService consultantAdminService;
  private final @NonNull ConsultantAdminFilterService consultantAdminFilterService;
  private final @NonNull ConsultantAgencyAdminService consultantAgencyAdminService;
  private final @NonNull ConsultantAgencyRelationCreatorService
      consultantAgencyRelationCreatorService;

  private final @NonNull AuthenticatedUser authenticatedUser;

  private final @NonNull AgencyService agencyService;
  private final @NonNull de.caritas.cob.userservice.api.service.session.CaseSharingTypeChangeStamper
      caseSharingTypeChangeStamper;

  private final @NonNull ConsultantChatIdentityService consultantChatIdentityService;

  private final @NonNull AdminScope adminScope;
  private final @NonNull de.caritas.cob.userservice.api.admin.service.admin
          .AccountLoginStatusService
      accountStatus;

  private final @NonNull ConsultantTenantChangeService consultantTenantChangeService;

  @Value("${multitenancy.enabled}")
  private boolean multiTenancyEnabled;

  /**
   * Finds a consultant by given consultant id.
   *
   * @param consultantId the id of the consultant to search for
   * @return the generated {@link ConsultantResponseDTO}
   */
  public ConsultantAdminResponseDTO findConsultant(String consultantId) {
    adminScope.assertMay(Target.counsellor(consultantId));
    return withStatus(this.consultantAdminService.findConsultantById(consultantId));
  }

  /**
   * Searches for consultants by given {@link ConsultantFilter}, limits the result by perPage and
   * generates a {@link ConsultantSearchResultDTO} containing hal links.
   *
   * @param consultantFilter the filter object containing filter values
   * @param page the current requested page
   * @param perPage the amount of items in one page
   * @return the result list
   */
  public ConsultantSearchResultDTO findFilteredConsultants(
      Integer page, Integer perPage, ConsultantFilter consultantFilter, Sort sort) {
    sort = getValidSorter(sort);
    var filteredConsultants =
        this.consultantAdminFilterService.findFilteredConsultants(
            page, perPage, consultantFilter, sort);
    retrieveAndMergeAgenciesToConsultants(filteredConsultants);
    if (filteredConsultants != null)
      accountStatus.appendConsultantStatuses(filteredConsultants.getEmbedded());

    return filteredConsultants;
  }

  private Sort getValidSorter(Sort sort) {
    if (sort == null
        || Stream.of(FieldEnum.values()).noneMatch(providedSortFieldIgnoringCase(sort))) {
      sort = new Sort();
      sort.setField(FieldEnum.LAST_NAME);
      sort.setOrder(OrderEnum.ASC);
    }
    return sort;
  }

  private Predicate<FieldEnum> providedSortFieldIgnoringCase(Sort sort) {
    return field -> {
      if (nonNull(sort.getField())) {
        return field.getValue().equalsIgnoreCase(sort.getField().getValue());
      }
      return false;
    };
  }

  private void retrieveAndMergeAgenciesToConsultants(
      ConsultantSearchResultDTO filteredConsultants) {
    if (nonNull(filteredConsultants)) {
      var consultants =
          filteredConsultants.getEmbedded().stream()
              .map(ConsultantAdminResponseDTO::getEmbedded)
              .collect(Collectors.toSet());
      consultantAgencyAdminService.appendAgenciesForConsultants(consultants);
    }
  }

  /**
   * Creates a new {@link Consultant} based on the {@link CreateConsultantDTO} input.
   *
   * @param createConsultantDTO the input data used for {@link Consultant} creation
   * @return the generated and persisted {@link Consultant} representation as {@link
   *     ConsultantAdminResponseDTO}
   */
  public ConsultantAdminResponseDTO createNewConsultant(CreateConsultantDTO createConsultantDTO) {
    if (createConsultantDTO != null
        && createConsultantDTO.getAgencyIds() != null
        && !createConsultantDTO.getAgencyIds().isEmpty()) {
      adminScope.assertMay(Target.agencies(createConsultantDTO.getAgencyIds()));
    }
    return this.consultantAdminService.createNewConsultant(createConsultantDTO);
  }

  /**
   * Updates a {@link Consultant} based on the {@link UpdateConsultantDTO} input.
   *
   * @param consultantId the id of the consultant to update
   * @param updateConsultantDTO the input data used for {@link Consultant} update
   * @return the generated and persisted {@link Consultant} representation as {@link
   *     ConsultantAdminResponseDTO}
   */
  public ConsultantAdminResponseDTO updateConsultant(
      String consultantId, UpdateAdminConsultantDTO updateConsultantDTO) {
    adminScope.assertMay(Target.counsellor(consultantId));
    return withStatus(
        this.consultantAdminService.updateConsultant(consultantId, updateConsultantDTO));
  }

  /**
   * Completes the chat (Matrix) provisioning of a consultant created while the chat server was
   * unreachable. Idempotent: one that already owns a chat identity is returned untouched.
   *
   * @param consultantId the id of the consultant to repair
   * @return the consultant as it now stands, including its {@code chatIdentityStatus}
   */
  public ConsultantAdminResponseDTO repairConsultantChatIdentity(String consultantId) {
    adminScope.assertMay(Target.counsellor(consultantId));
    this.consultantChatIdentityService.provisionMissingChatIdentity(consultantId);
    return withStatus(this.consultantAdminService.findConsultantById(consultantId));
  }

  /**
   * Returns all Agencies for the given consultantId.
   *
   * @param consultantId id of the consultant
   * @return the generated {@link ConsultantAgencyResponseDTO}
   */
  public ConsultantAgencyResponseDTO findConsultantAgencies(String consultantId) {
    adminScope.assertMay(Target.counsellor(consultantId));
    return this.consultantAgencyAdminService.findConsultantAgencies(consultantId);
  }

  /**
   * Creates a new {@link ConsultantAgency} based on the consultantId and {@link
   * CreateConsultantAgencyDTO} input.
   *
   * @param consultantId the consultant to use
   * @param createConsultantAgencyDTO the agencyId and role {@link CreateConsultantAgencyDTO}
   */
  @Transactional
  public void createNewConsultantAgency(
      String consultantId, CreateConsultantAgencyDTO createConsultantAgencyDTO) {
    // Same lock as the PUT (#1420): two concurrent adds for centres of different Träger would
    // otherwise both pass the Träger check. Taken before any read, so under REPEATABLE READ the
    // snapshot that check reads starts after a competing add has committed.
    consultantAgencyAdminService.lockConsultant(consultantId);
    adminScope.assertMay(Target.counsellor(consultantId));
    adminScope.assertMay(Target.agencies(List.of(createConsultantAgencyDTO.getAgencyId())));
    consultantAgencyRelationCreatorService.createNewConsultantAgency(
        consultantId, createConsultantAgencyDTO);
  }

  /**
   * Sets the complete set of agency relations for a consultant: relations no longer present in the
   * passed list are marked for deletion, missing relations are created, already-existing relations
   * are left untouched (idempotency). Validation failures (e.g. topic/agency mismatch) are
   * propagated to the caller instead of being swallowed, so the admin UI can surface them.
   *
   * <p>Runs in a single transaction. A rejected deletion (e.g. the consultant is the last one of a
   * still-active agency) aborts the whole call, so the consultant can never be left with a partly
   * applied agency set — earlier deletions rolled back, later creations never reached. A consultant
   * stuck in such a half-applied state fails the subsequent topic update, because the topics are
   * then validated against agencies that are no longer the ones the admin selected.
   *
   * @param consultantId the consultant to update
   * @param agencyList the desired complete set of agency relations
   */
  @Transactional
  public void setConsultantAgencies(
      String consultantId, List<CreateConsultantAgencyDTO> agencyList) {
    // The held centres decide which Träger a counsellor without Träger keeps (#1420): read them
    // under the counsellor's row lock so a concurrent change cannot make them stale. The lock
    // comes before the scope check: under REPEATABLE READ the first plain read fixes the snapshot.
    consultantAgencyAdminService.lockConsultant(consultantId);
    adminScope.assertMay(Target.counsellor(consultantId));
    var persistedAgencyIds =
        consultantAgencyAdminService.findConsultantAgencyIds(consultantId).stream()
            .collect(Collectors.toSet());
    var desiredAgencyIds =
        agencyList.stream().map(CreateConsultantAgencyDTO::getAgencyId).collect(Collectors.toSet());

    var agencyIdsToDelete =
        persistedAgencyIds.stream()
            .filter(persistedAgencyId -> !desiredAgencyIds.contains(persistedAgencyId))
            .collect(Collectors.toList());
    var agenciesToCreate =
        agencyList.stream()
            .filter(agency -> !persistedAgencyIds.contains(agency.getAgencyId()))
            .toList();
    // Only changed relations are checked: an agency admin keeps, untouched, the other agencies of
    // a shared counsellor.
    adminScope.assertMay(
        Target.agencies(
            agenciesToCreate.stream().map(CreateConsultantAgencyDTO::getAgencyId).toList()));
    adminScope.assertMay(Target.removedAgencies(agencyIdsToDelete));
    if (!agencyIdsToDelete.isEmpty()) {
      consultantAgencyAdminService.markConsultantAgenciesForDeletion(
          consultantId, agencyIdsToDelete);
    }

    // A counsellor without a Träger keeps the Träger of the centres held before this request
    // (ORISO-UserService#1420), although the removed ones are marked deleted by now.
    agenciesToCreate.forEach(
        agency ->
            consultantAgencyRelationCreatorService.createNewConsultantAgency(
                consultantId, agency, persistedAgencyIds));
  }

  /**
   * Moves a consultant to another Träger (#1419). Platform admins only: the move crosses the
   * boundary between two Träger, which no Träger admin may do.
   *
   * @param consultantId the consultant to move
   * @param request the new Träger, its centres and the topics offered there
   * @return the ids and counts of what the move did
   */
  public ConsultantTenantChangeResultDTO changeConsultantTenant(
      String consultantId, ChangeConsultantTenantDTO request) {
    if (!(adminScope.current() instanceof AdminScope.Platform)) {
      throw new ForbiddenException("Only a platform admin can move a consultant to another Träger");
    }
    var agencies =
        request.getAgencies().stream()
            .filter(java.util.Objects::nonNull)
            .collect(Collectors.toList());
    if (agencies.isEmpty() || agencies.stream().anyMatch(agency -> agency.getAgencyId() == null)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.TENANT_CHANGE_AGENCIES_REQUIRED, HttpStatus.BAD_REQUEST);
    }
    var result =
        consultantTenantChangeService.changeTenant(
            consultantId,
            request.getTenantId(),
            agencies,
            request.getTopicIds(),
            authenticatedUser.getUserId());
    return new ConsultantTenantChangeResultDTO()
        .consultantId(result.consultantId())
        .previousTenantId(result.previousTenantId())
        .tenantId(result.tenantId())
        .agencyIds(result.agencyIds())
        .casesLeftWithPreviousTenant(result.casesLeftWithPreviousTenant())
        .matrixAccessRevocationsQueued(result.matrixAccessRevocationsQueued());
  }

  /**
   * Changes the consultant flag is_team_consultant for agency type changes. Running cases keep the
   * case sharing model they were created under (ORISO-Frontend#2494).
   *
   * @param agencyId the id of the changed agency
   * @param agencyTypeDTO the request object containing the target type
   */
  public void changeAgencyType(Long agencyId, AgencyTypeDTO agencyTypeDTO) {
    adminScope.assertMay(Target.agencies(List.of(agencyId)));
    // FE#2494 *4: running cases keep the model they were created under, so the ones the snapshot
    // has not stamped yet are stamped with the pre-switch model before anything else changes.
    caseSharingTypeChangeStamper.stampBeforeTypeChange(
        agencyId,
        agencyService.getAgency(agencyId).getTenantId(),
        TEAM_AGENCY.equals(agencyTypeDTO.getAgencyType()));
    if (TEAM_AGENCY.equals(agencyTypeDTO.getAgencyType())) {
      this.consultantAgencyAdminService.markAllAssignedConsultantsAsTeamConsultant(agencyId);
    }
    if (DEFAULT_AGENCY.equals(agencyTypeDTO.getAgencyType())) {
      this.consultantAgencyAdminService.endTeamCounsellingForNewCases(agencyId);
    }
  }

  /**
   * Stamps a centre's cases that have no case sharing model yet with the setting that still
   * applies, right before AgencyService changes that setting (#1797).
   *
   * @param agencyId the id of the agency whose setting changes
   */
  public void stampCaseSharingBeforeSettingChange(Long agencyId) {
    adminScope.assertMay(Target.agencies(List.of(agencyId)));
    var agency = agencyService.getAgency(agencyId);
    if (agency == null) {
      throw new NotFoundException("Agency %s not found", agencyId);
    }
    caseSharingTypeChangeStamper.stampBeforeSettingChange(agencyId, agency.getTenantId());
  }

  /**
   * Marks the {@link ConsultantAgency} as deleted.
   *
   * @param consultantId the consultant id
   * @param agencyId the agency id
   */
  public void markConsultantAgencyForDeletion(String consultantId, Long agencyId) {
    adminScope.assertMay(Target.counsellor(consultantId));
    adminScope.assertMay(Target.removedAgencies(List.of(agencyId)));
    this.consultantAgencyAdminService.markConsultantAgencyForDeletion(consultantId, agencyId);
  }

  /**
   * Marks given list of agencies assigned to given consultant for deletion.
   *
   * @param consultantId given consultant id
   * @param agencyIds agencies that need to be removed from consultant
   */
  public void markConsultantAgenciesForDeletion(String consultantId, List<Long> agencyIds) {
    consultantAgencyAdminService.markConsultantAgenciesForDeletion(consultantId, agencyIds);
  }

  /**
   * Marks the {@link Consultant} as deleted.
   *
   * @param consultantId the consultant id
   */
  public void markConsultantForDeletion(String consultantId, Boolean forceDeleteSessions) {
    adminScope.assertMay(Target.counsellor(consultantId));
    this.consultantAdminService.markConsultantForDeletion(consultantId, forceDeleteSessions);
  }

  public void pauseConsultantDeletion(
      String consultantId, String reason, Integer months, String pausedBy) {
    adminScope.assertMay(Target.counsellor(consultantId));
    this.consultantAdminService.pauseConsultantDeletion(consultantId, reason, months, pausedBy);
  }

  public void cancelConsultantDeletion(String consultantId) {
    adminScope.assertMay(Target.counsellor(consultantId));
    this.consultantAdminService.cancelConsultantDeletion(consultantId);
  }

  /**
   * Retrieves all consultants of the agency with given id.
   *
   * @param agencyId the agency id
   * @return the generated {@link AgencyConsultantResponseDTO}
   */
  public AgencyConsultantResponseDTO findConsultantsForAgency(String agencyId) {
    var parsedAgencyId = Long.valueOf(agencyId);
    adminScope.assertMay(Target.agencies(List.of(parsedAgencyId)));
    var result = this.consultantAgencyAdminService.findConsultantsForAgency(parsedAgencyId);
    if (result != null) accountStatus.appendConsultantStatuses(result.getEmbedded());
    return result;
  }

  /**
   * Creates consultant agencies from given consultant id and agencies list and sets to status
   * IN_PROGRESS.
   *
   * @param consultantId given consultant
   * @param agencies list of agencies
   */
  public void prepareConsultantAgencyRelation(
      String consultantId, List<CreateConsultantAgencyDTO> agencies) {
    Set<Long> additionalAgencyIds =
        agencies.stream().map(CreateConsultantAgencyDTO::getAgencyId).collect(Collectors.toSet());
    agencies.forEach(
        agency ->
            this.consultantAgencyRelationCreatorService.prepareConsultantAgencyRelation(
                new CreateConsultantAgencyDTOInputAdapter(consultantId, agency) {
                  @Override
                  public Set<Long> getAdditionalAgencyIds() {
                    return additionalAgencyIds;
                  }
                }));
  }

  /**
   * Completes the assigment process of a consultant to given list of agencies and sets status of
   * each relation to CREATED if successfully executed.
   *
   * @param consultantId
   * @param agencies
   */
  public void completeConsultantAgencyAssigment(
      String consultantId, List<CreateConsultantAgencyDTO> agencies) {
    agencies.forEach(
        agency ->
            this.consultantAgencyRelationCreatorService.completeConsultantAgencyAssigment(
                new CreateConsultantAgencyDTOInputAdapter(consultantId, agency),
                LogService::logInfo));
  }

  /**
   * Determines which agencies should be set for deletion process.
   *
   * @param consultantId given consultant
   * @param newList new list agencies that consultant belongs to
   * @return filtered list of existing @{@link ConsultantAgency} ready for deletion
   */
  public List<Long> filterAgencyListForDeletion(
      String consultantId, List<CreateConsultantAgencyDTO> newList) {
    var newListIds =
        newList.stream().map(CreateConsultantAgencyDTO::getAgencyId).collect(Collectors.toList());
    var persistedAgencyIds =
        consultantAgencyAdminService.findConsultantAgencies(consultantId).getEmbedded().stream()
            .map(agencyAdminResponse -> agencyAdminResponse.getEmbedded().getId())
            .collect(Collectors.toList());
    return persistedAgencyIds.stream()
        .filter(persistedAgencyId -> !newListIds.contains(persistedAgencyId))
        .collect(Collectors.toList());
  }

  /**
   * Determines which from new agencies should be created.
   *
   * @param consultantId given consultant
   * @param newList new list of agencies that consultant belongs to
   */
  public void filterAgencyListForCreation(
      String consultantId, List<CreateConsultantAgencyDTO> newList) {
    var persistedAgencyIds =
        consultantAgencyAdminService.findConsultantAgencies(consultantId).getEmbedded().stream()
            .map(agencyAdminFullResponse -> agencyAdminFullResponse.getEmbedded().getId())
            .collect(Collectors.toList());
    var filteredList =
        newList.stream()
            .filter(agency -> !persistedAgencyIds.contains(agency.getAgencyId()))
            .collect(Collectors.toList());
    newList.clear();
    newList.addAll(filteredList);
  }

  public void checkAssignedAgenciesMatchConsultantTenant(
      String consultantId, List<CreateConsultantAgencyDTO> agencyList) {

    if (multiTenancyEnabled) {
      ConsultantAdminResponseDTO consultantById =
          consultantAdminService.findConsultantById(consultantId);
      validateConsultantExistsAndHasTenantAssigned(consultantId, consultantById);
      Long consultantTenantId = consultantById.getEmbedded().getTenantId().longValue();
      checkAssignedAgenciesMatchConsultantTenant(agencyList, consultantTenantId);
    }
  }

  private void checkAssignedAgenciesMatchConsultantTenant(
      List<CreateConsultantAgencyDTO> agencyList, Long consultantTenantId) {
    agencyList.stream()
        .map(a -> agencyService.getAgency(a.getAgencyId()))
        .map(
            agency -> {
              if (agency == null) {
                throw new BadRequestException("Agency not found");
              }
              return agency.getTenantId();
            })
        .filter(agencyTenantId -> !agencyTenantId.equals(consultantTenantId))
        .findAny()
        .ifPresent(
            agencyTenantId -> {
              log.warn(
                  "Tenant of the consultant does not match tenant of the agency. "
                      + "Consultant tenant {}, agency tenant {}. Requested agencies to  update: {}",
                  consultantTenantId,
                  agencyTenantId,
                  agencyList);
              throw new BadRequestException(
                  "Tenant of the consultant does not match tenant of the agency");
            });
  }

  private void validateConsultantExistsAndHasTenantAssigned(
      String consultantId, ConsultantAdminResponseDTO consultantById) {
    if (consultantById == null || consultantById.getEmbedded() == null) {
      log.warn("Consultant with id {} not found", consultantId);
      throw new BadRequestException("Consultant not found");
    }
    if (consultantById.getEmbedded().getTenantId() == null) {
      log.warn("Consultant has no tenant assigned ", consultantId);
      throw new BadRequestException("Consultant has no tenant assigned");
    }
  }

  private ConsultantAdminResponseDTO withStatus(ConsultantAdminResponseDTO response) {
    if (response != null) accountStatus.appendConsultantStatuses(List.of(response));
    return response;
  }
}
