package de.caritas.cob.userservice.api.service.session;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.toIsoTime;
import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;
import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static org.apache.commons.collections4.CollectionUtils.isNotEmpty;

import com.google.api.client.util.Lists;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionTopicDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.SessionTopic;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;

/** Service for sessions */
@Service
@RequiredArgsConstructor
@Slf4j
public class SessionService {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ConsultantTopicRepository consultantTopicRepository;
  private final @NonNull GroupChatParticipantRepository groupChatParticipantRepository;
  private final @NonNull AgencyService agencyService;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull UserService userService;
  private final @NonNull ConsultingTypeManager consultingTypeManager;
  private final @Nullable ConsultantSessionTopicEnrichmentService sessionTopicEnrichmentService;
  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull SessionSupervisionMarkerService supervisionMarkerService;
  private final @NonNull de.caritas.cob.userservice.api.service.enquiry
          .EnquiryRejectionPendingReadAccess
      rejectionReadAccess;
  private final @NonNull SessionOwnershipService sessionOwnershipService;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final @NonNull DirectInvitationMemberRepository directInvitationMembers;
  private final @NonNull de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService
      liveChatAccountClaims;
  private final @NonNull de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart
      archivedBeforeCleanupStart;

  @Value("${feature.topics.enabled}")
  private boolean topicsFeatureEnabled;

  @Value("${user.anonymous.deleteworkflow.periodMinutes:2820}")
  private int liveChatDeletionPeriodMinutes;

  /**
   * Returns the sessions for a user
   *
   * @return the sessions
   */
  public List<Session> getSessionsForUser(User user) {
    return sessionRepository.findByUser(user);
  }

  /**
   * Returns the session for the provided sessionId.
   *
   * @param sessionId the session ID
   * @return {@link Session}
   */
  public Optional<Session> getSession(Long sessionId) {
    return sessionRepository.findById(sessionId);
  }

  /** Returns the session while holding a write lock for the surrounding transaction. */
  public Optional<Session> getSessionForUpdate(Long sessionId) {
    return sessionRepository.findByIdForUpdate(sessionId);
  }

  /**
   * Returns the session only if the authenticated user is allowed to access it.
   *
   * @param sessionId the session ID
   * @param authenticatedUser the authenticated caller
   * @return the authorized {@link Session}
   */
  public Session assertUserHasAccess(Long sessionId, AuthenticatedUser authenticatedUser) {
    var roles = Optional.ofNullable(authenticatedUser.getRoles()).orElse(emptySet());
    var visible = getSession(sessionId);
    if (visible.isEmpty()) {
      // A colleague admitted from another Träger is a participant of a members-only chat whose
      // session stays in the creator's tenant: participation alone opens it. Fail closed for
      // everyone else.
      return participantSessionAcrossTenants(sessionId, authenticatedUser.getUserId(), roles)
          .orElseThrow(() -> new NotFoundException("Session with id %s not found.", sessionId));
    }
    var session = visible.get();

    checkUserPermissionForSession(session, authenticatedUser.getUserId(), roles);
    return session;
  }

  /** Session-data edits by an asker also support the anonymous live-chat owner. */
  public Session assertAskerHasAccess(Long sessionId, AuthenticatedUser authenticatedUser) {
    Session session =
        getSession(sessionId)
            .orElseThrow(() -> new NotFoundException("Session with id %s not found.", sessionId));
    if (session.getUser() == null || authenticatedUser.getUserId() == null) {
      throw new ForbiddenException("The session has no accessible asker owner");
    }
    var roles = Optional.ofNullable(authenticatedUser.getRoles()).orElse(emptySet());
    checkAskerPermissionForSession(session, authenticatedUser.getUserId(), roles);
    return session;
  }

  private Optional<Session> participantSessionAcrossTenants(
      Long sessionId, String userId, Set<String> roles) {
    if (!roles.contains(UserRole.CONSULTANT.getValue()) || userId == null) {
      return Optional.empty();
    }
    return consultantService
        .getConsultant(userId)
        .flatMap(consultant -> participantSessionAcrossTenants(sessionId, consultant));
  }

  /**
   * The session of a members-only chat, loaded across Träger, when the consultant is one of its
   * participants. Fail closed: everyone else gets nothing.
   */
  private Optional<Session> participantSessionAcrossTenants(Long sessionId, Consultant consultant) {
    return TenantContext.supplyAcrossTenants(() -> sessionRepository.findById(sessionId))
        .filter(session -> membersOnlyChatAccess.admits(session, consultant));
  }

  /**
   * Returns the sessions for the given user and consultingType.
   *
   * @param user {@link User}
   * @return list of {@link Session}
   */
  public List<Session> getSessionsForUserByConsultingTypeId(User user, int consultingTypeId) {
    return sessionRepository.findByUserAndConsultingTypeId(user, consultingTypeId);
  }

  public List<Session> getSessionsForUserByMainTopicId(User user, Long topicId) {
    return sessionRepository.findByUserAndMainTopicId(user, topicId);
  }

  /**
   * Updates the given session by assigning the provided consultant and {@link SessionStatus}.
   *
   * @param session the session
   * @param consultant the consultant
   * @param status the status of the session
   */
  public SessionOwnershipService.OwnershipChange updateConsultantAndStatusForSession(
      Session session, Consultant consultant, SessionStatus status) {
    stampConversationTypeIfAbsent(session);
    return sessionOwnershipService.updateOwnerAndStatus(session, consultant, status);
  }

  public boolean compensateConsultantAssignment(
      Long sessionId,
      SessionOwnershipService.OwnershipChange assignment,
      Consultant previousConsultant,
      SessionStatus previousStatus,
      boolean clearDepartment) {
    return sessionOwnershipService.compensateOwnerChange(
        sessionId, assignment, previousConsultant, previousStatus, nowInUtc(), clearDepartment);
  }

  /**
   * Returns a list of current sessions (no matter if an enquiry message has been written or not)
   * for the provided user ID.
   *
   * @param userId Keycloak/MariaDB user ID
   * @return {@link List} of {@link UserSessionResponseDTO}
   */
  // #2175: the asker alias reads the lazy sessionData while mapping.
  @Transactional(readOnly = true)
  public List<UserSessionResponseDTO> getSessionsForUserId(String userId) {
    List<UserSessionResponseDTO> sessionResponseDTOs = new ArrayList<>();
    List<Session> sessions = sessionRepository.findByUserUserId(userId);
    if (isNotEmpty(sessions)) {
      List<Long> agencyIds =
          sessions.stream()
              .map(Session::getAgencyId)
              .filter(Objects::nonNull)
              .collect(Collectors.toList());
      List<AgencyDTO> agencies = getAgenciesSafely(agencyIds, "user " + userId);
      sessionResponseDTOs = convertToUserSessionResponseDTO(sessions, agencies);
    }
    return sessionResponseDTOs;
  }

  /**
   * #1747: the shared conversations of an appointment invitation the asker joined as a later
   * person. The first person owns the session; everybody after them is only a confirmed member and
   * would otherwise not see the conversation they just entered. Sessions the asker owns are left
   * out, {@link #getSessionsForUserId} lists those.
   */
  @Transactional(readOnly = true)
  public List<UserSessionResponseDTO> getInvitationMemberSessionsForUserId(String userId) {
    var memberSessionIds =
        new HashSet<>(directInvitationMembers.findMemberSessionIdsByUserId(userId));
    if (memberSessionIds.isEmpty()) {
      return new ArrayList<>();
    }
    var sessions =
        StreamSupport.stream(sessionRepository.findAllById(memberSessionIds).spliterator(), false)
            .filter(session -> !isOwnedBy(session, userId))
            .collect(Collectors.toList());
    if (sessions.isEmpty()) {
      return new ArrayList<>();
    }
    return convertToUserSessionResponseDTO(sessions, fetchAgencies(sessions), userId);
  }

  /**
   * Initialize a {@link Session} and assign given consultant directly.
   *
   * @param user the user
   * @param userDto the dto of the user
   * @return the initialized session
   */
  public Session initializeDirectSession(
      Consultant consultant, User user, UserDTO userDto, boolean isTeamSession) {
    return initializeDirectSession(consultant, user, userDto, isTeamSession, null);
  }

  /**
   * As {@link #initializeDirectSession(Consultant, User, UserDTO, boolean)}, with the case sharing
   * model set before the first insert (FE#2494 *4). A null model leaves it to the snapshot job.
   */
  public Session initializeDirectSession(
      Consultant consultant,
      User user,
      UserDTO userDto,
      boolean isTeamSession,
      CaseSharingModel caseSharingModel) {
    var session =
        initializeSession(
            user,
            userDto,
            isTeamSession,
            RegistrationType.REGISTERED,
            SessionStatus.NEW,
            caseSharingModel);
    session.setConsultant(consultant);
    // FE#2710: a counsellor-link or booking session is directly assigned. The department room
    // backfill and the leaver revocations recognise its room by this flag, so it is persisted here,
    // before the room is provisioned.
    session.setIsConsultantDirectlySet(true);
    return saveSession(session);
  }

  /**
   * Initialize a {@link Session} as initial registered enquiry.
   *
   * @param user the user
   * @param userDto the dto of the user
   * @return the initialized session
   */
  public Session initializeSession(User user, UserDTO userDto, boolean isTeamSession) {
    return initializeSession(
        user, userDto, isTeamSession, RegistrationType.REGISTERED, SessionStatus.NEW);
  }

  /**
   * Initialize a {@link Session}.
   *
   * @param user {@link User}
   * @param userDto {@link UserDTO}
   * @param isTeamSession is team session flag
   * @param registrationType {@link RegistrationType}
   * @param sessionStatus {@link SessionStatus}
   * @return the initialized {@link Session}
   */
  public Session initializeSession(
      User user,
      UserDTO userDto,
      boolean isTeamSession,
      RegistrationType registrationType,
      SessionStatus sessionStatus) {
    return initializeSession(user, userDto, isTeamSession, registrationType, sessionStatus, null);
  }

  /** The case sharing model is part of the first insert; the column is write-once (FE#2494). */
  private Session initializeSession(
      User user,
      UserDTO userDto,
      boolean isTeamSession,
      RegistrationType registrationType,
      SessionStatus sessionStatus,
      CaseSharingModel caseSharingModel) {
    var extendedConsultingTypeResponseDTO = obtainConsultingTypeSettings(userDto);

    var session =
        Session.builder()
            .user(user)
            .tenantId(TenantContext.getCurrentTenant())
            .consultingTypeId(obtainCheckedConsultingTypeId(extendedConsultingTypeResponseDTO))
            .registrationType(registrationType)
            .postcode(userDto.getPostcode())
            .agencyId(userDto.getAgencyId())
            .languageCode(LanguageCode.de)
            .status(sessionStatus)
            .teamSession(isTeamSession)
            .caseSharingModel(caseSharingModel)
            .createDate(nowInUtc())
            .updateDate(nowInUtc())
            .mainTopicId(userDto.getMainTopicId())
            .userGender(userDto.getUserGender())
            .userAge(userDto.getUserAge())
            .counsellingRelation(userDto.getCounsellingRelation())
            .referer(userDto.getReferer())
            .isConsultantDirectlySet(false)
            .build();

    Session savedSession = saveSession(session);
    savedSession.setSessionTopics(createSessionTopics(userDto.getTopicIds(), savedSession));
    return saveSession(savedSession);
  }

  private List<SessionTopic> createSessionTopics(
      Collection<Long> topicsOfInterest, Session session) {
    if (topicsOfInterest != null) {
      return topicsOfInterest.stream()
          .map(topicId -> createNewSessionTopic(session, topicId))
          .collect(Collectors.toList());
    } else {
      return Lists.newArrayList();
    }
  }

  private SessionTopic createNewSessionTopic(Session session, Long topicId) {
    return SessionTopic.builder()
        .topicId(topicId)
        .session(session)
        .createDate(LocalDateTime.now())
        .updateDate(LocalDateTime.now())
        .build();
  }

  private ExtendedConsultingTypeResponseDTO obtainConsultingTypeSettings(UserDTO userDTO) {
    return consultingTypeManager.getConsultingTypeSettings(userDTO.getConsultingType());
  }

  private Integer obtainCheckedConsultingTypeId(
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO) {
    var consultingTypeId = extendedConsultingTypeResponseDTO.getId();
    if (isNull(consultingTypeId)) {
      throw new BadRequestException("Consulting type id must not be null");
    }
    return consultingTypeId;
  }

  /** Finalizes only the still-current enquiry after encrypted Matrix event readback. */
  @Transactional
  public Session finalizeEnquiry(Session expected, String language, String matrixRoomId) {
    var sentAt = nowInUtc();
    // ORISO-Frontend#1605: mark the account before the session is locked. The deletion of
    // registrations without a first message locks the account first and the sessions second, so
    // the same order here cannot deadlock with it. A refused finalization rolls this back.
    sessionRepository.recordFirstMessageOfUser(expected.getUser().getUserId(), sentAt);
    var current =
        sessionRepository
            .findByIdForUpdate(expected.getId())
            .orElseThrow(() -> new NotFoundException("Session unavailable"));
    if (current.getStatus() == SessionStatus.REJECTED
        || current.getEnquiryMessageDate() != null
        || !java.util.Objects.equals(current.getTenantId(), expected.getTenantId())
        || !java.util.Objects.equals(current.getAgencyId(), expected.getAgencyId())
        || !java.util.Objects.equals(current.getUser().getUserId(), expected.getUser().getUserId())
        || !java.util.Objects.equals(current.getMatrixRoomId(), expected.getMatrixRoomId())) {
      throw new de.caritas.cob.userservice.api.exception.httpresponses.ConflictException(
          "Enquiry is no longer available for finalization");
    }
    current.setMatrixRoomId(matrixRoomId);
    current.setStatus(
        current.getConsultant() == null ? SessionStatus.NEW : SessionStatus.IN_PROGRESS);
    current.setEnquiryMessageDate(sentAt);
    if (language != null) current.setLanguageCode(LanguageCode.getByCode(language));
    return saveSession(current);
  }

  /**
   * FE#2494 *4: stamps the case sharing model once. The column is write-once, so this repository
   * update is the only way the stamp is set and a later whole-entity save cannot overwrite it.
   */
  public void stampCaseSharingModel(Session session, CaseSharingModel model) {
    if (session == null || session.getId() == null || model == null) {
      return;
    }
    if (sessionRepository.stampCaseSharingModel(session.getId(), model) > 0) {
      session.setCaseSharingModel(model);
      return;
    }
    // Already stamped (by the snapshot job, for one): the stored write-once stamp wins.
    sessionRepository
        .findById(session.getId())
        .map(Session::getCaseSharingModel)
        .ifPresent(session::setCaseSharingModel);
  }

  /**
   * Save a {@link Session} to the database.
   *
   * @param session the session
   * @return the {@link Session}
   */
  public Session saveSession(Session session) {
    stampConversationTypeIfAbsent(session);
    return sessionRepository.save(session);
  }

  private void stampConversationTypeIfAbsent(Session session) {
    if (session.getConversationType() == null) {
      /* ADR-006 addendum 2026-09-04: `teamSession` is NOT a modality. It also marks a
       * "Team-Beratungsstelle" 1:1 case (every counsellor of the agency may see it), so deriving
       * INTERNAL_GROUP from it labelled ordinary counselling as an internal group chat. The only
       * producer of INTERNAL_GROUP/SELF_HELP sessions is CreateChatFacade, which stamps the
       * modality explicitly before saving; everything that reaches this default is a 1:1 case. */
      session.setConversationType(
          session.getRegistrationType() == Session.RegistrationType.ANONYMOUS
              ? ConversationType.LIVE_CHAT
              : ConversationType.AGENCY_COUNSELLING);
    }
  }

  /**
   * Returns a list of {@link ConsultantSessionResponseDTO} containing team sessions excluding
   * sessions which are taken by the consultant.
   *
   * @param consultant the consultant
   * @return A list of {@link ConsultantSessionResponseDTO}
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getTeamSessionsForConsultant(Consultant consultant) {

    List<Session> sessions = new ArrayList<>();

    Set<ConsultantAgency> consultantAgencies = consultant.getConsultantAgencies();
    if (nonNull(consultantAgencies)) {
      List<Long> consultantAgencyIds =
          consultantAgencies.stream()
              .map(ConsultantAgency::getAgencyId)
              .collect(Collectors.toList());

      // Get traditional team sessions (where consultant is NOT the owner)
      List<Session> teamSessions =
          sessionRepository
              .findByAgencyIdInAndConsultantNotAndStatusAndTeamSessionOrderByCreateDateAsc(
                  consultantAgencyIds, consultant, SessionStatus.IN_PROGRESS, true);
      if (teamSessions != null) {
        sessions.addAll(teamSessions);
      }

      // MATRIX MIGRATION: Also get group chat sessions where consultant is the creator
      List<Session> ownedGroupChats =
          sessionRepository.findByConsultantAndTeamSessionAndStatus(
              consultant, true, SessionStatus.IN_PROGRESS);
      if (ownedGroupChats != null) {
        sessions.addAll(ownedGroupChats);
      }

      // MATRIX MIGRATION: Also get group chat sessions where consultant is a participant
      List<GroupChatParticipant> participations =
          groupChatParticipantRepository.findByConsultantId(consultant.getId());
      if (participations != null && !participations.isEmpty()) {
        List<Long> participantSessionIds =
            participations.stream()
                .map(GroupChatParticipant::getChatId)
                .collect(Collectors.toList());
        Iterable<Session> participantSessionsIterable =
            sessionRepository.findAllById(participantSessionIds);
        List<Session> participantSessions = new ArrayList<>();
        participantSessionsIterable.forEach(participantSessions::add);
        if (!participantSessions.isEmpty()) {
          sessions.addAll(participantSessions);
        }
      }

      // SUPERVISION: Also get sessions where consultant is a supervisor
      List<SessionSupervisor> supervisions =
          sessionSupervisorRepository.findActiveSupervisionsByConsultantId(consultant.getId());
      if (supervisions != null && !supervisions.isEmpty()) {
        List<Session> supervisedSessions =
            supervisions.stream()
                .map(ss -> ss.getSession())
                .filter(s -> s.getStatus() == SessionStatus.IN_PROGRESS)
                .collect(Collectors.toList());
        if (!supervisedSessions.isEmpty()) {
          sessions.addAll(supervisedSessions);
        }
      }
    }

    return mapSessionsToConsultantSessionDto(withoutExcluded(sessions, consultant));
  }

  /**
   * Retrieves all related registered enquiries of given {@link Consultant}.
   *
   * @param consultant the consultant
   * @return the related {@link ConsultantSessionResponseDTO}s
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getRegisteredEnquiriesForConsultant(
      Consultant consultant) {
    List<Session> mergedSessions = new ArrayList<>();

    Set<ConsultantAgency> consultantAgencies = consultant.getConsultantAgencies();
    if (isNotEmpty(consultantAgencies)) {
      List<Long> consultantAgencyIds =
          consultantAgencies.stream()
              .map(ConsultantAgency::getAgencyId)
              .collect(Collectors.toList());
      mergedSessions.addAll(retrieveRegisteredSessions(consultantAgencyIds));
    }

    List<Long> consultantTopicIds =
        consultantTopicRepository.findTopicIdsByConsultantId(consultant.getId());
    if (isNotEmpty(consultantTopicIds)) {
      mergedSessions.addAll(retrieveRegisteredSessionsByMainTopicIds(consultantTopicIds));
    }

    if (mergedSessions.isEmpty()) {
      return emptyList();
    }

    List<Session> dedupedSessions =
        mergedSessions.stream()
            .filter(Objects::nonNull)
            .collect(
                Collectors.collectingAndThen(
                    Collectors.toMap(
                        Session::getId,
                        session -> session,
                        (left, right) -> left,
                        LinkedHashMap::new),
                    map -> new ArrayList<>(map.values())));

    dedupedSessions.sort(
        Comparator.comparing(
                Session::getCreateDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .reversed());

    return mapSessionsToConsultantSessionDto(dedupedSessions);
  }

  private List<Session> retrieveRegisteredSessions(List<Long> consultantAgencyIds) {
    return this.sessionRepository
        .findByAgencyIdInAndConsultantIsNullAndStatusAndRegistrationTypeOrderByCreateDateDesc(
            consultantAgencyIds, SessionStatus.NEW, RegistrationType.REGISTERED)
        .stream()
        // Anonymous-style registrations can be created via /users/askers/new and therefore have
        // registrationType REGISTERED. Keep them hidden in consultant inquiries until consent.
        .filter(this::isVisibleRegisteredEnquiryForConsultant)
        .collect(Collectors.toList());
  }

  private List<Session> retrieveRegisteredSessionsByMainTopicIds(List<Long> topicIds) {
    return this.sessionRepository
        .findByMainTopicIdInAndConsultantIsNullAndStatusAndRegistrationTypeOrderByCreateDateDesc(
            topicIds, SessionStatus.NEW, RegistrationType.REGISTERED)
        .stream()
        .filter(this::isAnonymousStyleRegistration)
        .filter(this::isVisibleRegisteredEnquiryForConsultant)
        .collect(Collectors.toList());
  }

  private boolean isVisibleRegisteredEnquiryForConsultant(Session session) {
    if (!isAnonymousStyleRegistration(session)) {
      return nonNull(session.getEnquiryMessageDate());
    }
    return nonNull(session.getUser()) && nonNull(session.getUser().getDataPrivacyConfirmation());
  }

  /** Returns true for invite-link / live-chat style registrations stored as REGISTERED. */
  public boolean isAnonymousStyleRegistration(Session session) {
    return AnonymousSessionRegistration.matches(session);
  }

  /**
   * Retrieves all related active sessions of given {@link Consultant}.
   *
   * @param consultant the consultant
   * @return the related {@link ConsultantSessionResponseDTO}s
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getActiveAndDoneSessionsForConsultant(
      Consultant consultant) {
    return Stream.of(
            getSessionsForConsultantByStatus(consultant, SessionStatus.IN_PROGRESS),
            getSessionsForConsultantByStatus(consultant, SessionStatus.DONE))
        .flatMap(Collection::stream)
        .map(session -> new SessionMapper().toConsultantSessionDto(session))
        .collect(Collectors.toList());
  }

  private List<Session> getSessionsForConsultantByStatus(
      Consultant consultant, SessionStatus sessionStatus) {
    // Get sessions where consultant is assigned
    List<Session> assignedSessions =
        withAcceptedLiveChatsOfOtherTenants(
            sessionRepository.findByConsultantAndStatus(consultant, sessionStatus),
            consultant,
            sessionStatus);

    // Get sessions where consultant is a supervisor
    List<SessionSupervisor> supervisions =
        sessionSupervisorRepository.findActiveSupervisionsByConsultantId(consultant.getId());
    List<Session> supervisedSessions =
        supervisions.stream()
            .map(ss -> ss.getSession())
            .filter(s -> s.getStatus() == sessionStatus)
            .collect(Collectors.toList());

    // Combine and deduplicate
    List<Session> allSessions = new ArrayList<>(assignedSessions);
    for (Session supervised : supervisedSessions) {
      if (!allSessions.stream().anyMatch(s -> s.getId().equals(supervised.getId()))) {
        allSessions.add(supervised);
      }
    }

    return withoutExcluded(allSessions, consultant);
  }

  /**
   * Adds the anonymous Live Chats the consultant accepted from another Träger's queue.
   *
   * <p>#774 follow-up: the Live Chat queue is cross-tenant by topic, and an accepted chat keeps the
   * guest's tenant. The tenant-filtered list query above therefore never returned it: the chat was
   * gone from the queue (no longer NEW) and missing from the counsellor's own conversations, so it
   * disappeared from the list while it was still running. Only sessions this consultant is the
   * directly assigned advisor of are added, and only anonymous ones — the same narrow scope as
   * {@link #getDirectlyAssignedSessionsByIdsCrossTenant}, which already opens them by id.
   */
  private List<Session> withAcceptedLiveChatsOfOtherTenants(
      List<Session> ownTenantSessions, Consultant consultant, SessionStatus sessionStatus) {
    if (TenantContext.isTechnicalOrSuperAdminContext()) {
      return ownTenantSessions;
    }
    List<Session> acceptedLiveChats =
        TenantContext.supplyAcrossTenants(
            () ->
                sessionRepository.findByConsultantAndStatusAndRegistrationType(
                    consultant, sessionStatus, RegistrationType.ANONYMOUS));
    if (acceptedLiveChats == null || acceptedLiveChats.isEmpty()) {
      return ownTenantSessions;
    }
    var knownIds = ownTenantSessions.stream().map(Session::getId).collect(Collectors.toSet());
    List<Session> all = new ArrayList<>(ownTenantSessions);
    acceptedLiveChats.stream()
        .filter(session -> session.isAdvisedBy(consultant.getId()))
        .filter(session -> knownIds.add(session.getId()))
        .forEach(all::add);
    return all;
  }

  /**
   * Leaves out the sessions of members-only chats the consultant does not take part in, whatever
   * else lists them (assignment, supervision row).
   */
  private List<Session> withoutExcluded(List<Session> sessions, Consultant consultant) {
    var excluded = membersOnlyChatAccess.excludedSessionIds(sessions, consultant);
    return excluded.isEmpty()
        ? sessions
        : sessions.stream()
            .filter(session -> !excluded.contains(session.getId()))
            .collect(Collectors.toList());
  }

  private List<UserSessionResponseDTO> convertToUserSessionResponseDTO(
      List<Session> sessions, List<AgencyDTO> agencies) {
    return sessions.stream()
        .map(session -> buildUserSessionDTO(session, agencies))
        .collect(Collectors.toList());
  }

  /**
   * #1747: the list a given asker reads. A session they own carries their own alias and postcode; a
   * session they only joined as a later person of an appointment invitation carries neither, so the
   * first person's user id, username, display name and postcode never reach the others.
   */
  private List<UserSessionResponseDTO> convertToUserSessionResponseDTO(
      List<Session> sessions, List<AgencyDTO> agencies, String viewerUserId) {
    return sessions.stream()
        .map(
            session ->
                isOwnedBy(session, viewerUserId)
                    ? buildUserSessionDTO(session, agencies)
                    : withoutOwnerIdentity(buildUserSessionDTO(session, agencies)))
        .collect(Collectors.toList());
  }

  private static UserSessionResponseDTO withoutOwnerIdentity(UserSessionResponseDTO dto) {
    dto.setUser(null);
    if (dto.getSession() != null) {
      dto.getSession().setPostcode(null);
    }
    return dto;
  }

  private UserSessionResponseDTO buildUserSessionDTO(Session session, List<AgencyDTO> agencies) {
    var mapper = new SessionMapper();
    return new UserSessionResponseDTO()
        .session(mapper.convertToSessionDTO(session))
        .user(mapper.toOwnSessionAlias(session))
        .agency(
            agencies.stream()
                .filter(agency -> agency.getId().longValue() == session.getAgencyId().longValue())
                .findAny()
                .orElse(null))
        .consultant(
            nonNull(session.getConsultant())
                ? convertToSessionConsultantForUserDTO(session.getConsultant())
                : null);
  }

  private SessionConsultantForUserDTO convertToSessionConsultantForUserDTO(Consultant consultant) {
    return new SessionConsultantForUserDTO(
        consultant.getId(),
        consultant.getUsername(),
        consultant.isAbsent(),
        consultant.getAbsenceMessage(),
        null,
        // #1047: the advice seeker must see the avatar the counsellor chose (#1046).
        consultant.getAvatarKind() != null ? consultant.getAvatarKind().name() : null,
        consultant.getAvatarId());
  }

  /**
   * Delete a {@link Session}
   *
   * @param session the {@link Session}
   */
  public void deleteSession(Session session) {
    sessionRepository.delete(session);
  }

  /**
   * Retrieves user sessions by user ID and Matrix room IDs.
   *
   * @param userId the user ID
   * @param matrixRoomIds Matrix room IDs
   * @param roles the roles of the given user
   * @return {@link UserSessionResponseDTO}
   */
  // #2175: the asker alias reads the lazy sessionData while mapping.
  @Transactional(readOnly = true)
  public List<UserSessionResponseDTO> getSessionsByUserAndRoomIds(
      String userId, Set<String> matrixRoomIds, Set<String> roles) {
    checkForAskerRoles(roles);
    var sessions = sessionRepository.findByMatrixRoomIdIn(matrixRoomIds);
    checkAskerReadPermissionForSessions(sessions, userId, roles);
    List<AgencyDTO> agencies = fetchAgencies(sessions);
    return convertToUserSessionResponseDTO(sessions, agencies, userId);
  }

  /**
   * Retrieves user sessions by user ID and session IDs
   *
   * @param userId the user ID
   * @param sessionIds the session IDs
   * @param roles the roles of the given user
   * @return {@link UserSessionResponseDTO}
   */
  // #2175: the asker alias reads the lazy sessionData while mapping.
  @Transactional(readOnly = true)
  public List<UserSessionResponseDTO> getSessionsByUserAndSessionIds(
      String userId, Set<Long> sessionIds, Set<String> roles) {
    checkForAskerRoles(roles);
    var sessions =
        StreamSupport.stream(sessionRepository.findAllById(sessionIds).spliterator(), false)
            .collect(Collectors.toList());
    checkAskerReadPermissionForSessions(sessions, userId, roles);
    List<AgencyDTO> agencies = fetchAgencies(sessions);
    return convertToUserSessionResponseDTO(sessions, agencies, userId);
  }

  private List<AgencyDTO> fetchAgencies(List<Session> sessions) {
    Set<Long> agencyIds =
        sessions.stream()
            .map(Session::getAgencyId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    return getAgenciesSafely(new ArrayList<>(agencyIds), "session list lookup");
  }

  private List<AgencyDTO> getAgenciesSafely(List<Long> agencyIds, String context) {
    if (agencyIds == null || agencyIds.isEmpty()) {
      return emptyList();
    }
    try {
      return agencyService.getAgencies(agencyIds);
    } catch (HttpClientErrorException.Forbidden e) {
      // Do not break login/session bootstrap when agency service denies access for this token.
      log.warn("Forbidden while loading agencies for {}: {}", context, e.getMessage());
      return emptyList();
    }
  }

  /**
   * Retrieves consultant sessions by consultant ID and Matrix room IDs.
   *
   * @param consultant the ID of the consultant
   * @param matrixRoomIds Matrix room IDs
   * @param roles the roles of the given consultant
   * @return {@link ConsultantSessionResponseDTO}
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getAllowedSessionsByConsultantAndRoomIds(
      Consultant consultant, Set<String> matrixRoomIds, Set<String> roles) {
    checkForUserOrConsultantRole(roles);
    var sessions = sessionRepository.findByMatrixRoomIdIn(matrixRoomIds);

    List<Session> allowedSessions =
        sessions.stream()
            .filter(session -> isConsultantPermittedToSession(consultant, session))
            .collect(Collectors.toList());

    return mapSessionsToConsultantSessionDto(allowedSessions);
  }

  /**
   * Retrieves consultant sessions by session IDs
   *
   * @param consultant the ID of the consultant
   * @param sessionIds the session IDs
   * @param roles the roles of the given consultant
   * @return {@link ConsultantSessionResponseDTO}
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getSessionsByIds(
      Consultant consultant, Set<Long> sessionIds, Set<String> roles) {
    checkForUserOrConsultantRole(roles);
    var sessions =
        StreamSupport.stream(sessionRepository.findAllById(sessionIds).spliterator(), false)
            .filter(session -> isConsultantPermittedToSession(consultant, session))
            .collect(Collectors.toList());
    return mapSessionsToConsultantSessionDto(sessions);
  }

  /**
   * Loads anonymous Live Chat queue entries by id for a consultant, applying the exact same
   * topic-based, cross-tenant visibility the queue itself uses ({@link
   * de.caritas.cob.userservice.api.conversation.provider.AnonymousEnquiryConversationListProvider}).
   *
   * <p>#774: the queue makes anonymous NEW enquiries visible by the consultant's topics across
   * tenants, but {@link #getSessionsByIds} only permits sessions the consultant is assigned to /
   * shares an agency with, and runs tenant-filtered. A consultant could therefore see a live chat
   * request in the queue yet receive 204 opening it, blocking acceptance. This method is the scoped
   * fallback the open path uses so a visible request can always be opened; it never widens access
   * to registered sessions.
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getVisibleAnonymousLiveChatEnquiriesByIds(
      Consultant consultant, Set<Long> sessionIds) {
    if (!isNotEmpty(sessionIds)) {
      return emptyList();
    }
    var topicIds = consultantTopicRepository.findTopicIdsByConsultantId(consultant.getId());
    if (topicIds == null || topicIds.isEmpty()) {
      return emptyList();
    }
    var sessions =
        TenantContext.supplyAcrossTenants(
            () ->
                sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
                    sessionIds,
                    new HashSet<>(topicIds),
                    SessionStatus.NEW,
                    RegistrationType.ANONYMOUS));
    return mapSessionsToConsultantSessionDto(sessions);
  }

  /**
   * The anonymous Live Chat enquiry with this id, if the anonymous queue shows it to the
   * consultant: same topic-based, cross-tenant visibility as {@link
   * #getVisibleAnonymousLiveChatEnquiriesByIds}, returned as the entity.
   */
  @Transactional(readOnly = true)
  public Optional<Session> findVisibleAnonymousLiveChatEnquiry(
      Consultant consultant, Long sessionId) {
    var topicIds = consultantTopicRepository.findTopicIdsByConsultantId(consultant.getId());
    if (topicIds == null || topicIds.isEmpty()) {
      return Optional.empty();
    }
    return TenantContext.supplyAcrossTenants(
            () ->
                sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
                    Set.of(sessionId),
                    new HashSet<>(topicIds),
                    SessionStatus.NEW,
                    RegistrationType.ANONYMOUS))
        .stream()
        .findFirst();
  }

  /**
   * Loads sessions the consultant is <b>directly assigned to</b> by id, bypassing the tenant
   * filter.
   *
   * <p>#774 follow-up: once a consultant accepts a cross-tenant anonymous Live Chat, the session
   * becomes IN_PROGRESS and keeps the asker's tenant. The frontend then re-reads it by id to route
   * to the accepted conversation, but {@link #getSessionsByIds} is tenant-filtered and no longer
   * matches the anonymous-NEW fallback above, so the post-accept read returns 204 and the accepted
   * chat never opens. This scoped fallback resolves such a session across tenants, but only when
   * the consultant is its directly assigned advisor ({@link Session#isAdvisedBy(Consultant)}) or a
   * participant of the members-only chat it belongs to — it never widens access by agency or topic,
   * and it does not change the session's tenant ownership (the asker keeps seeing their own chat).
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getDirectlyAssignedSessionsByIdsCrossTenant(
      Consultant consultant, Set<Long> sessionIds) {
    if (!isNotEmpty(sessionIds)) {
      return emptyList();
    }
    var sessions =
        TenantContext.supplyAcrossTenants(
            () ->
                StreamSupport.stream(sessionRepository.findAllById(sessionIds).spliterator(), false)
                    .filter(
                        session ->
                            session.isAdvisedBy(consultant)
                                || membersOnlyChatAccess.admits(session, consultant))
                    .filter(session -> !membersOnlyChatAccess.excludes(session, consultant))
                    .collect(Collectors.toList()));
    return mapSessionsToConsultantSessionDto(sessions);
  }

  /**
   * Returns the session for the provided Matrix room ID after verifying access.
   *
   * @param matrixRoomId Matrix room ID
   * @param userId application account ID
   * @param roles user roles
   * @return {@link Session}
   */
  public Session getSessionByMatrixRoomIdAndUser(
      String matrixRoomId, String userId, Set<String> roles) {
    var session = getSessionByMatrixRoomId(matrixRoomId);
    checkUserPermissionForSession(session, userId, roles);

    return session;
  }

  public Session getSessionByMatrixRoomId(String matrixRoomId) {
    return sessionRepository
        .findByMatrixRoomId(matrixRoomId)
        .orElseThrow(
            () -> new NotFoundException("Session with Matrix room ID %s not found.", matrixRoomId));
  }

  private void checkUserPermissionForSession(Session session, String userId, Set<String> roles) {
    checkForUserOrConsultantRole(roles);
    checkIfUserAndNotOwnerOfSession(session, userId, roles);
    checkIfConsultantAndNotAssignedToSessionOrAgency(session, userId, roles);
  }

  private void checkForUserOrConsultantRole(Set<String> roles) {
    if (!roles.contains(UserRole.USER.getValue())
        && !roles.contains(UserRole.CONSULTANT.getValue())) {
      throw new ForbiddenException(
          "No user or consultant role to retrieve sessions", LogService::logForbidden);
    }
  }

  private void checkForAskerRoles(Set<String> roles) {
    if (!roles.contains(UserRole.USER.getValue())
        && !roles.contains(UserRole.ANONYMOUS.getValue())
        && !roles.contains(UserRole.CONSULTANT.getValue())) {
      throw new ForbiddenException(
          "No user or consultant role to retrieve sessions", LogService::logForbidden);
    }
  }

  private void checkAskerPermissionForSession(Session session, String userId, Set<String> roles) {
    if ((roles.contains(UserRole.USER.getValue())
            || session.getRegistrationType() == RegistrationType.ANONYMOUS
                && roles.contains(UserRole.ANONYMOUS.getValue()))
        && session.getUser().getUserId().equals(userId)) {
      return;
    }
    throw new ForbiddenException(
        String.format("Asker %s not allowed to access session with ID %s", userId, session.getId()),
        LogService::logForbidden);
  }

  /**
   * Reading sessions: the owner, or (#1747) an asker who is a confirmed member of the shared
   * conversation of an appointment invitation (same states as {@code
   * DirectInvitationMemberships.isMember}). Writes keep {@link #checkAskerPermissionForSession},
   * which admits the owner only.
   */
  private void checkAskerReadPermissionForSessions(
      List<Session> sessions, String userId, Set<String> roles) {
    // One membership read per request, not one per session (only when a session is not the
    // caller's own).
    var othersSessionIds =
        sessions.stream()
            .filter(session -> !isOwnedBy(session, userId))
            .map(Session::getId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    Set<Long> memberSessionIds =
        roles.contains(UserRole.USER.getValue()) && userId != null && !othersSessionIds.isEmpty()
            ? directInvitationMembers.findByUserIdAndSessionIdIn(userId, othersSessionIds).stream()
                .filter(
                    de.caritas.cob.userservice.api.service.agencyinvitelink
                            .DirectInvitationMemberships
                        ::isMember)
                .map(de.caritas.cob.userservice.api.model.DirectInvitationMember::getSessionId)
                .collect(Collectors.toSet())
            : Set.of();
    sessions.forEach(
        session -> {
          if (roles.contains(UserRole.USER.getValue())
              && !isOwnedBy(session, userId)
              && session.getId() != null
              && memberSessionIds.contains(session.getId())) {
            return;
          }
          checkAskerPermissionForSession(session, userId, roles);
        });
  }

  private static boolean isOwnedBy(Session session, String userId) {
    return session.getUser() != null
        && session.getUser().getUserId() != null
        && session.getUser().getUserId().equals(userId);
  }

  private void checkIfUserAndNotOwnerOfSession(Session session, String userId, Set<String> roles) {
    if (roles.contains(UserRole.USER.getValue()) && !session.getUser().getUserId().equals(userId)) {
      throw new ForbiddenException(
          String.format("User %s has no permission to access session %s", userId, session.getId()),
          LogService::logForbidden);
    }
  }

  private void checkIfConsultantAndNotAssignedToSessionOrAgency(
      Session session, String userId, Set<String> roles) {
    if (roles.contains(UserRole.CONSULTANT.getValue())) {
      var consultant = loadConsultantOrThrow(userId);
      checkPermissionForConsultantSession(session, consultant);
    }
  }

  /** Whether {@code consultant} advises, supervises or may take on {@code session}. */
  public boolean isConsultantPermittedToSession(Consultant consultant, Session session) {
    try {
      checkConsultantAssignment(consultant, session);
    } catch (ForbiddenException e) {
      log.info(e.getMessage());
      return false;
    }
    return true;
  }

  private void checkConsultantAssignment(Consultant consultant, Session session) {
    membersOnlyChatAccess.requireAccess(session, consultant);
    if (session.getStatus() == SessionStatus.REJECTED) {
      if (rejectionReadAccess.canRead(session, consultant)) return;
      throw new ForbiddenException("No current access to rejected enquiry");
    }
    if (session.isAdvisedBy(consultant)
        || isSupervisor(consultant, session)
        || isAllowedToAdvise(consultant, session)
        || isMemberOfGroupChat(consultant, session)
        || isAllowedToAdviseByTopic(consultant, session)
        || isAnonymousEnquiryAndAllowedToAdviseConsultingType(consultant, session)) {
      return;
    }
    throw new ForbiddenException(
        String.format(
            "No permission for session %s by consultant %s", session.getId(), consultant.getId()));
  }

  private boolean isSupervisor(Consultant consultant, Session session) {
    return sessionSupervisorRepository
        .findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            session.getId(), consultant.getId())
        .isPresent();
  }

  /**
   * A member of the group chat of this session. A members-only chat's session is no team session,
   * so membership is what opens it to a colleague who is not its creator; {@link
   * MembersOnlyChatAccess} has already refused everyone who is not a member.
   */
  private boolean isMemberOfGroupChat(Consultant consultant, Session session) {
    return session.getId() != null
        && groupChatParticipantRepository.existsByChatIdAndConsultantId(
            session.getId(), consultant.getId());
  }

  private boolean isAllowedToAdvise(Consultant consultant, Session session) {
    return isTeamSessionOrNew(session)
        && session.getAgencyId() != null
        && consultant.isInAgency(session.getAgencyId());
  }

  /**
   * Topic-based external-inbound enquiries are routed by topic rather than agency, so a consultant
   * with the session's main topic may advise it even without sharing the (fallback) agency.
   */
  private boolean isAllowedToAdviseByTopic(Consultant consultant, Session session) {
    return isTeamSessionOrNew(session)
        && isAnonymousStyleRegistration(session)
        && nonNull(session.getMainTopicId())
        && consultantTopicRepository
            .findTopicIdsByConsultantId(consultant.getId())
            .contains(session.getMainTopicId());
  }

  private boolean isAnonymousEnquiryAndAllowedToAdviseConsultingType(
      Consultant consultant, Session session) {
    if (session.getStatus() != SessionStatus.NEW
        || session.getRegistrationType() != RegistrationType.ANONYMOUS) {
      return false;
    }
    var agencyIdsOfConsultant =
        consultant.getConsultantAgencies().stream()
            .map(ConsultantAgency::getAgencyId)
            .collect(Collectors.toList());
    var consultingTypes =
        agencyService.getAgencies(agencyIdsOfConsultant).stream()
            .map(AgencyDTO::getConsultingType)
            .collect(Collectors.toSet());
    return consultingTypes.contains(session.getConsultingTypeId());
  }

  /**
   * Returns a {@link ConsultantSessionDTO} for a specific session.
   *
   * @param sessionId the session ID to fetch
   * @param consultant the calling consultant
   * @return {@link ConsultantSessionDTO} entity for the specific session
   */
  @Transactional(readOnly = true)
  public ConsultantSessionDTO fetchSessionForConsultant(
      @NonNull Long sessionId, @NonNull Consultant consultant) {

    var visible = getSession(sessionId);
    if (visible.isEmpty()) {
      // A participant admitted from another Traeger: participation alone opens the case.
      var admitted = participantSessionAcrossTenants(sessionId, consultant);
      if (admitted.isPresent()) {
        return TenantContext.supplyAcrossTenants(
            () -> toConsultantSessionDTO(admitted.get(), consultant));
      }
      throw new NotFoundException("Session with id %s not found.", sessionId);
    }
    var session = visible.get();

    checkPermissionForConsultantSession(session, consultant);
    return toConsultantSessionDTO(session, consultant);
  }

  private boolean isTeamSessionOrNew(Session session) {
    return session.isTeamSession() || SessionStatus.NEW == session.getStatus();
  }

  private Consultant loadConsultantOrThrow(String userId) {
    return consultantService.getConsultant(userId).orElseThrow(newBadRequestException(userId));
  }

  private Supplier<BadRequestException> newBadRequestException(String userId) {
    return () ->
        new BadRequestException(String.format("Consultant with id %s does not exist", userId));
  }

  private ConsultantSessionDTO toConsultantSessionDTO(Session session, Consultant requester) {

    var consultantSessionDTO =
        new ConsultantSessionDTO()
            .isTeamSession(session.isTeamSession())
            .caseSharingModel(
                session.getCaseSharingModel() == null ? null : session.getCaseSharingModel().name())
            .supervision(supervisionMarkerService.buildFor(session, requester))
            .agencyId(session.getAgencyId())
            .consultingType(session.getConsultingTypeId())
            .id(session.getId())
            .status(session.getStatus().getValue())
            .askerId(session.getUser().getUserId())
            .askerMatrixUserId(session.getUser().getMatrixUserId())
            .askerUserName(session.getUser().getUsername())
            .matrixRoomId(session.getMatrixRoomId())
            .postcode(session.getPostcode())
            .consultantId(nonNull(session.getConsultant()) ? session.getConsultant().getId() : null)
            .consultantMatrixUserId(
                nonNull(session.getConsultant()) ? session.getConsultant().getMatrixUserId() : null)
            .age(session.getUserAge())
            .gender(session.getUserGender())
            .counsellingRelation(session.getCounsellingRelation())
            .referer(session.getReferer());

    if (topicsFeatureEnabled) {
      consultantSessionDTO
          .mainTopic(new SessionTopicDTO().id(session.getMainTopicId()))
          .topics(
              session.getSessionTopics().stream()
                  .map(topic -> new SessionTopicDTO().id(topic.getTopicId()))
                  .collect(Collectors.toList()));
      sessionTopicEnrichmentService.enrichSessionWithMainTopicData(consultantSessionDTO);
      sessionTopicEnrichmentService.enrichSessionWithTopicsData(consultantSessionDTO);
    } else {
      consultantSessionDTO.topics(null);
    }

    return consultantSessionDTO;
  }

  private void checkPermissionForConsultantSession(Session session, Consultant consultant) {
    membersOnlyChatAccess.requireAccess(session, consultant);
    if (session.getStatus() == SessionStatus.REJECTED) {
      checkConsultantAssignment(consultant, session);
      return;
    }
    if (!session.isAdvisedBy(consultant)
        && !isSupervisor(consultant, session)
        && !(session.isTeamSession() && consultant.isInAgency(session.getAgencyId()))
        && !isMemberOfGroupChat(consultant, session)
        && !isAllowedToAdviseByTopic(consultant, session)) {
      throw new ForbiddenException(
          String.format(
              "No permission for session %s by consultant %s",
              session.getId(), consultant.getId()));
    }
  }

  /**
   * Retrieves all archived sessions of given {@link Consultant}.
   *
   * @param consultant the consultant
   * @return the related {@link ConsultantSessionResponseDTO}s
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getArchivedSessionsForConsultant(
      Consultant consultant) {
    final List<Session> sessions =
        withoutExcluded(retrieveArchivedSessions(consultant), consultant);

    var guests =
        sessions.stream()
            .filter(LiveChatRetention::isLiveChat)
            .map(Session::getUser)
            .filter(java.util.Objects::nonNull)
            .map(de.caritas.cob.userservice.api.model.User::getUserId)
            .collect(Collectors.toSet());
    var keptAccounts =
        new java.util.HashSet<>(liveChatAccountClaims.accountsTheCleanUpKeeps(guests));
    // #2856: a guest with a chat archived before the clean-up of archived chats is kept whole.
    keptAccounts.addAll(archivedBeforeCleanupStart.guestsKept(guests));
    return sessions.stream()
        .map(session -> toArchivedSessionDto(session, keptAccounts))
        .collect(Collectors.toList());
  }

  /**
   * A Live Chat in the archive tells by when its clean-up removes it. A guest who kept their
   * account (conversion), or who has a chat archived before the clean-up of archived chats was
   * deployed (#2856), is not removed, so their chats get no date.
   */
  private ConsultantSessionResponseDTO toArchivedSessionDto(
      Session session, java.util.Set<String> keptAccounts) {
    var dto = new SessionMapper().toConsultantSessionDto(session);
    var kept = session.getUser() != null && keptAccounts.contains(session.getUser().getUserId());
    if (dto.getSession() != null && !kept) {
      LiveChatRetention.deletionDateOf(session, liveChatDeletionPeriodMinutes)
          .ifPresent(due -> dto.getSession().setLiveChatDeletionDate(toIsoTime(due)));
    }
    return dto;
  }

  /**
   * The consultant's archive: what they archived, and every live chat that ended, which goes there
   * by itself until its clean-up deletes it (Staging demo, Dec 2026). Live Chats accepted from
   * another Träger's queue keep the guest's tenant, so they are added across tenants as in the
   * active list (#774).
   */
  private List<Session> retrieveArchivedSessions(Consultant consultant) {
    var archiveStates = List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE);
    var ownTenant =
        this.sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, archiveStates);
    var all = new ArrayList<>(ownTenant);
    if (!TenantContext.isTechnicalOrSuperAdminContext()) {
      var known = ownTenant.stream().map(Session::getId).collect(Collectors.toSet());
      List<Session> otherTenants =
          TenantContext.supplyAcrossTenants(
              () ->
                  this.sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
                      consultant, archiveStates));
      otherTenants.stream()
          .filter(session -> session.getRegistrationType() == RegistrationType.ANONYMOUS)
          .filter(session -> session.isAdvisedBy(consultant.getId()))
          .filter(session -> known.add(session.getId()))
          .forEach(all::add);
    }
    return all.stream()
        .filter(
            session ->
                session.getStatus() == SessionStatus.IN_ARCHIVE
                    || LiveChatRetention.isEndedLiveChat(session))
        .sorted(
            Comparator.comparing(
                Session::getUpdateDate, Comparator.nullsLast(Comparator.reverseOrder())))
        .toList();
  }

  /**
   * Retrieves all archived team sessions of given {@link Consultant}.
   *
   * @param consultant the consultant
   * @return the related {@link ConsultantSessionResponseDTO}s
   */
  @Transactional(readOnly = true)
  public List<ConsultantSessionResponseDTO> getArchivedTeamSessionsForConsultant(
      Consultant consultant) {
    final List<Session> sessions = retrieveArchivedTeamSessionsForConsultant(consultant);
    return mapSessionsToConsultantSessionDto(sessions);
  }

  private List<Session> retrieveArchivedTeamSessionsForConsultant(Consultant consultant) {
    Set<ConsultantAgency> consultantAgencies = consultant.getConsultantAgencies();
    if (isNotEmpty(consultantAgencies)) {
      List<Long> consultantAgencyIds =
          consultantAgencies.stream()
              .map(ConsultantAgency::getAgencyId)
              .collect(Collectors.toList());
      return this.sessionRepository
          .findByAgencyIdInAndConsultantNotAndStatusAndTeamSessionIsTrueOrderByUpdateDateDesc(
              consultantAgencyIds, consultant, SessionStatus.IN_ARCHIVE);
    }
    return emptyList();
  }

  private List<ConsultantSessionResponseDTO> mapSessionsToConsultantSessionDto(
      List<Session> sessions) {
    if (nonNull(sessions)) {
      return sessions.stream()
          .map(session -> new SessionMapper().toConsultantSessionDto(session))
          .collect(Collectors.toList());
    }
    return emptyList();
  }

  /**
   * Find one session by assigned consultant and user.
   *
   * @param consultant the consultant
   * @param user the user
   * @param consultingTypeId the id of the consulting type
   * @return an {@link Optional} of the result
   */
  public Optional<Session> findSessionByConsultantAndUserAndConsultingType(
      Consultant consultant, User user, Integer consultingTypeId) {
    if (nonNull(consultant) && nonNull(user)) {
      // ORISO-Frontend#2252: never an appointment conversation, and never "more than one row".
      return sessionRepository.findOneToOneSessions(consultant, user, consultingTypeId).stream()
          .findFirst();
    }
    return Optional.empty();
  }

  public List<Session> findSessionsByUser(User user) {
    if (nonNull(user)) {
      return sessionRepository.findByUserWithSessionData(user);
    }
    return emptyList();
  }
}
