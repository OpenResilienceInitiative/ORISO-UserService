package de.caritas.cob.userservice.api.service.sessionlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2730: who finds a deleted circle in the archive. */
@ExtendWith(MockitoExtension.class)
class ArchivedCirclesTest {

  private static final String CIRCLE_ROOM = "!circle";

  @Mock ChatRepository chatRepository;
  @Mock ChatListService chatListService;
  @Mock ConsultantChatEnricher chatEnricher;
  @InjectMocks ArchivedCircles archivedCircles;

  private final Consultant consultant = new Consultant();

  @BeforeEach
  void setUp() {
    lenient().when(chatEnricher.enrichPage(any(), any())).thenAnswer(call -> call.getArgument(0));
    lenient()
        .when(chatRepository.findDeletionPendingRoomIds(any()))
        .thenAnswer(
            call ->
                call.<Set<String>>getArgument(0).contains(CIRCLE_ROOM)
                    ? Set.of(CIRCLE_ROOM)
                    : Set.of());
  }

  @Test
  void aMemberWithoutASessionRowFindsTheCircle() {
    var circle = circle(CIRCLE_ROOM);
    var counselling = session("!case");
    when(chatListService.getDeletedCirclesForConsultant(consultant)).thenReturn(List.of(circle));

    assertThat(archivedCircles.addTo(List.of(counselling), consultant))
        .containsExactly(circle, counselling);
  }

  @Test
  void theOwnerSeesTheCircleOnce() {
    var row = session(CIRCLE_ROOM);
    var circle = circle(CIRCLE_ROOM);
    when(chatListService.getDeletedCirclesForConsultant(consultant)).thenReturn(List.of(circle));

    var result = archivedCircles.addTo(List.of(row), consultant);

    assertThat(result).containsExactly(row);
    assertThat(row.getChat()).isSameAs(circle.getChat());
  }

  @Test
  void aCounsellorOutsideTheCircleDoesNotSeeItsTechnicalSession() {
    when(chatListService.getDeletedCirclesForConsultant(consultant)).thenReturn(List.of());

    assertThat(archivedCircles.addTo(List.of(session(CIRCLE_ROOM)), consultant)).isEmpty();
  }

  @Test
  void aCounsellingWithoutAMatrixRoomStaysInTheArchive() {
    var withoutRoom = session(null);
    when(chatListService.getDeletedCirclesForConsultant(consultant)).thenReturn(List.of());

    assertThat(archivedCircles.addTo(List.of(withoutRoom), consultant))
        .containsExactly(withoutRoom);
  }

  @Test
  void theTeamArchiveLeavesDeletedCirclesOut() {
    var counselling = session("!case");

    assertThat(archivedCircles.removeFrom(List.of(session(CIRCLE_ROOM), counselling)))
        .containsExactly(counselling);
  }

  private static ConsultantSessionResponseDTO session(String room) {
    return new ConsultantSessionResponseDTO().session(new SessionDTO().matrixRoomId(room));
  }

  private static ConsultantSessionResponseDTO circle(String room) {
    var chat = new UserChatDTO();
    chat.setMatrixRoomId(room);
    return new ConsultantSessionResponseDTO().chat(chat);
  }
}
