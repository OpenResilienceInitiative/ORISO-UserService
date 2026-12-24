package de.caritas.cob.userservice.api.service.sessionappointment;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsOrDefaultIfNull;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.NotificationsAware;
import de.caritas.cob.userservice.api.model.PersonalReminder;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.notification.AskerNotificationChannelPolicy;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailDelivery;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailRouteService;
import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
class ReminderMail {
  /** Why {@link #prepare} sends no mail. Logged with ids only (#1844). */
  enum SkipReason {
    NO_ADDRESS,
    DUMMY_ADDRESS,
    NOTIFICATIONS_OFF,
    APPOINTMENT_NOTIFICATIONS_OFF,
    TENANT_NOTIFICATION_EMAILS_OFF,
    TENANT_UNAVAILABLE,
    ASKER_POLICY_DENIED
  }

  private static final int LOGGED_SKIPS_LIMIT = 10_000;
  private static final Pattern UNRESOLVED = Pattern.compile("\\{\\{\\s*[\\w.]+\\s*}}");

  private final TenantService tenants;
  private final TenantSystemEmailRouteService routes;
  private final TenantSystemEmailDelivery delivery;
  private final TenantTemplateSupplier urls;
  private final IdentityClientConfig identity;
  private final EmailBrandingResolver branding;
  private final TenantEmailBrandValues brandValues;
  private final OrisoEmailRenderer renderer;

  @Value("${multitenancy.enabled:true}")
  private boolean multitenancy;

  @Value("${app.base.url:}")
  private String appUrl;

  // The scan re-evaluates a due reminder every minute until it starts (up to 7 days), so
  // the same skip is logged once per reminder and reason, not on every tick.
  private final Map<Long, SkipReason> loggedSkips =
      Collections.synchronizedMap(
          new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, SkipReason> eldest) {
              return size() > LOGGED_SKIPS_LIMIT;
            }
          });

  record Prepared(
      String address, TenantSystemEmailRouteService.Route route, RenderedEmail content) {}

  Prepared prepare(PersonalReminder reminder, long tenantId, boolean consultant, String path) {
    var s = reminder.getAppointment().getSession();
    NotificationsAware recipient = consultant ? s.getConsultant() : s.getUser();
    var address = consultant ? s.getConsultant().getEmail() : s.getUser().getEmail();
    var dummy = identity.getEmailDummySuffix();
    if (address == null || address.isBlank())
      return skip(reminder, tenantId, consultant, SkipReason.NO_ADDRESS);
    if (dummy != null && !dummy.isBlank() && address.endsWith(dummy))
      return skip(reminder, tenantId, consultant, SkipReason.DUMMY_ADDRESS);
    if (!recipient.isNotificationsEnabled())
      return skip(reminder, tenantId, consultant, SkipReason.NOTIFICATIONS_OFF);
    if (!deserializeNotificationSettingsOrDefaultIfNull(recipient)
        .isAppointmentNotificationEnabled())
      return skip(reminder, tenantId, consultant, SkipReason.APPOINTMENT_NOTIFICATIONS_OFF);
    var route = routes.resolve(tenantId);
    if (route.isEmpty())
      return skip(reminder, tenantId, consultant, SkipReason.TENANT_NOTIFICATION_EMAILS_OFF);
    var tenant = tenants.getRestrictedTenantDataFresh(tenantId);
    if (tenant == null || !Long.valueOf(tenantId).equals(tenant.getId()))
      return skip(reminder, tenantId, consultant, SkipReason.TENANT_UNAVAILABLE);
    if (!consultant && !AskerNotificationChannelPolicy.emailAllowed(s, tenant.getSettings()))
      return skip(reminder, tenantId, consultant, SkipReason.ASKER_POLICY_DENIED);
    loggedSkips.remove(reminder.getId());
    URI base = URI.create(multitenancy ? urls.getTenantBaseUrl(tenant) : appUrl);
    if (base.getHost() == null
        || base.getUserInfo() != null
        || base.getQuery() != null
        || base.getFragment() != null
        || !("https".equalsIgnoreCase(base.getScheme())
            || "http".equalsIgnoreCase(base.getScheme())))
      throw new IllegalStateException("Invalid app URL");
    var content =
        render(
            tenantId,
            consultant,
            base.toString().replaceAll("/+$", ""),
            path,
            consultant ? s.getConsultant().getLanguageCode() : s.getUser().getLanguageCode(),
            consultant ? s.getConsultant().isLanguageFormal() : s.getUser().isLanguageFormal());
    return new Prepared(address, route.get(), content);
  }

  // No date or time in the mail: e-mail is not end-to-end encrypted (#1874).
  private RenderedEmail render(
      long tenantId,
      boolean consultant,
      String baseUrl,
      String path,
      LanguageCode language,
      boolean formal) {
    var values =
        new LinkedHashMap<>(
            brandValues.values(branding.resolveNotification(tenantId, baseUrl), tenantId));
    values.put("appUrl", baseUrl);
    values.put("settingsUrl", baseUrl + "/profile/einstellungen");
    values.put("unsubscribeUrl", baseUrl + "/profile/einstellungen/email");
    values.put("appointmentUrl", baseUrl + path);
    var tone = toneOf(language, formal);
    var rendered =
        renderer.render(
            "selbsthilfe-termin-erinnerung-" + (consultant ? "beratung" : "teilnahme"),
            tone,
            values);
    if (UNRESOLVED.matcher(rendered.subject()).find()
        || UNRESOLVED.matcher(rendered.html()).find()
        || UNRESOLVED.matcher(rendered.text()).find()) {
      throw new IllegalStateException("Appointment reminder template data is incomplete");
    }
    return rendered;
  }

  /** The recipient's language; German, in their form of address, where no template fits. */
  private static OrisoEmailRenderer.Tone toneOf(LanguageCode language, boolean formal) {
    OrisoEmailRenderer.Tone tone;
    try {
      tone =
          language == null
              ? OrisoEmailRenderer.Tone.DE_FORMAL
              : OrisoEmailRenderer.Tone.of(language);
    } catch (IllegalArgumentException noTemplateInThatLanguage) {
      tone = OrisoEmailRenderer.Tone.DE_FORMAL;
    }
    return tone == OrisoEmailRenderer.Tone.DE_FORMAL && !formal
        ? OrisoEmailRenderer.Tone.DE_INFORMAL
        : tone;
  }

  private Prepared skip(
      PersonalReminder reminder, long tenantId, boolean consultant, SkipReason reason) {
    var id = reminder.getId();
    if (id == null || loggedSkips.put(id, reason) != reason)
      log.info(
          "Reminder e-mail skipped: reason={} reminderId={} tenantId={} recipientRole={}",
          reason,
          id,
          tenantId,
          consultant ? "CONSULTANT" : "ASKER");
    return null;
  }

  Runnable prepareHandoff(long tenantId, Prepared mail) {
    var send =
        delivery.prepareConfirmed(
            tenantId,
            mail.route(),
            TenantSystemEmailDelivery.Purpose.SELF_HELP_APPOINTMENT_REMINDER,
            mail.address(),
            mail.content(),
            UUID.randomUUID());
    return () -> {
      if (!send.getAsBoolean()) throw new IllegalStateException("Appointment mail handoff failed");
    };
  }
}
