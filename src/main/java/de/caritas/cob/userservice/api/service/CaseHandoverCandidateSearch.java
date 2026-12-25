package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.OUTCOME_NOT_REQUESTED;
import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.effectiveAccessType;
import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.hasGrantedAccess;
import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.isExpiredCoAccess;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CaseHandoverListStatusDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionUserDTO;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.HandoverCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository.CandidateStatusRequest;
import de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.chat.CrossTraegerNames;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;

/**
 * Selects and materializes an authorized page in the caller's repeatable read. Nothing returned
 * here needs a managed entity or a lazy association when display names are added later.
 */
@RequiredArgsConstructor
final class CaseHandoverCandidateSearch {
  private static final int CANDIDATE_TOPIC_BATCH_SIZE = 500;

  private final SessionRepository sessionRepository;
  private final CaseHandoverRequestRepository caseHandoverRequestRepository;
  private final MembersOnlyChatAccess membersOnlyChatAccess;
  private final CrossTraegerNames crossTraegerNames;
  private final UsernameTranscoder usernameTranscoder = new UsernameTranscoder();
  private final SessionMapper sessionMapper = new SessionMapper();

  // Copy the projection while the snapshot is open. No entity is needed to check expiry later.
  private record RequestStatus(Status status, AccessType type, LocalDateTime expiresAt) {
    static RequestStatus from(CandidateStatusRequest request) {
      return new RequestStatus(
          request.getStatus(),
          effectiveAccessType(request.getAccessType(), request.getReasonCode()),
          request.getExpiresAt());
    }
  }

  record Selection(
      ConsultantSessionListResponseDTO page,
      String matrixUserId,
      Map<Long, String> teamRooms,
      Map<Long, RequestStatus> requests) {
    ConsultantSessionListResponseDTO finish(
        MatrixRoomMembershipLookup lookup,
        Consumer<List<ConsultantSessionResponseDTO>> addAgencyNames,
        Clock clock) {
      Set<String> joined =
          teamRooms.isEmpty() ? Set.of() : CaseHandoverScope.joinedRoomsFor(matrixUserId, lookup);
      addAgencyNames.accept(page.getSessions());
      // A time-limited grant can expire while either remote call is in flight.
      var now = LocalDateTime.now(clock);
      for (var row : page.getSessions()) {
        var id = row.getSession().getId();
        var room = teamRooms.get(id);
        row.caseHandoverStatus(
            room != null && joined.contains(room)
                ? teamReaderCandidateStatus()
                : candidateStatus(requests.get(id), now));
      }
      return page;
    }
  }

  Selection select(CaseHandoverScope scope, String query, int offset, int count, boolean archived) {
    Consultant requester = scope.requester();
    Map<Long, Set<Long>> topicsByAgency = new HashMap<>();
    Set<Long> allTopics = new HashSet<>();
    for (Long agencyId : scope.agencyIds()) {
      Set<Long> topics = scope.topicIds(agencyId);
      if (!topics.isEmpty()) {
        topicsByAgency.put(agencyId, topics);
        allTopics.addAll(topics);
      }
    }
    int safeOffset = Math.max(0, offset);
    int safeCount = Math.max(1, Math.min(count, 200));

    if (topicsByAgency.isEmpty()) {
      return new Selection(emptyCandidateResponse(safeOffset), null, Map.of(), Map.of());
    }

    List<SessionStatus> statuses =
        archived
            ? List.of(SessionStatus.IN_ARCHIVE)
            : List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE);
    String normalizedQuery = normalizeSearchText(query);
    List<HandoverCandidate> candidates =
        sessionRepository.findHandoverCandidates(
            new ArrayList<>(topicsByAgency.keySet()),
            requester,
            statuses,
            allTopics,
            !normalizedQuery.isBlank());

    var membersOnlyCases = membersOnlyChatAccess.membersOnlySessionIds(candidates);
    Set<Long> topicMatches = candidateIdsInTopicScope(candidates, topicsByAgency, membersOnlyCases);
    List<Long> pageIds = new ArrayList<>();
    int total = 0;
    for (HandoverCandidate candidate : candidates) {
      if (!topicMatches.contains(candidate.getId())
          || !matchesCandidateQuery(candidate, normalizedQuery)) {
        continue;
      }
      if (total >= safeOffset && pageIds.size() < safeCount) {
        pageIds.add(candidate.getId());
      }
      total++;
    }
    List<Session> pageSessions = loadCandidatePage(pageIds);
    List<Long> authorizedPageIds = pageSessions.stream().map(Session::getId).toList();
    Map<Long, RequestStatus> requestsBySession =
        authorizedPageIds.isEmpty()
            ? Map.of()
            : caseHandoverRequestRepository
                .findLatestCandidateStatusRequests(authorizedPageIds, requester.getId())
                .stream()
                .collect(
                    Collectors.toUnmodifiableMap(
                        CandidateStatusRequest::getSessionId, RequestStatus::from));
    var teamRooms = new HashMap<Long, String>();
    var page = new ArrayList<ConsultantSessionResponseDTO>(pageSessions.size());
    var realNameShown = crossTraegerNames.shownFor(pageSessions);
    for (var candidate : pageSessions) {
      if (CaseHandoverScope.eligibleForTeamRead(candidate)) {
        teamRooms.put(candidate.getId(), candidate.getMatrixRoomId());
      }
      page.add(toCandidateDto(candidate, realNameShown.test(candidate)));
    }
    var result =
        new ConsultantSessionListResponseDTO()
            .sessions(page)
            .offset(safeOffset)
            .count(page.size())
            .total(total);
    return new Selection(
        result, requester.getMatrixUserId(), Map.copyOf(teamRooms), requestsBySession);
  }

  /** FE#2494 *4: a colleague's team case opens for reading straight from the search. */
  private static CaseHandoverListStatusDTO teamReaderCandidateStatus() {
    return new CaseHandoverListStatusDTO()
        .status(Status.GRANTED.name())
        .canViewContent(true)
        .hasRequest(false);
  }

  private static CaseHandoverListStatusDTO candidateStatus(
      RequestStatus request, LocalDateTime now) {
    if (request == null) {
      return new CaseHandoverListStatusDTO()
          .status(OUTCOME_NOT_REQUESTED)
          .canViewContent(false)
          .hasRequest(false);
    }
    Status status = request.status();
    AccessType accessType = request.type();
    boolean expired = isExpiredCoAccess(status, accessType, request.expiresAt(), now);
    // The candidate page excludes cases the requester already owns.
    boolean canView = hasGrantedAccess(status) && accessType == AccessType.CO_ACCESS && !expired;
    return new CaseHandoverListStatusDTO()
        .status(expired ? Status.EXPIRED.name() : status.name())
        .canViewContent(canView)
        .hasRequest(true);
  }

  private List<Session> loadCandidatePage(List<Long> pageIds) {
    if (pageIds.isEmpty()) {
      return List.of();
    }
    Map<Long, Session> byId =
        sessionRepository.findListDetailsByIds(pageIds).stream()
            .collect(Collectors.toMap(Session::getId, Function.identity()));
    return pageIds.stream().map(byId::get).filter(Objects::nonNull).toList();
  }

  private Set<Long> candidateIdsInTopicScope(
      List<HandoverCandidate> candidates,
      Map<Long, Set<Long>> topicsByAgency,
      Set<Long> membersOnlyCases) {
    Set<Long> matches = new HashSet<>();
    Map<Long, List<Long>> secondaryTopicCandidates = new HashMap<>();
    for (HandoverCandidate candidate : candidates) {
      Long agencyId = candidate.getAgencyId();
      Long sessionId = candidate.getId();
      // The projection uses a union. Only the topics of this centre can qualify this case.
      Set<Long> topics = topicsByAgency.get(agencyId);
      if (agencyId == null || topics == null || membersOnlyCases.contains(sessionId)) {
        continue;
      }
      if (topics.contains(candidate.getMainTopicId())) {
        matches.add(sessionId);
      } else {
        secondaryTopicCandidates.computeIfAbsent(agencyId, id -> new ArrayList<>()).add(sessionId);
      }
    }
    secondaryTopicCandidates.forEach(
        (agencyId, sessionIds) -> {
          for (var batch : Lists.partition(sessionIds, CANDIDATE_TOPIC_BATCH_SIZE)) {
            matches.addAll(
                sessionRepository.findSessionIdsWithAnyAdditionalTopic(
                    batch, topicsByAgency.get(agencyId)));
          }
        });
    return matches;
  }

  private ConsultantSessionListResponseDTO emptyCandidateResponse(int offset) {
    return new ConsultantSessionListResponseDTO()
        .sessions(List.of())
        .offset(offset)
        .count(0)
        .total(0);
  }

  private boolean matchesCandidateQuery(HandoverCandidate session, String normalizedQuery) {
    if (normalizedQuery.isBlank()) {
      return true;
    }

    // A name the row does not show must not be found by searching for it either.
    var realNameShown = crossTraegerNames.inCallerScope(session.getConsultantTenantId());
    // Decoding an encoded username allocates a Base32 buffer. Stop at the first match,
    // including the visible internal name, before decoding an unrelated asker's username.
    if (contains(String.valueOf(session.getId()), normalizedQuery)
        || contains(session.getAgencyId(), normalizedQuery)
        || contains(session.getPostcode(), normalizedQuery)
        || contains(session.getMainTopicId(), normalizedQuery)) {
      return true;
    }
    if (realNameShown
        && (contains(session.getConsultantFirstName(), normalizedQuery)
            || contains(session.getConsultantLastName(), normalizedQuery))) {
      return true;
    }
    String internalName =
        realNameShown
            ? session.getConsultantInternalDisplayNameOrRealName()
            : session.getConsultantInternalDisplayName();
    return contains(decodeUsername(internalName), normalizedQuery)
        || contains(decodeUsername(session.getConsultantDisplayName()), normalizedQuery)
        || (realNameShown && matchesUsername(session.getConsultantUsername(), normalizedQuery))
        || matchesUsername(session.getAskerUsername(), normalizedQuery);
  }

  private boolean matchesUsername(String username, String query) {
    return contains(username, query) || contains(decodeUsername(username), query);
  }

  private boolean contains(Object value, String query) {
    return value != null && normalizeSearchText(value.toString()).contains(query);
  }

  private String normalizeSearchText(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }

  /**
   * {@code realNameShown}: false for a counsellor of another Träger (a Live Chat accepted from
   * there, #774, or a counsellor who moved, #1419). The row then keeps the display and internal
   * name, but no real name and no username, and the internal name has no real-name fallback.
   */
  private ConsultantSessionResponseDTO toCandidateDto(Session session, boolean realNameShown) {
    ConsultantSessionResponseDTO dto =
        new ConsultantSessionResponseDTO().session(sessionMapper.convertToSessionDTO(session));
    if (session.getAgencyId() != null) {
      // id + name only: candidates are metadata, not the full agency record
      dto.agency(new AgencyDTO().id(session.getAgencyId()));
    }

    User user = session.getUser();
    if (user != null) {
      SessionUserDTO userDto = new SessionUserDTO();
      userDto.setId(user.getUserId());
      userDto.setAvatarId(user.getAvatarId());
      userDto.setUsername(decodeUsername(user.getUsername()));
      userDto.setDeleted(user.getDeleteDate() != null);
      dto.user(userDto);
    }

    Consultant consultant = session.getConsultant();
    if (consultant != null) {
      dto.consultant(
          new SessionConsultantForConsultantDTO()
              .id(consultant.getId())
              .firstName(realNameShown ? consultant.getFirstName() : null)
              .lastName(realNameShown ? consultant.getLastName() : null)
              .username(realNameShown ? decodeUsername(consultant.getUsername()) : null)
              // #1725: public profile name; colleagues read internalName (#996)
              .displayName(decodeUsername(consultant.getDisplayName()))
              .internalName(
                  decodeUsername(
                      realNameShown
                          ? consultant.getInternalDisplayNameOrRealName()
                          : consultant.getInternalDisplayName()))
              .avatarKind(
                  consultant.getAvatarKind() == null ? null : consultant.getAvatarKind().name())
              .avatarId(consultant.getAvatarId()));
    }

    return dto;
  }

  private String decodeUsername(String username) {
    return username == null ? null : usernameTranscoder.decodeUsername(username);
  }
}
