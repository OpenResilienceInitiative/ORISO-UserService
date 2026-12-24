package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.toUtcTimestamp;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.matrix.MatrixRoomMembershipProvider;
import java.util.List;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Adds Matrix membership and database-backed metadata to consultant group-chat entries. */
@Service
@RequiredArgsConstructor
public class ConsultantChatEnricher {

  private final @NonNull MatrixRoomMembershipProvider matrixRoomMembershipProvider;
  private final @NonNull ConsultantDataFacade consultantDataFacade;

  /** Direct room and ID responses resolve names later, under the group response's chat scope. */
  List<ConsultantSessionResponseDTO> enrichPage(
      List<ConsultantSessionResponseDTO> chats, Consultant consultant) {
    updateRequiredConsultantChatValues(chats, consultant);
    consultantDataFacade.addConsultantDisplayNameToSessionList(chats);
    return chats;
  }

  public List<ConsultantSessionResponseDTO> updateRequiredConsultantChatValues(
      List<ConsultantSessionResponseDTO> consultantSessionResponseDTOs, Consultant consultant) {
    var joinedRoomIds =
        consultantSessionResponseDTOs.stream()
                .anyMatch(row -> row.getChat().getMatrixRoomId() != null)
            ? matrixRoomMembershipProvider.joinedRoomsForConsultant(consultant)
            : Set.<String>of();

    consultantSessionResponseDTOs.forEach(
        consultantSessionResponseDTO -> {
          var chat = consultantSessionResponseDTO.getChat();
          chat.setSubscribed(
              chat.getMatrixRoomId() != null && joinedRoomIds.contains(chat.getMatrixRoomId()));
          chat.setMessagesRead(true);
          if (chat.getStartDateWithTime() != null) {
            consultantSessionResponseDTO.setLatestMessage(
                toUtcTimestamp(chat.getStartDateWithTime()));
          }
        });

    return consultantSessionResponseDTOs;
  }
}
