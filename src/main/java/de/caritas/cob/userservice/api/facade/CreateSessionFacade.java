package de.caritas.cob.userservice.api.facade;

import static de.caritas.cob.userservice.api.helper.SessionDataProvider.fromUserDTO;
import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static java.util.Objects.requireNonNull;
import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationResponseDto;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.rollback.RollbackFacade;
import de.caritas.cob.userservice.api.facade.rollback.RollbackUserAccountInformation;
import de.caritas.cob.userservice.api.helper.AgencyVerifier;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.NewSessionValidationConstraint;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.service.SessionDataService;
import de.caritas.cob.userservice.api.service.agency.CaseSharingGate;
import de.caritas.cob.userservice.api.service.legal.CentreLegalTextsPolicy;
import de.caritas.cob.userservice.api.service.session.AgencyPreAssignmentRoomService;
import de.caritas.cob.userservice.api.service.session.DirectSessionMatrixRoomService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.OwnAskerFilterParameterResolver;
import de.caritas.cob.userservice.api.tenant.ServingTenant;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.List;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/** Facade to encapsulate the steps to initialize a new session. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CreateSessionFacade {

  private final @NonNull SessionService sessionService;
  private final @NonNull de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy
      dpaPolicy;
  private final @NonNull AgencyVerifier agencyVerifier;
  private final @NonNull SessionDataService sessionDataService;
  private final @NonNull RollbackFacade rollbackFacade;
  private final @NonNull UserAccountService userAccountProvider;

  private final @NonNull ConsultantAgencyRepository consultantAgencyRepository;
  private final @NonNull AgencyPreAssignmentRoomService agencyPreAssignmentRoomService;
  private final @NonNull DirectSessionMatrixRoomService directSessionMatrixRoomService;
  private final @NonNull CaseSharingGate caseSharingGate;
  private final @NonNull de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnly;
  private final @NonNull de.caritas.cob.userservice.api.admin.service.agency
          .ConsultantAgencyAdminService
      consultantAgencyAdminService;
  private final @NonNull ServingTenant servingTenant;

  /**
   * ORISO-Frontend#3066: an account that is both advice seeker and staff keeps the strict tenant
   * boundary, so it could neither find nor write in a conversation of another Träger. Its request
   * there is refused. To be called before anything of the request is stored.
   */
  public void refuseStaffAtAnotherTenant(
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO) {
    if (!OwnAskerFilterParameterResolver.isActingWithFurtherRole(user.getUserId())) {
      return;
    }
    var home = TenantContext.getCurrentTenant();
    if (home == null) {
      return; // without tenants there is no other one
    }
    if (TenantContext.isTechnicalOrSuperAdminContext()) {
      // A platform admin acts here; their account tells where they registered. If it does not, no
      // centre can be shown to be of their own tenant, so none of a known tenant is accepted.
      home = user.getTenantId();
    }
    var centre = obtainVerifiedAgency(userDTO, extendedConsultingTypeResponseDTO).getTenantId();
    if (nonNull(centre) && !centre.equals(home)) {
      throw new ForbiddenException(
          "An account with a further role sends no request to a centre of another tenant");
    }
  }

  /**
   * Creates a new session for the provided user.
   *
   * @param userDTO {@link UserDTO}
   * @param user {@link User}
   * @param extendedConsultingTypeResponseDTO {@link ExtendedConsultingTypeResponseDTO}
   * @param validationConstraints
   */
  public Long createUserSession(
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO,
      List<NewSessionValidationConstraint> validationConstraints) {
    return createUserSession(
        userDTO, user, extendedConsultingTypeResponseDTO, validationConstraints, () -> {});
  }

  /**
   * As above. {@code beforeStoring} runs once the request has passed every check, right before the
   * session is stored: what it writes exists for no refused request, and if it fails, no session is
   * left behind.
   */
  public Long createUserSession(
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO,
      List<NewSessionValidationConstraint> validationConstraints,
      Runnable beforeStoring) {

    if (validationConstraints.contains(
        NewSessionValidationConstraint.ONE_SESSION_PER_CONSULTING_TYPE)) {
      checkIfAlreadyRegisteredToConsultingType(user, extendedConsultingTypeResponseDTO.getId());
    }

    var agencyDTO = obtainVerifiedAgency(userDTO, extendedConsultingTypeResponseDTO);
    return servingTenant.supply(
        agencyDTO.getTenantId(),
        () ->
            createSessionAtAgency(
                userDTO,
                user,
                extendedConsultingTypeResponseDTO,
                validationConstraints,
                agencyDTO,
                beforeStoring));
  }

  private Long createSessionAtAgency(
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO,
      List<NewSessionValidationConstraint> validationConstraints,
      AgencyDTO agencyDTO,
      Runnable beforeStoring) {
    // Before the topic check, so a partly blocked centre names its own reason.
    CentreLegalTextsPolicy.requireReleasedTopic(agencyDTO, userDTO.getMainTopicId());
    verifyAgencyServesMainTopic(userDTO, agencyDTO);
    var groupChat = extendedConsultingTypeResponseDTO.getGroupChat();
    if (groupChat == null || !isTrue(groupChat.getIsGroupChat())) {
      dpaPolicy.requireForAgency(agencyDTO);
    }

    if (validationConstraints.contains(
        NewSessionValidationConstraint.ONE_SESSION_PER_TOPIC_ID_AND_AGENCY_ID)) {
      checkIfAlreadyRegisteredToTopicAndSameAgency(
          user, userDTO.getMainTopicId(), agencyDTO.getId());
    }
    beforeStoring.run();
    var session = initializeSession(userDTO, user, agencyDTO);

    try {
      agencyPreAssignmentRoomService.ensureHoldingRoom(session, user);
    } catch (Exception ex) {
      log.error(
          "Failed to provision Matrix holding room for session {}: {}",
          session != null ? session.getId() : null,
          ex.getMessage());
    }

    return session != null ? session.getId() : null;
  }

  /**
   * Creates a new session for the provided user and assignes it to given consultant.
   *
   * @param userDTO {@link UserDTO}
   * @param user {@link User}
   * @param extendedConsultingTypeResponseDTO {@link ExtendedConsultingTypeResponseDTO}
   */
  public NewRegistrationResponseDto createDirectUserSession(
      String consultantId,
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO) {
    var consultant = userAccountProvider.retrieveValidatedConsultantById(consultantId);

    var existingSession =
        sessionService.findSessionByConsultantAndUserAndConsultingType(
            consultant, user, extendedConsultingTypeResponseDTO.getId());
    if (existingSession.isPresent()) {
      var session = existingSession.get();
      // An earlier visit may have failed to provision the room; provisioning is idempotent.
      if (session.getMatrixRoomId() == null || session.getMatrixRoomId().isBlank()) {
        directSessionMatrixRoomService.provisionRoomForDirectSession(session, consultant);
        if (session.getTeamReadOnlySince() != null) {
          teamSessionReadOnly.enforceAfterCommit(session.getId());
        }
      }
      return new NewRegistrationResponseDto()
          .sessionId(session.getId())
          .matrixRoomId(session.getMatrixRoomId())
          .status(HttpStatus.CONFLICT);
    }

    return initializeNewDirectSession(userDTO, user, extendedConsultingTypeResponseDTO, consultant);
  }

  /**
   * Always a new conversation, even when the person already has one with this counsellor: the
   * shared conversation of a direct invitation with an appointment (ORISO-Frontend#2252) must never
   * be an existing 1:1, whose history other invited people would see and which the expiry archives.
   */
  public NewRegistrationResponseDto createNewDirectUserSession(
      String consultantId,
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO) {
    var consultant = userAccountProvider.retrieveValidatedConsultantById(consultantId);
    return initializeNewDirectSession(userDTO, user, extendedConsultingTypeResponseDTO, consultant);
  }

  private NewRegistrationResponseDto initializeNewDirectSession(
      UserDTO userDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO,
      Consultant consultant) {
    var agencyDTO = obtainVerifiedAgency(userDTO, extendedConsultingTypeResponseDTO);
    // Direct creation commences counselling immediately; check before persisting it.
    CentreLegalTextsPolicy.requireReleasedTopic(agencyDTO, userDTO.getMainTopicId());
    dpaPolicy.requireForAgency(agencyDTO);
    markCounsellorsOfTeamCentre(agencyDTO, consultant);
    // FE#2494 *4: the model is part of the first insert, so no separate stamp write joins a
    // surrounding transaction (direct appointment) and can mark it rollback-only.
    var session =
        sessionService.initializeDirectSession(
            consultant,
            user,
            userDTO,
            agencyDTO.getTeamAgency(),
            caseSharingGate.modelForNewCase(
                agencyDTO, agencyDTO.getTenantId(), isTrue(agencyDTO.getTeamAgency())));
    sessionDataService.saveInitialSessionData(session, user, fromUserDTO(userDTO));
    session.setConsultant(consultant);
    session.setStatus(SessionStatus.IN_PROGRESS);
    if (session.isOneToOneCase()) {
      // FE#2494 *4, FE#2710 (ADR-019): counselling starts here, without an acceptance, so this
      // versioned save marks the new case read-only for the department's silent members, as the
      // acceptance does for an enquiry.
      session.setTeamReadOnlySince(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
    }
    session = sessionService.saveSession(session);

    directSessionMatrixRoomService.provisionRoomForDirectSession(session, consultant);
    if (session.getTeamReadOnlySince() != null) {
      teamSessionReadOnly.enforceAfterCommit(session.getId());
    }

    return new NewRegistrationResponseDto()
        .sessionId(session.getId())
        .matrixRoomId(session.getMatrixRoomId())
        .status(HttpStatus.CREATED);
  }

  private Session initializeSession(UserDTO userDTO, User user, AgencyDTO agencyDTO) {
    var sessionData = fromUserDTO(userDTO);
    var isTeaming = isTrue(agencyDTO.getTeamAgency());
    markCounsellorsOfTeamCentre(agencyDTO, null);
    boolean initialized = false;
    Long sessionId = null;

    try {
      var session =
          sessionService.initializeSession(
              user, userDTO, isTeaming, caseSharingModel(agencyDTO, isTeaming));
      initialized = nonNull(session) && nonNull(session.getId());
      sessionId = initialized ? session.getId() : null;
      sessionDataService.saveInitialSessionData(session, user, sessionData);

      return session;
    } catch (Exception ex) {
      if (initialized) {
        log.warn(
            "Session {} for user {} was already persisted; skipping user rollback after"
                + " session data failure",
            sessionId,
            user.getUsername(),
            ex);
      } else {
        rollbackFacade.rollBackUserAccount(
            RollbackUserAccountInformation.builder()
                .userId(user.getUserId())
                .user(user)
                .rollBackUserAccount(Boolean.parseBoolean(userDTO.getTermsAccepted()))
                .build());
      }

      var stepWord = initialized ? "save session data" : "initialize session";
      var message = String.format("Could not %s for user %s.", stepWord, user.getUsername());
      throw new InternalServerErrorException(message, ex);
    }
  }

  /**
   * #2056: a centre can be on team counselling through a rule of its Träger or the platform, and
   * then nobody ran the centre's type change that marks its counsellors. A team case needs that
   * mark for its room members and for the team case list, so the centre's counsellors get it before
   * the case exists. Counsellors who have it are left alone. A failure never refuses the
   * registration: the next team case of the centre marks them.
   */
  private void markCounsellorsOfTeamCentre(AgencyDTO agencyDTO, Consultant consultant) {
    if (!isTrue(agencyDTO.getTeamAgency()) || isNull(agencyDTO.getId())) {
      return;
    }
    try {
      var assigned =
          consultantAgencyAdminService.markForNewTeamCase(
              agencyDTO.getId(), consultant == null ? null : consultant.getId());
      // Matrix provisioning may save this previously loaded instance. Mirror only the
      // committed flag, including when the appointment's persistence context cached it.
      if (assigned && consultant != null) {
        consultant.setTeamConsultant(true);
      }
    } catch (RuntimeException failure) {
      log.warn(
          "Counsellors of team agency {} could not be marked as team counsellors ({})",
          agencyDTO.getId(),
          failure.getClass().getSimpleName());
    }
  }

  /**
   * FE#2494 *4: the case keeps the model it was created under, taken from the same centre read as
   * its team flag. It goes into the first insert (#1797): a case stored without it could be stamped
   * with a later setting of the centre. Null (centre unreachable) leaves the stamp to the snapshot
   * job; the model never fails the registration.
   */
  private CaseSharingModel caseSharingModel(AgencyDTO agencyDTO, boolean teamSession) {
    try {
      return caseSharingGate.modelForNewCase(
          agencyDTO, TenantContext.getCurrentTenant(), teamSession);
    } catch (RuntimeException failure) {
      log.warn(
          "Case sharing model of a new case in agency {} left to the snapshot job ({})",
          agencyDTO.getId(),
          failure.getClass().getSimpleName());
      return null;
    }
  }

  private AgencyDTO obtainVerifiedAgency(
      UserDTO userDTO, ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO) {
    AgencyDTO agencyDTO;
    try {
      agencyDTO =
          agencyVerifier.getVerifiedAgency(
              userDTO.getAgencyId(), requireNonNull(extendedConsultingTypeResponseDTO.getId()));
    } catch (HttpClientErrorException.Forbidden | HttpClientErrorException.Unauthorized ex) {
      log.warn(
          "Agency verification unavailable while creating session (agencyId={}): {}. "
              + "Using registration agency id as fallback.",
          userDTO.getAgencyId(),
          ex.getMessage());
      // The stand-in below says nothing about legal texts, so ask before using it
      // (ORISO-Frontend#3068). Refuses when the centre cannot be read at all.
      var centre =
          dpaPolicy.requireFoundAndReleasedCentre(userDTO.getAgencyId(), userDTO.getMainTopicId());
      // Its Träger is known all the same: the request belongs there (ORISO-Frontend#3066).
      agencyDTO =
          new AgencyDTO()
              .id(userDTO.getAgencyId())
              .teamAgency(false)
              .tenantId(centre == null ? null : centre.getTenantId());
    }

    if (isNull(agencyDTO)) {
      throw new BadRequestException(
          String.format(
              "Agency %s is not assigned to given consulting type %d",
              userDTO.getAgencyId(), extendedConsultingTypeResponseDTO.getId()));
    }

    return agencyDTO;
  }

  /**
   * The agency id and the main topic id reach us as two independent request fields, so a client can
   * pair a topic with an agency that never offered it. Registration then puts the advice seeker's
   * disclosure in front of a counselling centre that is not responsible for the subject, which is
   * exactly what agency search prevents by only listing agencies for the selected topic. Reject the
   * pairing here as well (ORISO-Frontend#1143).
   *
   * <p>Only a known, non-empty topic list is treated as an authority. An absent or empty list means
   * "this agency reports no topics", which is not the same statement as "this agency serves no
   * topics": the agency lookup can degrade to an unverified stub, and a deployment that does not
   * run topics in registration populates nothing. Enforcing on that would fail closed on missing
   * data and take registration down with it, while adding no protection - agency search already
   * inner-joins {@code agency_topic}, so an agency without topic rows cannot be offered to an
   * advice seeker in the first place.
   */
  private void verifyAgencyServesMainTopic(UserDTO userDTO, AgencyDTO agencyDTO) {
    var mainTopicId = userDTO.getMainTopicId();
    var agencyTopicIds = agencyDTO.getTopicIds();

    if (isNull(mainTopicId) || isNull(agencyTopicIds) || agencyTopicIds.isEmpty()) {
      return;
    }

    if (!agencyTopicIds.contains(mainTopicId)) {
      log.warn(
          "Rejected enquiry for agency {} with topic {}; the agency serves topics {}.",
          agencyDTO.getId(),
          mainTopicId,
          agencyTopicIds);
      throw new BadRequestException(
          String.format("Agency %s does not serve topic %s", agencyDTO.getId(), mainTopicId));
    }
  }

  private void checkIfAlreadyRegisteredToTopicAndSameAgency(
      User user, Long topicId, Long agencyId) {
    List<Session> sessions = sessionService.getSessionsForUserByMainTopicId(user, topicId);

    /* Only ACTIVE sessions (NEW / IN_PROGRESS) block a new enquiry. A user
    whose previous topic+agency session is DONE or IN_ARCHIVE must be able
    to re-open a fresh enquiry from their profile. */
    var sessionsWithSameAgencyAndTopic =
        sessions.stream()
            .filter(
                session -> session.getAgencyId() != null && session.getAgencyId().equals(agencyId))
            .filter(
                session ->
                    session.getStatus() == Session.SessionStatus.NEW
                        || session.getStatus() == Session.SessionStatus.IN_PROGRESS)
            .collect(Collectors.toList());

    if (CollectionUtils.isNotEmpty(sessionsWithSameAgencyAndTopic)) {
      log.error(
          String.format(
              "User %s is already registered to topic %d and agency %d",
              user.getUserId(), topicId, agencyId));
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.USER_ALREADY_REGISTERED_WITH_AGENCY_AND_TOPIC,
          HttpStatus.CONFLICT);
    }
  }

  private void checkIfAlreadyRegisteredToConsultingType(User user, int consultingTypeId) {
    List<Session> sessions =
        sessionService.getSessionsForUserByConsultingTypeId(user, consultingTypeId);

    if (CollectionUtils.isNotEmpty(sessions)) {
      log.error(
          String.format(
              "User %s is already registered to consulting type %d",
              user.getUserId(), consultingTypeId));
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.USER_ALREADY_REGISTERED_TO_CONSULTING_TYPE,
          HttpStatus.CONFLICT);
    }
  }
}
