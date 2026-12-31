package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Settings;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** One account address; restrictive collection requires a real, owned seeker context. */
@Service
@RequiredArgsConstructor
@Slf4j
public class AskerEmailCollectionPolicy {
  private final @NonNull TenantService tenants;
  private final @NonNull SessionRepository sessions;
  private final @NonNull UserChatRepository userChats;
  private final @NonNull PlatformTransactionManager transactionManager;

  /**
   * #1662: a temporary account never saves an e-mail address, also not at registration. After
   * "Konto behalten" the account is permanent and the tenant's rules apply.
   */
  public void requireForRegistration(
      Long tenantId, ConversationType verifiedType, boolean temporaryAccount) {
    if (temporaryAccount) temporaryDenied();
    requireForRegistration(tenantId, verifiedType);
  }

  public void requireForRegistration(Long tenantId, ConversationType verifiedType) {
    Settings settings = AskerIdentityPolicy.currentSettings(tenants, tenantId);
    if (!masterAllowed(settings) || !typeAllowed(settings, verifiedType)) denied();
  }

  public void requireForAccount(User user) {
    if (!allowedForAccount(user)) denied();
  }

  /** A read-only capability must not make a healthy account/login depend on policy availability. */
  public boolean capabilityForAccount(User user) {
    try {
      return allowedForAccount(user);
    } catch (ServiceUnavailableException unavailable) {
      return false;
    }
  }

  public boolean allowedForAccount(User user) {
    Objects.requireNonNull(user, "Actual asker required");
    // #1662: no e-mail address for a temporary account; clearing one needs no permission.
    if (user.isTemporaryAccount()) return false;
    if (user.getUserId() == null)
      throw new ServiceUnavailableException("Asker identity unavailable");
    // Complete the fresh HTTP request before acquiring a database connection for context reads.
    var authority = AskerIdentityPolicy.currentTenant(tenants, user.getTenantId());
    Settings settings = authority.getSettings();
    if (!masterAllowed(settings)) return false;
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setReadOnly(true);
    OwnedContexts owned;
    try {
      owned = transaction.execute(ignored -> ownedContexts(user, authority.getId()));
    } catch (DataAccessException | TransactionException unavailable) {
      log.warn("Asker collection contexts unavailable: {}", unavailable.getClass().getSimpleName());
      throw new ServiceUnavailableException("Current asker collection contexts are unavailable");
    }
    return owned.types().stream().anyMatch(type -> typeAllowed(settings, type))
        || owned.otherTenants().stream().anyMatch(this::allowsForCounselling);
  }

  /**
   * An advice seeker may also be counselled by another Träger than the one they registered with
   * (ORISO-Frontend#3066); there that Träger's own settings decide.
   */
  private boolean allowsForCounselling(Long tenantId) {
    var settings = AskerIdentityPolicy.currentTenant(tenants, tenantId).getSettings();
    return masterAllowed(settings) && typeAllowed(settings, ConversationType.AGENCY_COUNSELLING);
  }

  /**
   * @param types what the account does with its own Träger
   * @param otherTenants the other Träger whose agency counselling it uses
   */
  private record OwnedContexts(EnumSet<ConversationType> types, Set<Long> otherTenants) {}

  private OwnedContexts ownedContexts(User user, Long resolvedTenantId) {
    var otherTenants = new TreeSet<Long>();
    var types = EnumSet.noneOf(ConversationType.class);
    for (Session session : sessions.findByUser(user)) {
      if (session.getUser() == null
          || !Objects.equals(user.getUserId(), session.getUser().getUserId())) continue;
      // A legacy null tenant is corroborated by its actual owner. An invalid tenant supplies no
      // context, another Träger only its own (never the one of the account), and in a single-tenant
      // installation there is no other.
      if (session.getTenantId() != null && session.getTenantId() <= 0) continue;
      boolean elsewhere =
          session.getTenantId() != null && !Objects.equals(resolvedTenantId, session.getTenantId());
      if (elsewhere && (user.getTenantId() == null || session.getDeleteDate() != null)) continue;
      ConversationType type = session.getConversationType();
      if (type == null) {
        type =
            session.getRegistrationType() == Session.RegistrationType.ANONYMOUS
                ? ConversationType.LIVE_CHAT
                : session.getRegistrationType() == Session.RegistrationType.REGISTERED
                    ? ConversationType.AGENCY_COUNSELLING
                    : null;
      }
      if (type != ConversationType.AGENCY_COUNSELLING) continue;
      if (elsewhere) otherTenants.add(session.getTenantId());
      else types.add(type);
    }
    for (var membership : userChats.findByUser(user)) {
      if (membership.getUser() != null
          && Objects.equals(user.getUserId(), membership.getUser().getUserId())
          && membership.getChat() != null
          && membership.getChat().getConversationType() == ConversationType.SELF_HELP) {
        types.add(ConversationType.SELF_HELP);
      }
    }
    return new OwnedContexts(types, otherTenants);
  }

  private boolean masterAllowed(Settings settings) {
    return !Boolean.FALSE.equals(settings.getFeatureAskerEmailEnabled());
  }

  private boolean typeAllowed(Settings settings, ConversationType type) {
    if (type == null) return false;
    return switch (type) {
      case AGENCY_COUNSELLING ->
          !Boolean.FALSE.equals(settings.getFeatureAskerEmailCollectionAgencyCounsellingEnabled());
      case SELF_HELP ->
          !Boolean.FALSE.equals(settings.getFeatureAskerEmailCollectionSelfHelpEnabled());
      case LIVE_CHAT, INTERNAL_GROUP -> false;
    };
  }

  public static boolean sameAddress(String existing, String target) {
    return existing != null
        && !existing.isBlank()
        && target != null
        && existing.trim().equalsIgnoreCase(target.trim());
  }

  private void temporaryDenied() {
    throw new ForbiddenException("A temporary account cannot save an e-mail address");
  }

  private void denied() {
    throw new ForbiddenException(
        "The tenant does not allow collecting an asker email address in the available contexts");
  }
}
