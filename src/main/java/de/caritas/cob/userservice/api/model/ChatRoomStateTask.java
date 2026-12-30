package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * A Matrix room whose write access may not match its chat (ADR-049): written before a deletion
 * closes the room or an undo opens it, and gone with the transaction that commits the change.
 */
@Entity
@Table(name = "chat_room_state_task")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatRoomStateTask {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "matrix_room_id", nullable = false, unique = true, length = 255)
  private String matrixRoomId;

  @Column(name = "create_date", nullable = false, columnDefinition = "datetime(6)")
  private LocalDateTime createDate;

  @Column(name = "last_attempt_at", columnDefinition = "datetime(6)")
  private LocalDateTime lastAttemptAt;
}
