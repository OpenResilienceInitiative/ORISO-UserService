package de.caritas.cob.userservice.api.model;

/**
 * A tenant row that belongs to one person. While that person acts as an advice seeker they reach it
 * in every Träger (ORISO-Frontend#3066); see {@link TenantFilter#SESSION_CONDITION}.
 */
public interface AskerOwned extends TenantAware {

  /** The user id of the person the row belongs to, {@code null} if there is none. */
  String ownerAskerId();
}
