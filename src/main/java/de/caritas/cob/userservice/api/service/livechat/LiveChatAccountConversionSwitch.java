package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.AskerIdentityPolicy;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Whether the tenant of a guest's live chat lets the guest keep the account (ORISO-Frontend#2798).
 * The newest live chat decides; a chat without a tenant falls back to the guest account's tenant.
 */
@Component
@RequiredArgsConstructor
public class LiveChatAccountConversionSwitch {
  private final @NonNull TenantService tenants;
  private final @NonNull UserRepository users;
  private final @NonNull SessionRepository sessions;

  public boolean isOnFor(String userId) {
    var user = users.findById(userId).orElse(null);
    if (user == null) return false;
    var tenantId =
        sessions.findByUser(user).stream()
            .filter(session -> session.getRegistrationType() == RegistrationType.ANONYMOUS)
            .max(
                Comparator.comparing(
                        Session::getCreateDate, Comparator.nullsFirst(LocalDateTime::compareTo))
                    .thenComparing(Session::getId, Comparator.nullsFirst(Long::compareTo)))
            .map(Session::getTenantId)
            .filter(Objects::nonNull)
            .orElse(user.getTenantId());
    return AskerIdentityPolicy.liveChatAccountConversionAllowed(tenants, tenantId);
  }
}
