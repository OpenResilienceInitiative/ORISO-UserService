package de.caritas.cob.userservice.api.admin.service.agency;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.CONSULTANT_AGENCY_RELATION_DOES_NOT_EXIST;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static java.util.Collections.singletonList;
import static java.util.Objects.isNull;
import static org.apache.commons.collections4.CollectionUtils.isEmpty;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAgencyResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRevocations;
import de.caritas.cob.userservice.api.service.session.ConsultantLeftAgencyEvent;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.beanutils.BeanUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Service class to handle administrative operations on consultant-agencies. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ConsultantAgencyAdminService {

  private final @NonNull ConsultantAgencyRepository consultantAgencyRepository;
  private final @NonNull AgencyEnquiryRevocations enquiryRevocations;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull AgencyService agencyService;
  private final @NonNull AgencyAdminService agencyAdminService;
  private final @NonNull ConsultantAgencyDeletionValidationService agencyDeletionValidationService;
  private final @NonNull ApplicationEventPublisher eventPublisher;
  private final @NonNull ConsultantTopicRepository consultantTopicRepository;

  /**
   * Returns all Agencies for the given consultantId.
   *
   * @param consultantId id of the consultant
   * @return the list of agencies for the given consultant wrapped in a {@link
   *     ConsultantAgencyResponseDTO}
   */
  public ConsultantAgencyResponseDTO findConsultantAgencies(String consultantId) {
    var consultant = consultantRepository.findByIdAndDeleteDateIsNull(consultantId);
    if (consultant.isEmpty()) {
      throw new BadRequestException(
          String.format("Consultant with id %s does not exist", consultantId));
    }

    var consultantAgencyIds =
        consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(consultantId).stream()
            .map(ConsultantAgency::getAgencyId)
            .collect(Collectors.toList());

    var agencyList =
        this.agencyAdminService.retrieveAllAgencies().stream()
            .filter(agency -> consultantAgencyIds.contains(agency.getId()))
            .collect(Collectors.toList());

    return ConsultantResponseDTOBuilder.getInstance()
        .withConsultantId(consultantId)
        .withResult(agencyList)
        .build();
  }

  /**
   * Locks the consultant row until the surrounding transaction ends, so a caller that reads the
   * consultant's centres first reads them as no concurrent change can leave them.
   *
   * @param consultantId id of the consultant
   */
  @Transactional
  public void lockConsultant(String consultantId) {
    consultantRepository.lockConsultant(consultantId);
  }

  /**
   * Returns the ids of all active (not soft-deleted) agencies of the given consultant.
   *
   * @param consultantId id of the consultant
   * @return list of agency ids
   */
  public List<Long> findConsultantAgencyIds(String consultantId) {
    return consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(consultantId).stream()
        .map(ConsultantAgency::getAgencyId)
        .collect(Collectors.toList());
  }

  public void appendAgenciesForConsultants(Set<ConsultantDTO> consultants) {
    var consultantIds = consultants.stream().map(ConsultantDTO::getId).collect(Collectors.toSet());

    var consultantAgencies =
        consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(consultantIds);

    var agencyIds =
        consultantAgencies.stream().map(ConsultantAgency::getAgencyId).collect(Collectors.toSet());

    var agencies =
        this.agencyAdminService.retrieveAllAgencies().stream()
            .filter(agency -> agencyIds.contains(agency.getId()))
            .map(this::buildCopiedAgency)
            .collect(Collectors.toList());

    enrichConsultantsWithAgencies(consultants, consultantAgencies, agencies);
  }

  @SneakyThrows
  private AgencyAdminResponseDTO buildCopiedAgency(
      de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminResponseDTO
          agency) {
    var result = new AgencyAdminResponseDTO();
    BeanUtils.copyProperties(result, agency);

    return result;
  }

  private void enrichConsultantsWithAgencies(
      Set<ConsultantDTO> consultants,
      List<ConsultantAgency> consultantAgencies,
      List<AgencyAdminResponseDTO> agencies) {
    consultants.forEach(
        consultant -> {
          var agencyIdsOfConsultant =
              consultantAgencies.stream()
                  .filter(
                      consultantAgency -> onlyRelevantAgencyRelations(consultant, consultantAgency))
                  .map(ConsultantAgency::getAgencyId)
                  .collect(Collectors.toSet());

          var agenciesOfConsultant =
              agencies.stream()
                  .filter(agency -> agencyIdsOfConsultant.contains(agency.getId()))
                  .collect(Collectors.toList());

          consultant.setAgencies(agenciesOfConsultant);
        });
  }

  private boolean onlyRelevantAgencyRelations(
      ConsultantDTO consultant, ConsultantAgency consultantAgency) {
    var isConsultantAgencyRelatedToConsultant =
        consultant.getId().equals(consultantAgency.getConsultant().getId());
    if (isConsultantAgencyRelatedToConsultant) {
      var isConsultantDeleted = notStringNull(consultant.getDeleteDate());
      var isConsultantAgencyNotDeleted = isNull(consultantAgency.getDeleteDate());
      return isConsultantDeleted || isConsultantAgencyNotDeleted;
    }
    return false;
  }

  private boolean notStringNull(String stringToCheck) {
    return isNotBlank(stringToCheck) && !"null".equals(stringToCheck);
  }

  public void markAllAssignedConsultantsAsTeamConsultant(Long agencyId) {
    markAssignedConsultants(agencyId);
  }

  /** Isolate best-effort marking from the appointment. Only report active assignments. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean markForNewTeamCase(Long agencyId, String directConsultantId) {
    var assigned = markAssignedConsultants(agencyId);
    return directConsultantId != null
        && assigned.stream().anyMatch(c -> directConsultantId.equals(c.getId()));
  }

  private List<Consultant> markAssignedConsultants(Long agencyId) {
    var assigned =
        consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(agencyId).stream()
            .map(ConsultantAgency::getConsultant)
            .toList();
    assigned.stream()
        .filter(this::notAlreadyTeamConsultant)
        .forEach(this::markConsultantAsTeamConsultant);
    return assigned;
  }

  private boolean notAlreadyTeamConsultant(Consultant consultant) {
    return !consultant.isTeamConsultant();
  }

  private void markConsultantAsTeamConsultant(Consultant consultant) {
    consultant.setTeamConsultant(true);
    this.consultantRepository.save(consultant);
  }

  // Archived cases count: they can be reactivated and still need their colleagues' team access.
  private static final List<SessionStatus> TEAM_ACCESS_STATUSES =
      List.of(
          SessionStatus.INITIAL,
          SessionStatus.NEW,
          SessionStatus.IN_PROGRESS,
          SessionStatus.IN_ARCHIVE);

  /**
   * Ends team counselling for new cases of a centre that switched to the default type.
   *
   * <p>Frank's rule of 2026-11-25 (ORISO-Frontend#2494): "cases that are already running stay as
   * they are". Running team cases keep their colleagues, their rooms and their team flag; only new
   * cases follow the new type. The team-consultant identifier is therefore only removed once the
   * centre has no open or archived team case left (an enquiry not yet accepted included) and the
   * consultant has no other team agency, because the team-case list requires it.
   *
   * @param agencyId the id of the agency
   */
  public void endTeamCounsellingForNewCases(Long agencyId) {
    if (this.sessionRepository.existsTeamCase(agencyId, TEAM_ACCESS_STATUSES)) {
      log.info(
          "Agency {} switched to the default type; its open and archived team cases keep their model and"
              + " its counsellors keep the team-consultant identifier",
          agencyId);
      return;
    }

    // One answer per other centre for the whole type change, not one query per counsellor.
    var teamAccessByAgency = new java.util.HashMap<Long, Boolean>();
    this.consultantRepository
        .findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(singletonList(agencyId))
        .stream()
        .filter(consultant -> noOtherTeamAccess(consultant, agencyId, teamAccessByAgency))
        .forEach(this::removeTeamConsultantFlag);
  }

  /**
   * No other centre of the consultant is a team agency or still has an open or archived team case.
   * A centre that switched to the default type earlier keeps its team cases, and the consultant
   * keeps the team-consultant identifier they need (FE#2494 *4).
   */
  private boolean noOtherTeamAccess(
      Consultant consultant, Long agencyId, java.util.Map<Long, Boolean> teamAccessByAgency) {
    // Deliberately query the repository instead of navigating consultant.getConsultantAgencies():
    // this method runs outside of an open Hibernate session (changeAgencyType() is not
    // @Transactional, and spring.jpa.open-in-view is disabled), so the lazy collection on a
    // consultant loaded by an earlier, already-closed repository call would raise a
    // LazyInitializationException. A fresh, explicit query is self-contained and always eager.
    // Same pattern as ChatService's explicit ChatAgencyRepository lookups (see #288).
    return consultantAgencyRepository
        .findByConsultantIdAndDeleteDateIsNull(consultant.getId())
        .stream()
        .map(ConsultantAgency::getAgencyId)
        .filter(otherAgencyId -> !agencyId.equals(otherAgencyId))
        .noneMatch(
            otherAgencyId ->
                teamAccessByAgency.computeIfAbsent(otherAgencyId, this::givesTeamAccess));
  }

  private boolean givesTeamAccess(Long agencyId) {
    return Boolean.TRUE.equals(agencyService.getAgency(agencyId).getTeamAgency())
        || sessionRepository.existsTeamCase(agencyId, TEAM_ACCESS_STATUSES);
  }

  private void removeTeamConsultantFlag(Consultant consultant) {
    consultant.setTeamConsultant(false);
    this.consultantRepository.save(consultant);
  }

  /**
   * Marks an {@link ConsultantAgency} as deleted if consultant is not the last in agency or agency
   * is offline and no open enquiries are assigned.
   *
   * @param consultantId the consultant id
   * @param agencyId the agency id
   */
  // One transaction: the relation and its centre's topic rows (#1264) go together or not at all.
  @Transactional
  public void markConsultantAgencyForDeletion(String consultantId, Long agencyId) {
    consultantRepository.lockConsultant(consultantId);
    List<ConsultantAgency> consultantAgencies =
        this.consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull(
            consultantId, agencyId);
    if (isEmpty(consultantAgencies)) {
      throw new CustomValidationHttpStatusException(CONSULTANT_AGENCY_RELATION_DOES_NOT_EXIST);
    }
    consultantAgencies.stream()
        .filter(consultantAgency -> isNull(consultantAgency.getDeleteDate()))
        .forEach(this::markAsDeleted);
  }

  @Transactional
  public void markConsultantAgenciesForDeletion(String consultantId, List<Long> agencyIds) {
    consultantRepository.lockConsultant(consultantId);

    agencyIds.forEach(
        agencyId -> {
          List<ConsultantAgency> result =
              consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull(
                  consultantId, agencyId);
          result.forEach(this::markAsDeleted);
        });
  }

  private void markAsDeleted(ConsultantAgency consultantAgency) {
    this.agencyDeletionValidationService.validateAndMarkForDeletion(consultantAgency);
    consultantAgency.setDeleteDate(nowInUtc());
    this.consultantAgencyRepository.save(consultantAgency);
    deleteTopicsOfRemovedCentre(consultantAgency);
    enquiryRevocations.stage(consultantAgency);
    announceDetachedAgency(consultantAgency);
  }

  /** #1264: topics offered at a centre go with it; rows without a centre (legacy) stay. */
  private void deleteTopicsOfRemovedCentre(ConsultantAgency consultantAgency) {
    if (consultantAgency.getConsultant() != null) {
      consultantTopicRepository.deleteByConsultantIdAndAgencyId(
          consultantAgency.getConsultant().getId(), consultantAgency.getAgencyId());
    }
  }

  /**
   * US#1060, symmetric half: a counsellor is joined into the agency's open enquiry rooms when they
   * are assigned, so detaching them again has to take that membership back. Otherwise they keep
   * receiving the agency's open initial requests through Matrix {@code /sync} long after the
   * relation was deleted.
   *
   * <p>Announced rather than performed here, and only once the deletion is persisted: the bulk path
   * behind {@code ConsultantAdminFacade#setConsultantAgencies} applies removals inside a
   * transaction that a later rejected assignment can still roll back. Revoking Matrix membership
   * inline would lock the counsellor out of enquiries the database still says are theirs. See
   * {@code AgencyMembershipSyncListener}.
   */
  private void announceDetachedAgency(ConsultantAgency consultantAgency) {
    var consultant = consultantAgency.getConsultant();
    if (consultant == null) {
      log.warn(
          "Consultant agency relation {} has no consultant; enquiry room membership of agency {}"
              + " not revoked",
          consultantAgency.getId(),
          consultantAgency.getAgencyId());
      return;
    }
    eventPublisher.publishEvent(
        new ConsultantLeftAgencyEvent(consultant.getId(), consultantAgency.getAgencyId()));
  }

  /**
   * retrieves all consultants of the agency with given id.
   *
   * @param agencyId the agency id
   * @return the generated {@link AgencyConsultantResponseDTO}
   */
  public AgencyConsultantResponseDTO findConsultantsForAgency(Long agencyId) {
    var consultants =
        this.consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(agencyId).stream()
            .map(ConsultantAgency::getConsultant)
            .map(
                de.caritas.cob.userservice.api.admin.service.consultant.ConsultantResponseDTOBuilder
                    ::getInstance)
            .map(
                de.caritas.cob.userservice.api.admin.service.consultant.ConsultantResponseDTOBuilder
                    ::buildResponseDTO)
            .collect(Collectors.toList());
    return AgencyConsultantResponseDTOBuilder.getInstance(consultants)
        .withAgencyId(String.valueOf(agencyId))
        .build();
  }
}
