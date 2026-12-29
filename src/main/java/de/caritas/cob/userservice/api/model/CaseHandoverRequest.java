package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Audit and policy record for a counsellor requesting access to an already existing case. */
@Entity
@Table(name = "case_handover_request")
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@Builder
@ToString
@Filter(name = TenantFilter.NAME, condition = TenantFilter.CONDITION_WITH_LEGACY_ROWS_OF_TENANT_ONE)
public class CaseHandoverRequest implements TenantAware {

  public enum Status {
    PENDING,
    PENDING_RECIPIENT_ACCEPTANCE,
    RECIPIENT_DECLINED,
    PENDING_CLIENT_CONSENT,
    GRANTED_PENDING_CLIENT_OPTOUT,
    GRANTED,
    DENIED,
    CLIENT_CONSENT_DECLINED,
    EXPIRED,
    /** The counsellor a takeover moved the case away from took it back. */
    RECLAIMED,
    /** The offering counsellor took a colleague offer back before it was settled. */
    WITHDRAWN
  }

  public enum AccessType {
    CO_ACCESS,
    TAKEOVER
  }

  public enum Direction {
    PULL,
    PUSH
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  @ManyToOne
  @JoinColumn(name = "session_id", nullable = false)
  private Session session;

  @ManyToOne
  @JoinColumn(name = "requester_consultant_id")
  private Consultant requesterConsultant;

  /** The requester's id once their account is deleted; the reference is then empty (FE#2974). */
  @Column(name = "deleted_requester_id", length = 36)
  private String deletedRequesterId;

  @ManyToOne
  @JoinColumn(name = "initiator_consultant_id")
  private Consultant initiatorConsultant;

  @ManyToOne
  @JoinColumn(name = "previous_consultant_id")
  private Consultant previousConsultant;

  /** The previous counsellor's id once their account is deleted (ORISO-Frontend#2974). */
  @Column(name = "deleted_previous_consultant_id", length = 36)
  private String deletedPreviousConsultantId;

  @Enumerated(EnumType.STRING)
  @Column(name = "direction", nullable = false, length = 8)
  @Builder.Default
  private Direction direction = Direction.PULL;

  @Column(name = "expected_ownership_revision")
  private Long expectedOwnershipRevision;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "operation_id", columnDefinition = "char(36)")
  private UUID operationId;

  @Column(name = "reason_code", nullable = false, length = 100)
  private String reasonCode;

  @Column(name = "reason_label", nullable = false, length = 255)
  private String reasonLabel;

  @Column(name = "explanation", nullable = false, columnDefinition = "text")
  private String explanation;

  /** Explanation policy captured when this operation was created; null on legacy rows. */
  @Column(name = "explanation_level", length = 16)
  private String explanationLevel;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false, length = 40)
  private Status status;

  @Column(name = "client_consent_required", nullable = false)
  private Boolean clientConsentRequired;

  @Enumerated(EnumType.STRING)
  @Column(name = "client_consent_mode", nullable = false, length = 20)
  private CaseHandoverConsentMode clientConsent;

  @Column(name = "policy_authority", nullable = false, length = 255)
  private String policyAuthority;

  @Column(name = "audit_outcome", nullable = false, length = 100)
  private String auditOutcome;

  @Column(name = "created_at", nullable = false)
  private LocalDateTime createdAt;

  @Column(name = "resolved_at")
  private LocalDateTime resolvedAt;

  @Column(name = "recipient_decision_at")
  private LocalDateTime recipientDecisionAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "access_type", length = 20)
  private AccessType accessType;

  @Column(name = "max_access_duration_minutes")
  private Integer maxAccessDurationMinutes;

  @Column(name = "expires_at")
  private LocalDateTime expiresAt;

  /** When the co-access colleague used their one extension (#200); null = not extended. */
  @Column(name = "extended_at")
  private LocalDateTime extendedAt;

  /** True only when this handover, rather than department provisioning, added Matrix membership. */
  @Column(name = "matrix_membership_added")
  private Boolean matrixMembershipAdded;

  @Column(name = "tenant_id")
  private Long tenantId;

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof CaseHandoverRequest)) {
      return false;
    }
    CaseHandoverRequest that = (CaseHandoverRequest) o;
    return id != null && id.equals(that.id);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id);
  }
}
