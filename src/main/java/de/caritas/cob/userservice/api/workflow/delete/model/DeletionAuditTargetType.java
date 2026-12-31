package de.caritas.cob.userservice.api.workflow.delete.model;

/** What kind of account or object a deletion log entry is about. */
public enum DeletionAuditTargetType {
  CONSULTANT,
  AGENCY_ADMIN,
  TENANT_ADMIN,
  STATISTICS_READER,
  /** Written by AgencyService/TenantService once they report their deletions (not yet wired). */
  AGENCY,
  TENANT,
  /** One conversation an advice seeker deleted (ORISO-Frontend#2974, ADR-049). */
  SESSION,
  /**
   * One appointment cancelled because the advice seeker deleted its chat (ORISO-Frontend#2974,
   * "Sofort absagen + Mail", 19 Dec 2026).
   */
  SESSION_APPOINTMENT,
  /** One self-help circle its owner deleted (ORISO-Frontend#2730, ADR-049). */
  GROUP_CHAT
}
