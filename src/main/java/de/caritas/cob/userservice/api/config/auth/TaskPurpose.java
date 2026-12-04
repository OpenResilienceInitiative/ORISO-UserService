package de.caritas.cob.userservice.api.config.auth;

/** The operation remains explicit even when several operations use one actor. */
public enum TaskPurpose {
  CONFIG_WIZARD(TaskActor.SETUP),
  INVITE_RESERVATIONS(TaskActor.SETUP),
  CONSULTANT_IMPORT(TaskActor.SETUP),
  ACCOUNT_PROVISIONING(TaskActor.ACCOUNT_CREATE),
  ACCOUNT_MAINTENANCE(TaskActor.ACCOUNT_ADMIN),
  OTP(TaskActor.ACCOUNT_ADMIN),
  SESSION_EXCHANGE(TaskActor.ACCOUNT_ADMIN),
  SMTP_SYNC(TaskActor.MAIL),
  SYSTEM_EMAIL_DELIVERY(TaskActor.MAIL),
  NOTIFICATION_DISPATCH(TaskActor.MAIL),
  RUNTIME_POLICY(TaskActor.RUNTIME),
  MATRIX_AGENCY(TaskActor.RUNTIME),
  /** Asks AgencyService whether a registration's centre fits its answers (ADR-040). */
  AGENCY_MATCHING(TaskActor.RUNTIME),
  /** Pulls finished agency purges from AgencyService into the deletion log (OBP 2.1 #130). */
  DELETION_AUDIT_PULL(TaskActor.RUNTIME),
  /** Lists Träger in deletion and removes them once nothing references them (Admin#1525). */
  TENANT_DELETION(TaskActor.RUNTIME);

  private final TaskActor actor;

  TaskPurpose(TaskActor actor) {
    this.actor = actor;
  }

  public TaskActor actor() {
    return actor;
  }
}
