package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeletionAuditLogRepository extends JpaRepository<DeletionAuditLog, Long> {

  boolean existsByTargetTypeAndTargetIdAndOutcome(
      DeletionAuditTargetType targetType, String targetId, DeletionAuditOutcome outcome);

  boolean existsByTargetTypeAndTargetIdAndTenantIdAndOutcomeIn(
      DeletionAuditTargetType targetType,
      String targetId,
      Long tenantId,
      java.util.Collection<DeletionAuditOutcome> outcomes);

  boolean existsByTargetTypeAndTargetIdAndTenantIdNotAndOutcomeIn(
      DeletionAuditTargetType targetType,
      String targetId,
      Long tenantId,
      java.util.Collection<DeletionAuditOutcome> outcomes);

  /**
   * Träger the deletion log reports as deleted that still hold an open invite or an active invite
   * link: a revocation at report time that failed (ORISO-Admin#1522, review of #1675).
   *
   * <p>Both sides of the id comparison are cast: a cast takes the connection's collation, the
   * {@code target_id} column the database's. On MariaDB they differ ({@code utf8mb4_general_ci}
   * against {@code utf8mb4_unicode_ci}) and the comparison is refused (#1803).
   */
  @org.springframework.data.jpa.repository.Query(
      "SELECT DISTINCT l.targetId FROM DeletionAuditLog l"
          + " WHERE l.targetType = :type AND l.outcome IN :deleted"
          + " AND (EXISTS (SELECT 1 FROM AccountInvite i"
          + "      WHERE CAST(i.tenantId AS String) = CAST(l.targetId AS String)"
          + "      AND i.status IN :open)"
          + "  OR EXISTS (SELECT 1 FROM AgencyInviteLink k"
          + "      WHERE CAST(k.tenantId AS String) = CAST(l.targetId AS String)"
          + "      AND k.status = :active))")
  java.util.List<String> findDeletedTenantsStillInviting(
      @org.springframework.data.repository.query.Param("type") DeletionAuditTargetType type,
      @org.springframework.data.repository.query.Param("deleted")
          java.util.Collection<DeletionAuditOutcome> deleted,
      @org.springframework.data.repository.query.Param("open")
          java.util.Collection<
                  de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus>
              open,
      @org.springframework.data.repository.query.Param("active") String active);

  /** As {@link #findDeletedTenantsStillInviting}, for Beratungsstellen. */
  @org.springframework.data.jpa.repository.Query(
      "SELECT DISTINCT l.targetId FROM DeletionAuditLog l"
          + " WHERE l.targetType = :type AND l.outcome IN :deleted"
          + " AND (EXISTS (SELECT 1 FROM AccountInvite i"
          + "      WHERE CAST(i.agencyId AS String) = CAST(l.targetId AS String)"
          + "      AND i.status IN :open)"
          + "  OR EXISTS (SELECT 1 FROM AgencyInviteLink k"
          + "      WHERE CAST(k.agencyId AS String) = CAST(l.targetId AS String)"
          + "      AND k.status = :active))")
  java.util.List<String> findDeletedAgenciesStillInviting(
      @org.springframework.data.repository.query.Param("type") DeletionAuditTargetType type,
      @org.springframework.data.repository.query.Param("deleted")
          java.util.Collection<DeletionAuditOutcome> deleted,
      @org.springframework.data.repository.query.Param("open")
          java.util.Collection<
                  de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus>
              open,
      @org.springframework.data.repository.query.Param("active") String active);
}
