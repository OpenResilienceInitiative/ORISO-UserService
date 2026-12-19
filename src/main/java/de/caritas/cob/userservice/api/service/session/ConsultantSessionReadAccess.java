package de.caritas.cob.userservice.api.service.session;

import static com.google.common.base.Suppliers.memoize;
import static de.caritas.cob.userservice.api.helper.BatchLookup.inBatches;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.REJECTED;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.enquiry.EnquiryRejectionPendingReadAccess;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Permissions for opening sessions by id or room. A list can offer a new enquiry for acceptance.
 * Viewing case details requires an existing grant or team access.
 */
@Service
@RequiredArgsConstructor
class ConsultantSessionReadAccess {
  private final MembersOnlyChatAccess membersOnly;
  private final GroupChatParticipantRepository participants;
  private final SessionSupervisorRepository supervisors;
  private final ConsultantTopicRepository topics;
  private final AgencyService agencies;
  private final EnquiryRejectionPendingReadAccess rejections;

  List<Session> visibleTo(Consultant viewer, List<Session> sessions) {
    if (sessions.isEmpty()) return List.of();
    var restricted = membersOnly.membersOnlySessionIds(sessions);
    var grants = new Grants(viewer, sessions);
    return sessions.stream()
        .filter(row -> !restricted.contains(row.getId()) || grants.memberOf(row))
        .filter(row -> grants.permits(row, Read.LIST))
        .toList();
  }

  /** The cross-tenant id fallback never expands to an agency, team or supervision grant. */
  List<Session> directlyAssignedOrMember(Consultant viewer, List<Session> sessions) {
    var restricted = membersOnly.membersOnlySessionIds(sessions);
    var admitted =
        inBatches(
                restricted.stream(), ids -> participants.findMemberSessionIds(viewer.getId(), ids))
            .collect(Collectors.toSet());
    return sessions.stream()
        .filter(
            row ->
                restricted.contains(row.getId())
                    ? admitted.contains(row.getId())
                    : row.isAdvisedBy(viewer))
        .toList();
  }

  boolean permits(Consultant viewer, Session session) {
    try {
      membersOnly.requireAccess(session, viewer);
      return new Grants(viewer, List.of(session)).permits(session, Read.LIST);
    } catch (ForbiddenException denied) {
      return false;
    }
  }

  void requireDetails(Consultant viewer, Session session) {
    membersOnly.requireAccess(session, viewer);
    if (!new Grants(viewer, List.of(session)).permits(session, Read.DETAILS)) {
      throw new ForbiddenException("No current access to this session");
    }
  }

  private enum Read {
    LIST,
    DETAILS
  }

  /** These lookups live for a single call. Do not retain permissions between requests. */
  private final class Grants {
    private final Consultant viewer;
    private final Supplier<Set<Long>> memberships;
    private final Supplier<Set<Long>> supervisions;
    private final Supplier<Set<Long>> topicIds;
    private final Supplier<Set<Integer>> consultingTypes;

    Grants(Consultant viewer, List<Session> sessions) {
      this.viewer = viewer;
      var id = viewer.getId();
      memberships =
          memoize(
              () ->
                  inBatches(
                          sessions.stream().map(Session::getId),
                          ids -> participants.findMemberSessionIds(id, ids))
                      .collect(Collectors.toSet()));
      supervisions =
          memoize(
              () ->
                  inBatches(
                          sessions.stream().map(Session::getId),
                          ids -> supervisors.findSupervisedSessionIds(id, ids))
                      .collect(Collectors.toSet()));
      topicIds = memoize(() -> Set.copyOf(topics.findTopicIdsByConsultantId(id)));
      consultingTypes =
          memoize(
              () ->
                  inBatches(
                          viewer.getConsultantAgencies().stream()
                              .map(ConsultantAgency::getAgencyId),
                          agencies::getAgencies)
                      .map(AgencyDTO::getConsultingType)
                      .collect(Collectors.toSet()));
    }

    boolean memberOf(Session session) {
      return session.getId() != null && memberships.get().contains(session.getId());
    }

    boolean permits(Session session, Read read) {
      if (session.getStatus() == REJECTED) return rejections.canRead(session, viewer);
      if (session.isAdvisedBy(viewer)) return true;
      boolean newEnquiry = session.getStatus() == NEW;
      if ((session.isTeamSession() || read == Read.LIST && newEnquiry)
          && session.getAgencyId() != null
          && viewer.isInAgency(session.getAgencyId())) return true;
      if (supervisions.get().contains(session.getId()) || memberOf(session)) return true;
      if ((session.isTeamSession() || newEnquiry)
          && AnonymousSessionRegistration.matches(session)
          && session.getMainTopicId() != null
          && topicIds.get().contains(session.getMainTopicId())) return true;
      // Only a new anonymous queue item can be offered by consulting type alone.
      return read == Read.LIST
          && newEnquiry
          && session.getRegistrationType() == ANONYMOUS
          && consultingTypes.get().contains(session.getConsultingTypeId());
    }
  }
}
