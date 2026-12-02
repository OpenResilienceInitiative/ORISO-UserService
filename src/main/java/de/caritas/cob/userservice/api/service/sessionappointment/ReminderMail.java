package de.caritas.cob.userservice.api.service.sessionappointment;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsOrDefaultIfNull;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.NotificationsAware;
import de.caritas.cob.userservice.api.model.PersonalReminder;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.notification.AskerNotificationChannelPolicy;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailDelivery;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailRouteService;
import java.net.URI;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

@Service
@RequiredArgsConstructor
class ReminderMail {
  private final TenantService tenants;
  private final TenantSystemEmailRouteService routes;
  private final TenantSystemEmailDelivery delivery;
  private final TenantTemplateSupplier urls;
  private final IdentityClientConfig identity;

  @Value("${calendar.zone:Europe/Berlin}")
  private String zone;

  @Value("${multitenancy.enabled:true}")
  private boolean multitenancy;

  @Value("${app.base.url:}")
  private String appUrl;

  record Prepared(String address, Runnable handoff) {}

  Prepared prepare(
      PersonalReminder reminder, long tenantId, boolean consultant, String path, String title) {
    var s = reminder.getAppointment().getSession();
    NotificationsAware recipient = consultant ? s.getConsultant() : s.getUser();
    var address = consultant ? s.getConsultant().getEmail() : s.getUser().getEmail();
    var dummy = identity.getEmailDummySuffix();
    if (address == null
        || address.isBlank()
        || (dummy != null && !dummy.isBlank() && address.endsWith(dummy))
        || !recipient.isNotificationsEnabled()
        || !deserializeNotificationSettingsOrDefaultIfNull(recipient)
            .isAppointmentNotificationEnabled()) return null;
    var route = routes.resolve(tenantId);
    if (route.isEmpty()) return null;
    var tenant = tenants.getRestrictedTenantDataFresh(tenantId);
    if (tenant == null
        || !Long.valueOf(tenantId).equals(tenant.getId())
        || (!consultant && !AskerNotificationChannelPolicy.emailAllowed(s, tenant.getSettings())))
      return null;
    URI base = URI.create(multitenancy ? urls.getTenantBaseUrl(tenant) : appUrl);
    if (base.getHost() == null
        || base.getUserInfo() != null
        || base.getQuery() != null
        || base.getFragment() != null
        || !("https".equalsIgnoreCase(base.getScheme())
            || "http".equalsIgnoreCase(base.getScheme())))
      throw new IllegalStateException("Invalid app URL");
    String url = base.toString().replaceAll("/+$", "") + path;
    String time =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm VV")
            .withZone(ZoneId.of(zone))
            .format(reminder.getAppointment().getStartTime());
    String html =
        "<p>"
            + HtmlUtils.htmlEscape(time)
            + "</p><a href=\""
            + HtmlUtils.htmlEscape(url)
            + "\">"
            + HtmlUtils.htmlEscape(title)
            + "</a>";
    var content = new RenderedEmail(title, html, time + "\n" + url);
    // The tenant transport's existing appointment reminder purpose is shared by 1:1 and group mail.
    return new Prepared(
        address,
        () -> {
          if (!delivery.sendConfirmed(
              tenantId,
              route.get(),
              TenantSystemEmailDelivery.Purpose.SELF_HELP_APPOINTMENT_REMINDER,
              address,
              content,
              UUID.randomUUID()))
            throw new IllegalStateException("Appointment mail handoff failed");
        });
  }
}
