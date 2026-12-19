package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantTopic;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionTopic;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;

/**
 * One counsellor's department and team-read checks for one operation. Scope is the union of
 * agency/topic pairs. No assigned topics means no matches. Matrix is queried once, lazily, and
 * membership is never carried over to a later request.
 */
@RequiredArgsConstructor
final class CaseHandoverScope {
  private final Consultant requester;
  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final MatrixRoomMembershipLookup matrixRoomMembershipLookup;
  private Set<String> joinedRooms;

  Consultant requester() {
    return requester;
  }

  boolean inDepartment(Session session) {
    if (session.getAgencyId() == null || !agencyIds().contains(session.getAgencyId())) {
      return false;
    }
    return !Collections.disjoint(sessionTopicIds(session), topicIds(session.getAgencyId()));
  }

  /** #1264: topics held at that centre, plus legacy rows without a centre (every centre). */
  Set<Long> topicIds(Long agencyId) {
    Set<ConsultantTopic> topics = requester.getConsultantTopics();
    if (topics == null) {
      return Set.of();
    }
    return topics.stream()
        .filter(topic -> topic.getAgencyId() == null || topic.getAgencyId().equals(agencyId))
        .map(ConsultantTopic::getTopicId)
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
  }

  /**
   * The topics that place a session in a department: its main topic plus every topic assigned to
   * it, so a session tagged with several topics is reachable from each corresponding department.
   */
  static Set<Long> sessionTopicIds(Session session) {
    Set<Long> topicIds = new HashSet<>();
    if (session.getMainTopicId() != null) {
      topicIds.add(session.getMainTopicId());
    }
    List<SessionTopic> sessionTopics = session.getSessionTopics();
    if (sessionTopics != null) {
      sessionTopics.stream()
          .filter(Objects::nonNull)
          .map(SessionTopic::getTopicId)
          .filter(Objects::nonNull)
          .forEach(topicIds::add);
    }
    return topicIds;
  }

  Set<Long> agencyIds() {
    Set<ConsultantAgency> loadedAgencies = requester.getConsultantAgencies();
    if (loadedAgencies != null && !loadedAgencies.isEmpty()) {
      return loadedAgencies.stream().map(ConsultantAgency::getAgencyId).collect(Collectors.toSet());
    }
    return consultantAgencyRepository
        .findByConsultantIdAndDeleteDateIsNull(requester.getId())
        .stream()
        .map(ConsultantAgency::getAgencyId)
        .collect(Collectors.toSet());
  }

  /**
   * Department eligibility is checked before. The team reader needs an accepted Teamberatung 1:1
   * case: the case keeps the model it was created under, so a later switch of the centre neither
   * opens a case handover case to colleagues nor closes a team case (FE#2494 *4, 2026-11-25).
   */
  static boolean eligibleForTeamRead(Session session) {
    return session.isTeamCounsellingCase()
        && session.getConsultant() != null
        && session.getStatus() == Session.SessionStatus.IN_PROGRESS
        && session.getMatrixRoomId() != null;
  }

  static Set<String> joinedRoomsFor(String matrixUserId, MatrixRoomMembershipLookup lookup) {
    return matrixUserId == null || matrixUserId.isBlank()
        ? Set.of()
        : lookup.findJoinedRoomsForMatrixUser(matrixUserId).map(Set::copyOf).orElse(Set.of());
  }

  boolean isTeamReader(Session session) {
    if (!eligibleForTeamRead(session)) return false;
    if (joinedRooms == null) {
      joinedRooms = joinedRoomsFor(requester.getMatrixUserId(), matrixRoomMembershipLookup);
    }
    return joinedRooms.contains(session.getMatrixRoomId());
  }
}
