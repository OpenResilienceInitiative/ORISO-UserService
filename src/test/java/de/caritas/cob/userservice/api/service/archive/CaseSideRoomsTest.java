package de.caritas.cob.userservice.api.service.archive;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.TeamDiscussion;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionParticipantRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CaseSideRoomsTest {

  @Mock SessionSupervisorRepository supervisions;
  @Mock TeamDiscussionRepository discussions;
  @Mock TeamDiscussionParticipantRepository participants;
  @Mock TeamDiscussionRoomCleanupService roomCleanup;
  @InjectMocks CaseSideRooms sideRooms;

  @Test
  void everySideRoomIsPurgedAfterTheCommit_theClientRoomIsNot() {
    var session = new Session();
    session.setId(7L);
    session.setMatrixRoomId("!client");
    when(supervisions.findBySessionId(7L))
        .thenReturn(
            List.of(
                supervision("!side"),
                supervision("!side"),
                supervision("!client"),
                supervision(null)));
    when(discussions.findAllBySessionIdOrderByIdDesc(7L))
        .thenReturn(List.of(discussion(2L, "!team-new"), discussion(1L, "!team-old")));

    sideRooms.deleteWith(session);

    verify(roomCleanup).purgeAfterCommit(7L, "!side");
    verify(roomCleanup).purgeAfterCommit(7L, "!team-new");
    verify(roomCleanup).purgeAfterCommit(7L, "!team-old");
    verifyNoMoreInteractions(roomCleanup);
    verify(supervisions).deleteAllBySessionId(7L);
    for (long id : List.of(1L, 2L)) {
      verify(participants).deleteByTeamDiscussionId(id);
      verify(discussions).deleteById(id);
    }
  }

  private static SessionSupervisor supervision(String roomId) {
    var supervision = new SessionSupervisor();
    supervision.setMatrixRoomId(roomId);
    return supervision;
  }

  private static TeamDiscussion discussion(Long id, String roomId) {
    var discussion = new TeamDiscussion();
    discussion.setId(id);
    discussion.setMatrixRoomId(roomId);
    return discussion;
  }
}
