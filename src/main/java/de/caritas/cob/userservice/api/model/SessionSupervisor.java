package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Represents a consultant supervising a session. Supervisors can observe the chat but cannot send
 * messages to the asker.
 */
@Entity
@Table(name = "session_supervisor")
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@Builder
@ToString
public class SessionSupervisor {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  @ManyToOne
  @JoinColumn(name = "session_id", nullable = false)
  private Session session;

  @ManyToOne
  @JoinColumn(name = "supervisor_consultant_id", nullable = false)
  private Consultant supervisorConsultant;

  @ManyToOne
  @JoinColumn(name = "added_by_consultant_id", nullable = false)
  private Consultant addedByConsultant;

  @Column(name = "added_date", nullable = false)
  private LocalDateTime addedDate;

  @Column(name = "removed_date")
  private LocalDateTime removedDate;

  @Column(name = "is_active", nullable = false, columnDefinition = "tinyint(4) default 1")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private Boolean isActive;

  @Column(name = "matrix_room_id")
  private String matrixRoomId;

  @Column(name = "notes", columnDefinition = "text")
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  private String notes;

  /** ORISO-Frontend#2494 *6: the row this one replaced in a swap; null for a plain add. */
  @Column(name = "replaces_session_supervisor_id")
  private Long replacesSessionSupervisorId;

  @Column(name = "is_temporary", nullable = false)
  private boolean temporary;

  /** ORISO-Frontend#2494 *6: who removed or replaced this supervisor; null for older rows. */
  @Column(name = "removed_by_consultant_id")
  private String removedByConsultantId;

  /**
   * #1117: when the supervision retention job first saw the session ended (done, archived or
   * rejected). One of the two starts of the retention period, with {@link #removedDate}; cleared
   * when the case is reopened. Null while the session runs.
   */
  @Column(name = "session_end_seen_date", columnDefinition = "datetime(6)")
  private LocalDateTime sessionEndSeenDate;

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof SessionSupervisor)) {
      return false;
    }
    SessionSupervisor that = (SessionSupervisor) o;
    return id.equals(that.id);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id);
  }
}
