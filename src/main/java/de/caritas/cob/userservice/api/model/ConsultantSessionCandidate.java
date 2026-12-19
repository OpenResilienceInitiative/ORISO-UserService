package de.caritas.cob.userservice.api.model;

import java.time.LocalDateTime;
import lombok.Value;

/** Only the fields used for visibility, room matching and ordering before pagination. */
@Value
public class ConsultantSessionCandidate implements SessionRoom {
  Long id;
  String matrixRoomId;
  ConversationType conversationType;
  boolean teamSession;
  LocalDateTime enquiryMessageDate;
  LocalDateTime createDate;
  String consultantId;
  Session.SessionStatus status;

  public boolean isInProgress() {
    return status == Session.SessionStatus.IN_PROGRESS;
  }
}
