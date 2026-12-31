package de.caritas.cob.userservice.api.model;

/**
 * The one tenant filter, auto-enabled in every Hibernate session (declared in {@code
 * package-info.java}); its argument comes from {@code TenantFilterParameterResolver}.
 */
public final class TenantFilter {

  public static final String NAME = "tenantFilter";
  public static final String PARAMETER = "tenantId";

  /** Tenant 0 is the technical tenant and sees every row. */
  public static final String CONDITION = "(:tenantId = 0 OR tenant_id = :tenantId)";

  /** Tenant 1 also owns the legacy rows written before tenants existed. */
  public static final String CONDITION_WITH_LEGACY_ROWS_OF_TENANT_ONE =
      "(:tenantId = 0 OR tenant_id = :tenantId OR (:tenantId = 1 AND tenant_id IS NULL))";

  public static final String OWN_ASKER_PARAMETER = "ownAskerId";

  /**
   * ORISO-Frontend#3066: an advice seeker may counsel with several Träger, and every conversation
   * belongs to the Träger of its centre. So their own rows stay visible to them in each of them.
   * The parameter is a user id only while a pure advice seeker acts ({@code
   * OwnAskerFilterParameterResolver}); for everybody else it matches no row.
   */
  public static final String SESSION_CONDITION =
      "(" + CONDITION_WITH_LEGACY_ROWS_OF_TENANT_ONE + " OR user_id = :ownAskerId)";

  /** The acting advice seeker's own account stays theirs while they act in another Träger. */
  public static final String USER_CONDITION = "(" + CONDITION + " OR user_id = :ownAskerId)";

  /** As {@link #SESSION_CONDITION}, for the rows of a person's own notification feed. */
  public static final String EVENT_NOTIFICATION_CONDITION =
      "(" + CONDITION_WITH_LEGACY_ROWS_OF_TENANT_ONE + " OR recipient_user_id = :ownAskerId)";

  private TenantFilter() {}
}
