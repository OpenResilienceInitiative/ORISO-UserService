package de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static java.util.Objects.nonNull;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.ConsultantTopicAgencyCompatibilityValidator;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantAgencyStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityRoleLookup;
import de.caritas.cob.userservice.api.port.out.IdentityRoleUpdater;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.ConsultantImportService.ImportRecord;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.session.ConsultantJoinedAgencyEvent;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/** Creator class to generate new {@link ConsultantAgency} instances. */
@Service
@RequiredArgsConstructor
public class ConsultantAgencyRelationCreatorService {

  private final @NonNull ConsultantAgencyService consultantAgencyService;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull AgencyService agencyService;
  private final @NonNull IdentityClient identityClient;
  private final @NonNull IdentityRoleLookup identityRoleLookup;
  private final @NonNull IdentityRoleUpdater identityRoleUpdater;
  private final @NonNull ConsultingTypeManager consultingTypeManager;
  private final @NonNull ConsultantAgencyRelationFinalizer consultantAgencyRelationFinalizer;
  private final @NonNull ConsultantTopicAgencyCompatibilityValidator
      consultantTopicAgencyCompatibilityValidator;
  private final @NonNull ApplicationEventPublisher eventPublisher;

  /**
   * Creates a new {@link ConsultantAgency} based on the {@link ImportRecord} and agency ids.
   *
   * @param consultantId the consultant id
   * @param agencyIds the agency ids to be added
   * @param roles the roles
   * @param logMethod the methode used for logging
   */
  public void createConsultantAgencyRelations(
      String consultantId, Set<Long> agencyIds, Set<String> roles, Consumer<String> logMethod) {
    checkConsultantHasRoleSet(roles, consultantId);
    var additionalAgencyIds = Set.copyOf(agencyIds);
    agencyIds.stream()
        .map(
            agencyId ->
                new ImportRecordAgencyCreationInputAdapter(consultantId, agencyId, roles) {
                  @Override
                  public Set<Long> getAdditionalAgencyIds() {
                    return additionalAgencyIds;
                  }
                })
        .forEach(input -> createNewConsultantAgency(input, logMethod));
  }

  /**
   * Creates a new {@link ConsultantAgency} based on the consultantId and {@link
   * CreateConsultantAgencyDTO} input.
   *
   * @param consultantId the consultant to use
   * @param createConsultantAgencyDTO the agencyId and role ConsultantAgencyAdminResultDTO}
   */
  public void createNewConsultantAgency(
      String consultantId, CreateConsultantAgencyDTO createConsultantAgencyDTO) {
    var adapter =
        new CreateConsultantAgencyDTOInputAdapter(consultantId, createConsultantAgencyDTO);
    createNewConsultantAgency(adapter, LogService::logInfo);
  }

  /**
   * Creates a new {@link ConsultantAgency} for a request that marked some of the consultant's
   * centres deleted first (the admin's PUT of the complete centre set).
   *
   * @param consultantId the consultant to use
   * @param createConsultantAgencyDTO the agencyId and role
   * @param agencyIdsHeldBeforeRequest the centres the consultant held before the request started
   */
  public void createNewConsultantAgency(
      String consultantId,
      CreateConsultantAgencyDTO createConsultantAgencyDTO,
      Collection<Long> agencyIdsHeldBeforeRequest) {
    Collection<Long> heldBeforeRequest =
        agencyIdsHeldBeforeRequest == null ? List.of() : agencyIdsHeldBeforeRequest;
    var adapter =
        new CreateConsultantAgencyDTOInputAdapter(consultantId, createConsultantAgencyDTO) {
          @Override
          public Collection<Long> getAgencyIdsHeldBeforeRequest() {
            return heldBeforeRequest;
          }
        };
    createNewConsultantAgency(adapter, LogService::logInfo);
  }

  private void createNewConsultantAgency(
      ConsultantAgencyCreationInput input, Consumer<String> logMethod) {
    var persistedRelation = prepareConsultantAgencyRelation(input);
    completeConsultantAgencyAssigment(input, logMethod, persistedRelation);
  }

  public ConsultantAgency prepareConsultantAgencyRelation(ConsultantAgencyCreationInput input) {
    var consultant = this.retrieveConsultant(input.getConsultantId());

    var agency = retrieveAgency(input.getAgencyId());
    if (consultingTypeManager.isConsultantBoundedToAgency(agency.getConsultingType())) {
      this.verifyAllAssignedAgenciesHaveSameConsultingType(agency.getConsultingType(), consultant);
    }

    consultantTopicAgencyCompatibilityValidator
        .validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
            consultant.getId(),
            input.getAdditionalAgencyIds(),
            consultant.getTenantId(),
            input.getAgencyIdsHeldBeforeRequest());

    if (!input.defersIdentityRoles()) {
      ensureConsultingTypeRoles(input, agency);
    }
    return consultantAgencyService.saveConsultantAgency(
        buildConsultantAgency(consultant, agency.getId()));
  }

  public void completeConsultantAgencyAssigment(
      ConsultantAgencyCreationInput input, Consumer<String> logMethod) {
    completeConsultantAgencyAssigment(input, logMethod, null);
  }

  private void completeConsultantAgencyAssigment(
      ConsultantAgencyCreationInput input,
      Consumer<String> logMethod,
      ConsultantAgency persistedRelation) {

    var consultant = this.retrieveConsultant(input.getConsultantId());
    var agency = retrieveAgency(input.getAgencyId());

    // The direct path retains the exact row identity even if a newer relation exists.
    var completed =
        persistedRelation == null
            ? consultantAgencyRelationFinalizer.finalizeConsultantAgencyRelation(consultant, agency)
            : consultantAgencyRelationFinalizer.finalizeConsultantAgencyRelation(
                consultant, agency, persistedRelation);
    if (!completed) {
      return;
    }

    // US#1060: an agency assignment that stops at the database row leaves the counsellor locked
    // out of every enquiry that arrived before them — Matrix membership is what makes an enquiry
    // visible at all (FE#811). Announced rather than performed here: the membership fan-out has to
    // wait for the commit, or a later rejected agency would roll the row back around a Matrix join
    // that already happened. See AgencyMembershipSyncListener.
    eventPublisher.publishEvent(
        new ConsultantJoinedAgencyEvent(consultant.getId(), agency.getId()));
  }

  /**
   * The identity roles the consulting type of the centre gives for the requested role sets.
   *
   * @param input the centre assignment
   * @return the role names; empty when the consulting type configures none
   */
  public Set<String> identityRolesOf(ConsultantAgencyCreationInput input) {
    return requestedIdentityRoles(input, retrieveAgency(input.getAgencyId()));
  }

  private void ensureConsultingTypeRoles(ConsultantAgencyCreationInput input, AgencyDTO agency) {
    var requestedRoles = requestedIdentityRoles(input, agency);
    if (!requestedRoles.isEmpty()) {
      identityRoleUpdater.ensureRoles(input.getConsultantId(), requestedRoles);
    }
  }

  private Set<String> requestedIdentityRoles(
      ConsultantAgencyCreationInput input, AgencyDTO agency) {
    var roles =
        consultingTypeManager.getConsultingTypeSettings(agency.getConsultingType()).getRoles();
    var requestedRoles = new LinkedHashSet<String>();
    if (nonNull(roles) && nonNull(roles.getConsultant())) {
      var roleSets = roles.getConsultant().getRoleSets();
      for (var roleSetName : input.getRoleSetNames()) {
        requestedRoles.addAll(roleSets.getOrDefault(roleSetName, Collections.emptyList()));
      }
    }
    return requestedRoles;
  }

  private Consultant retrieveConsultant(String consultantId) {
    return this.consultantRepository
        .findByIdAndDeleteDateIsNull(consultantId)
        .orElseThrow(
            () ->
                new BadRequestException(
                    String.format("Consultant with id %s does not exist", consultantId)));
  }

  private void checkConsultantHasRoleSet(Set<String> roles, String consultantId) {
    var hasRequestedRole =
        !roles.isEmpty()
            && identityRoleLookup.findAllByUserId(consultantId).stream().anyMatch(roles::contains);
    if (!hasRequestedRole) {
      throw new BadRequestException(
          String.format(
              "Consultant with id %s does not have the role set %s", consultantId, roles));
    }
  }

  private AgencyDTO retrieveAgency(Long agencyId) {
    var agencyDto = this.agencyService.getAgency(agencyId);
    return Optional.ofNullable(agencyDto)
        .orElseThrow(
            () ->
                new BadRequestException(
                    String.format("AgencyId %s is not a valid agency", agencyId)));
  }

  private void verifyAllAssignedAgenciesHaveSameConsultingType(
      int consultingTypeId, Consultant consultant) {
    if (nonNull(consultant.getConsultantAgencies())) {
      consultant.getConsultantAgencies().stream()
          .map(ConsultantAgency::getAgencyId)
          .map(this::retrieveAgency)
          .filter(agency -> agency.getConsultingType() != consultingTypeId)
          .findFirst()
          .ifPresent(
              agency -> {
                throw new BadRequestException(
                    String.format(
                        "ERROR: different consulting types found than %d for consultant with id %s",
                        consultingTypeId, consultant.getId()));
              });
    }
  }

  private ConsultantAgency buildConsultantAgency(Consultant consultant, Long agencyId) {
    return ConsultantAgency.builder()
        .consultant(consultant)
        .agencyId(agencyId)
        .createDate(nowInUtc())
        .updateDate(nowInUtc())
        .tenantId(consultant.getTenantId())
        .status(ConsultantAgencyStatus.IN_PROGRESS)
        .build();
  }
}
