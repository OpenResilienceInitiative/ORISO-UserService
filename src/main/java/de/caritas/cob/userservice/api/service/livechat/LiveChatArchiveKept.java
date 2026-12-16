package de.caritas.cob.userservice.api.service.livechat;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * A guest chat that was in the archive when the clean-up of archived chats was deployed
 * (ORISO-Frontend#2856). Written once by that migration; a restore removes it.
 */
@Entity
@Table(name = "live_chat_archive_kept")
@Getter
@NoArgsConstructor
public class LiveChatArchiveKept {
  @Id
  @Column(name = "session_id")
  private Long sessionId;

  @Column(name = "user_id", length = 36, nullable = false)
  private String userId;

  public LiveChatArchiveKept(Long sessionId, String userId) {
    this.sessionId = sessionId;
    this.userId = userId;
  }
}
