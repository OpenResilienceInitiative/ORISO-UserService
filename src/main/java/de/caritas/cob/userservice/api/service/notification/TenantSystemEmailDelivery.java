package de.caritas.cob.userservice.api.service.notification;

import de.caritas.cob.userservice.api.service.email.OrisoEmailDispatcher;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.PlatformSmtpSettingsProvider;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Sends one rendered system mail through its tenant's explicit transport. */
@Service
@RequiredArgsConstructor
public class TenantSystemEmailDelivery {
  public enum Purpose {
    EMAIL_ADDRESS_CHANGED,
    SUPERVISOR_ADDED,
    SUPERVISOR_REMOVED,
    NEW_ENQUIRY,
    DIRECT_ENQUIRY,
    ENQUIRY_ASSIGNED,
    DAILY_ENQUIRY_DIGEST,
    FREE_TEXT_NOTICE,
    HANDOVER_REQUESTED,
    HANDOVER_CONFIRMED,
    NEW_MESSAGE,
    CONTACT_SHEET,
    SELF_HELP_APPOINTMENT_CONFIRMED,
    SELF_HELP_APPOINTMENT_RESCHEDULED,
    SELF_HELP_APPOINTMENT_CANCELLED,
    SELF_HELP_APPOINTMENT_REMINDER,
    ACCOUNT_INVITE,
    DPA_SIGNING_REQUEST,
    DPA_SIGNED_NOTICE,
    SERVICE_NOTICE
  }

  private final @NonNull TenantSystemEmailClient tenantClient;
  private final @NonNull PlatformSmtpSettingsProvider platformSettings;
  private final @NonNull OrisoEmailDispatcher platformDispatcher;

  /** Fail before entering an SMTP attempt when the selected platform route is unconfigured. */
  public void requireConfigured(TenantSystemEmailRouteService.Route route) {
    if (route.mode() == TenantSystemEmailRouteService.Mode.PLATFORM) {
      platformSettings.requireConfigured();
    }
  }

  public void send(
      long tenantId,
      TenantSystemEmailRouteService.Route route,
      Purpose purpose,
      String recipient,
      OrisoEmailRenderer.RenderedEmail email) {
    sendConfirmed(tenantId, route, purpose, recipient, email);
  }

  /** Returns false only when the platform SMTP dispatcher rejected the send. */
  public boolean sendConfirmed(
      long tenantId,
      TenantSystemEmailRouteService.Route route,
      Purpose purpose,
      String recipient,
      OrisoEmailRenderer.RenderedEmail email) {
    if (route.mode() == TenantSystemEmailRouteService.Mode.OWN) {
      tenantClient.deliver(tenantId, purpose.name(), recipient, email);
      return true;
    } else {
      return platformDispatcher.send(platformSettings.requireConfigured(), recipient, email);
    }
  }

  /** Correlates a durable appointment handoff with its existing stored claim. */
  public boolean sendConfirmed(
      long tenantId,
      TenantSystemEmailRouteService.Route route,
      Purpose purpose,
      String recipient,
      OrisoEmailRenderer.RenderedEmail email,
      UUID correlationId) {
    return prepareConfirmed(tenantId, route, purpose, recipient, email, correlationId)
        .getAsBoolean();
  }

  /** Resolves platform settings before the caller commits to a transport attempt. */
  public BooleanSupplier prepareConfirmed(
      long tenantId,
      TenantSystemEmailRouteService.Route route,
      Purpose purpose,
      String recipient,
      OrisoEmailRenderer.RenderedEmail email,
      UUID correlationId) {
    if (route.mode() == TenantSystemEmailRouteService.Mode.OWN) {
      return () -> {
        tenantClient.deliver(tenantId, purpose.name(), recipient, email, correlationId);
        return true;
      };
    }
    var settings = platformSettings.requireConfigured();
    return () -> platformDispatcher.send(settings, recipient, email, correlationId);
  }

  /** For durable reply mail, any transport exception has an uncertain SMTP outcome. */
  public void sendReply(
      long tenantId,
      TenantSystemEmailRouteService.Route route,
      String recipient,
      OrisoEmailRenderer.RenderedEmail email,
      UUID correlationId) {
    if (route.mode() == TenantSystemEmailRouteService.Mode.OWN) {
      tenantClient.deliver(tenantId, Purpose.NEW_MESSAGE.name(), recipient, email, correlationId);
    } else {
      platformDispatcher.sendOrThrow(
          platformSettings.requireConfigured(), recipient, email, correlationId);
    }
  }
}
