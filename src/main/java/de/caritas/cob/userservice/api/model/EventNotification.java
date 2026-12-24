package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import java.util.Objects;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Persistent in-app notification event for a concrete recipient user. Dynamic updates: marking a
 * row as read and marking it as a mention (ORISO-UserService#1510) can overlap, and each must write
 * only its own column.
 */
@Entity
@DynamicUpdate
@Table(
    name = "event_notification",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uk_event_notification_recipient_deduplication",
            columnNames = {"recipient_user_id", "deduplication_key"}))
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@Builder
@ToString
@Filter(name = TenantFilter.NAME, condition = TenantFilter.EVENT_NOTIFICATION_CONDITION)
public class EventNotification implements AskerOwned {

  @Override
  public String ownerAskerId() {
    return recipientUserId;
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  @Column(name = "recipient_user_id", nullable = false, length = 64)
  private String recipientUserId;

  @Column(name = "event_type", nullable = false, length = 100)
  private String eventType;

  @Column(name = "category", nullable = false, length = 20)
  private String category;

  @Column(name = "title", nullable = false, length = 255)
  private String title;

  @Column(name = "text", columnDefinition = "text")
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  private String text;

  /**
   * WP-06 / ADR-AT-01: structured params (JSON) the client uses to render the event's visible
   * strings from i18n templates instead of server-stored text. Additive for now — populated
   * alongside {@code title}/{@code text} until the frontend renders purely from params and the
   * display-text columns are dropped.
   */
  @Column(name = "params", columnDefinition = "text")
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  private String params;

  @Column(name = "action_path", length = 512)
  private String actionPath;

  @Column(name = "source_session_id")
  private Long sourceSessionId;

  /** Stable producer-owned key used to make scheduled/lifecycle events idempotent per recipient. */
  @Column(name = "deduplication_key", length = 191)
  private String deduplicationKey;

  @Column(name = "read_date", columnDefinition = "datetime(3)")
  private LocalDateTime readDate;

  @Column(name = "create_date", nullable = false, columnDefinition = "datetime(3)")
  private LocalDateTime createDate;

  @Column(name = "tenant_id")
  private Long tenantId;

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof EventNotification)) {
      return false;
    }
    EventNotification that = (EventNotification) o;
    return id != null && id.equals(that.id);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id);
  }
}
