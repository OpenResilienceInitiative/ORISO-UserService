package de.caritas.cob.userservice.api.service.email.sender;

import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Who a mail footer names as its sender (Frank, 2026-09-23): the platform owner's organisation as
 * entered in the Admin panel, with a Träger's own values laid over it field by field. Nothing is
 * made up — a value nobody entered stays empty, and the footer then omits its line.
 */
@Component
public class SenderOrganisationResolver {

  private final PlatformOperatorOrganisationClient platformOperator;
  private final TraegerOrganisationClient traeger;

  public SenderOrganisationResolver(
      @NonNull PlatformOperatorOrganisationClient platformOperator,
      @NonNull TraegerOrganisationClient traeger) {
    this.platformOperator = platformOperator;
    this.traeger = traeger;
  }

  /** The platform owner alone — for mails the platform itself sends. */
  public SenderOrganisation platform() {
    return platformOperator.fetch().orElse(SenderOrganisation.NONE);
  }

  /**
   * @param tenantId the Träger a mail is sent for; {@code null} or a tenant that does not exist yet
   *     yields the platform owner alone
   */
  public SenderOrganisation forTenant(Long tenantId) {
    SenderOrganisation platform = platform();
    if (tenantId == null) {
      return platform;
    }
    return traeger.fetch(tenantId).map(platform::overriddenBy).orElse(platform);
  }

  /**
   * The organisation an invitation's privacy notice names as controller (ORISO-UserService#1029).
   *
   * <ul>
   *   <li>No Träger yet ({@code null}) — a platform invitation, or the first admin of a Träger
   *       whose tenant is only reserved: the platform owner, who entered the invitee.
   *   <li>An existing Träger: its own legal entity only. Unlike {@link #forTenant}, nothing is
   *       filled in from the platform owner — the operator processes a Träger's data on its behalf
   *       and must never be named as that Träger's controller — so a Träger without a legal name
   *       yields a {@code null} name; the invite notice then falls back to the sender organisation
   *       (open for the legal review of US#1029).
   * </ul>
   *
   * <p>The platform owner is read strictly as well, by its legal name only.
   *
   * @param tenantId the Träger, or {@code null} when there is no Träger yet
   * @param mayBeReserved the id may belong to a Träger that is only reserved, so a missing tenant
   *     means "no Träger yet" rather than a stale id
   * @throws IllegalStateException when the Träger or the platform owner cannot be read
   */
  public SenderOrganisation controllerFor(Long tenantId, boolean mayBeReserved) {
    return traeger.legalEntity(tenantId, mayBeReserved).orElseGet(platformOperator::legalEntity);
  }
}
