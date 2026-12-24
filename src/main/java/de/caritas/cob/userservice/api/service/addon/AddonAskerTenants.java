package de.caritas.cob.userservice.api.service.addon;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Whether an add-on of a Träger may address an advice seeker: one registered there, or one with a
 * conversation there (ORISO-Frontend#3066).
 */
public final class AddonAskerTenants {

  private static final Long LEGACY_TENANT = 1L;

  private AddonAskerTenants() {}

  /**
   * @param sessions every conversation of {@code asker}; read only when the account is elsewhere
   */
  public static boolean belongs(User asker, Supplier<List<Session>> sessions, Long tenantId) {
    return Objects.equals(effective(asker.getTenantId()), tenantId)
        || sessions.get().stream()
            .filter(session -> session.getDeleteDate() == null)
            .anyMatch(session -> Objects.equals(effective(session.getTenantId()), tenantId));
  }

  private static Long effective(Long tenantId) {
    return tenantId == null ? LEGACY_TENANT : tenantId;
  }
}
