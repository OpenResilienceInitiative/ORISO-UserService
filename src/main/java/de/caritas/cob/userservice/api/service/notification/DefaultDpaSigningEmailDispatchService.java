package de.caritas.cob.userservice.api.service.notification;

import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailDispatchService;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailOrigin;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import lombok.NonNull;
import org.springframework.stereotype.Service;

/**
 * Renders the DPA signing mail from the design system and sends it like every other mail of the
 * tenant onboarding: through the Träger's own mail server when it has one, else the platform's. It
 * used to be rendered and sent by ConsultingTypeService from hand-written HTML; that endpoint is no
 * longer called.
 */
@Service
public class DefaultDpaSigningEmailDispatchService implements DpaSigningEmailDispatchService {

  /** Only the onboarding forward asks for a name; every other path greets neutrally. */
  private static final String NO_RECIPIENT_NAME = null;

  private final DpaSigningMailRenderer dpaSigningMailRenderer;
  private final InviteMailDispatchService inviteMailDispatchService;
  private final Clock clock;

  public DefaultDpaSigningEmailDispatchService(
      @NonNull DpaSigningMailRenderer dpaSigningMailRenderer,
      @NonNull InviteMailDispatchService inviteMailDispatchService,
      @NonNull Clock clock) {
    this.dpaSigningMailRenderer = dpaSigningMailRenderer;
    this.inviteMailDispatchService = inviteMailDispatchService;
    this.clock = clock;
  }

  @Override
  public void send(
      Long tenantId,
      String recipientEmail,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt) {
    inviteMailDispatchService.sendRendered(
        recipientEmail,
        render(tenantId, NO_RECIPIENT_NAME, tenantName, signLink, expiresAt),
        InviteMailOrigin.of(tenantId, TenantSystemEmailDelivery.Purpose.DPA_SIGNING_REQUEST));
  }

  @Override
  public void sendForReservedTenant(
      Long tenantId,
      String recipientEmail,
      String recipientName,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt) {
    inviteMailDispatchService.sendRendered(
        recipientEmail,
        render(tenantId, recipientName, tenantName, signLink, expiresAt),
        InviteMailOrigin.platform(TenantSystemEmailDelivery.Purpose.DPA_SIGNING_REQUEST));
  }

  @Override
  public DpaSigningEmailPreview preview(
      Long tenantId,
      String recipientEmail,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt) {
    RenderedEmail mail = render(tenantId, NO_RECIPIENT_NAME, tenantName, signLink, expiresAt);
    return new DpaSigningEmailPreview(mail.subject(), mail.html());
  }

  // "Provided at" is the moment the link goes out; the mail is sent when it is provided.
  private RenderedEmail render(
      Long tenantId,
      String recipientName,
      String tenantName,
      String signLink,
      LocalDateTime expiresAt) {
    return dpaSigningMailRenderer.render(
        tenantId,
        recipientName,
        tenantName,
        signLink,
        clock.instant(),
        expiresAt.toInstant(ZoneOffset.UTC));
  }
}
