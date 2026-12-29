package de.caritas.cob.userservice.api.service.archive;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.TeamDiscussion;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionParticipantRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The rooms beside a case, of its supervisions and team discussions, when a person deletes the case
 * and waits for the answer. Matrix must not decide about that deletion: a room it never purges
 * would keep the chat for good (review of ORISO-UserService#2025).
 */
@Component
@RequiredArgsConstructor
class CaseSideRooms {

  private final SessionSupervisorRepository supervisions;
  private final TeamDiscussionRepository discussions;
  private final TeamDiscussionParticipantRepository participants;
  private final TeamDiscussionRoomCleanupService roomCleanup;

  /**
   * Deletes the rows with the caller's transaction and purges their rooms once it has committed. A
   * room that cannot be purged then keeps its cleanup task, which the nightly run tries again.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void deleteWith(Session session) {
    var sessionId = session.getId();
    var caseDiscussions = discussions.findAllBySessionIdOrderByIdDesc(sessionId);
    Stream.concat(
            supervisions.findBySessionId(sessionId).stream()
                .map(SessionSupervisor::getMatrixRoomId),
            caseDiscussions.stream().map(TeamDiscussion::getMatrixRoomId))
        // Rows older than ADR-008 name the client room, which outlives this deletion.
        .filter(roomId -> isNotBlank(roomId) && !roomId.equals(session.getMatrixRoomId()))
        .distinct()
        .toList()
        .forEach(roomId -> roomCleanup.purgeAfterCommit(sessionId, roomId));
    supervisions.deleteAllBySessionId(sessionId);
    caseDiscussions.forEach(
        discussion -> {
          participants.deleteByTeamDiscussionId(discussion.getId());
          discussions.deleteById(discussion.getId());
        });
  }
}
