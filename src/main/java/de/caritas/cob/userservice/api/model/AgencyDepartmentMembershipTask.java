package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(
    name = "agency_department_membership_task",
    uniqueConstraints = @UniqueConstraint(columnNames = {"session_id", "room_id", "consultant_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AgencyDepartmentMembershipTask {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "session_id", nullable = false, updatable = false)
  private Long sessionId;

  @Column(name = "agency_id", nullable = false, updatable = false)
  private Long agencyId;

  @Column(name = "tenant_id", updatable = false)
  private Long tenantId;

  @Column(name = "room_id", nullable = false, updatable = false)
  private String roomId;

  @Column(name = "consultant_id", nullable = false, updatable = false, length = 36)
  private String consultantId;

  @Column(name = "inviter_id", nullable = false, updatable = false)
  private String inviterId;

  @Column(nullable = false)
  private int attempts;

  @Column(name = "retry_at", nullable = false)
  private LocalDateTime retryAt;

  public AgencyDepartmentMembershipTask(
      Long sessionId,
      Long agencyId,
      Long tenantId,
      String roomId,
      String consultantId,
      String inviterId,
      LocalDateTime retryAt) {
    this.sessionId = sessionId;
    this.agencyId = agencyId;
    this.tenantId = tenantId;
    this.roomId = roomId;
    this.consultantId = consultantId;
    this.inviterId = inviterId;
    this.retryAt = retryAt;
  }

  public void retryAt(LocalDateTime retryAt) {
    attempts++;
    this.retryAt = retryAt;
  }
}
