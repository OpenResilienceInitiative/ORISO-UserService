package de.caritas.cob.userservice.api.service.notification;

import java.time.LocalDateTime;

/** Sends and previews the DPA signing mail; preview and send render the same document. */
public interface DpaSigningEmailDispatchService {

  /**
   * @param tenantId tenant whose branding the mail carries (may be only reserved, not created)
   * @param tenantName the Träger name, or {@code null} while the tenant is only reserved
   * @param expiresAt zoneless UTC, as TenantService issues it
   */
  void send(
      Long tenantId,
      String recipientEmail,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt);

  /**
   * Same mail as {@link #send}, always through the platform mail server. For the pre-account
   * onboarding forward: the tenant is only reserved, so TenantService has no mail settings for it
   * (it answers 404) and the Träger cannot have its own mail server yet.
   *
   * @param recipientName name for the salutation, or {@code null} for a neutral one
   */
  void sendForReservedTenant(
      Long tenantId,
      String recipientEmail,
      String recipientName,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt);

  DpaSigningEmailPreview preview(
      Long tenantId,
      String recipientEmail,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt);
}
