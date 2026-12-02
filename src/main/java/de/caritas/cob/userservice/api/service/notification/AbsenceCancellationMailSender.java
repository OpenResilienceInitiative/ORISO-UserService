package de.caritas.cob.userservice.api.service.notification;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsOrDefaultIfNull;
import static de.caritas.cob.userservice.api.service.helper.MailService.safeFailureReason;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * ORISO-Frontend#2500: e-mails the advice seeker whose appointment a counsellor's absence
 * cancelled, once the cancellation is committed. It is the cancellation mail a group date sends,
 * through the Träger's mail route, and only to an advice seeker who keeps appointment mails on and
 * whose Träger allows e-mail to advice seekers. A mail that fails is logged; the cancellation and
 * the in-app notice stay.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AbsenceCancellationMailSender {

  /** One cancelled appointment, published by the cancellation and sent after its commit. */
  public record Mail(Long sessionId, Instant startTime) {}

  static final String TEMPLATE = "selbsthilfe-termin-abgesagt-teilnahme";

  /** TenantService tells purposes apart only as notification or not; this is the same mail. */
  static final TenantSystemEmailDelivery.Purpose PURPOSE =
      TenantSystemEmailDelivery.Purpose.SELF_HELP_APPOINTMENT_CANCELLED;

  private static final long LEGACY_TENANT = 1L;

  private static final Pattern UNRESOLVED = Pattern.compile("\\{\\{\\s*[\\w.]+\\s*}}");

  private final SessionRepository sessions;
  private final IdentityClientConfig identityClientConfig;
  private final AccountInactivityService lifecycle;
  private final TenantSystemEmailRouteService routes;
  private final TenantSystemEmailDelivery delivery;
  private final TenantService tenants;
  private final TenantTemplateSupplier tenantTemplates;
  private final EmailBrandingResolver branding;
  private final TenantEmailBrandValues brandValues;
  private final OrisoEmailRenderer renderer;

  @Value("${multitenancy.enabled:true}")
  private boolean multitenancyEnabled = true;

  @Value("${app.base.url:}")
  private String applicationBaseUrl;

  @Value("${calendar.zone:Europe/Berlin}")
  private String zone = "Europe/Berlin";

  @Async
  @TransactionalEventListener
  public void send(Mail mail) {
    Long tenantId = null;
    try {
      var session =
          TenantContext.supplyAcrossTenants(() -> sessions.findById(mail.sessionId())).orElse(null);
      if (session == null || !wantsAppointmentMail(session.getUser())) {
        return;
      }
      // A conversation from before the tenants is the legacy tenant, as in
      // SessionAppointmentService.
      tenantId = session.getTenantId() == null ? LEGACY_TENANT : session.getTenantId();
      if (tenantId <= 0) {
        throw new IllegalStateException("The conversation has no tenant");
      }
      var route = routes.resolve(tenantId);
      if (route.isEmpty()) {
        return;
      }
      var tenant = tenants.getRestrictedTenantDataFresh(tenantId);
      if (tenant == null || !Objects.equals(tenant.getId(), tenantId)) {
        throw new IllegalStateException("The tenant of the conversation is unavailable");
      }
      if (!AskerNotificationChannelPolicy.emailAllowed(session, tenant.getSettings())) {
        return;
      }
      String baseUrl =
          baseUrl(
              multitenancyEnabled ? tenantTemplates.getTenantBaseUrl(tenant) : applicationBaseUrl);
      var tone = renderer.deliveryTone(toneOf(session.getUser()));
      var values =
          new LinkedHashMap<>(
              brandValues.values(branding.resolveNotification(tenantId, baseUrl), tenantId));
      values.put("appUrl", baseUrl);
      values.put("settingsUrl", baseUrl + "/profile/einstellungen");
      values.put("unsubscribeUrl", baseUrl + "/profile/einstellungen/email");
      values.put("appointmentUrl", baseUrl + "/sessions/user/view/session/" + session.getId());
      var start = mail.startTime().atZone(ZoneId.of(zone));
      var locale = Locale.forLanguageTag(tone.directory().substring(0, 2));
      values.put(
          "appointmentDate",
          start.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)));
      values.put("appointmentTime", start.format(DateTimeFormatter.ofPattern("HH:mm z", locale)));
      var email = renderer.render(TEMPLATE, tone, values);
      if (UNRESOLVED.matcher(email.subject()).find()
          || UNRESOLVED.matcher(email.html()).find()
          || UNRESOLVED.matcher(email.text()).find()) {
        throw new IllegalStateException("Absence cancellation template data is incomplete");
      }
      if (!delivery.sendConfirmed(
          tenantId, route.get(), PURPOSE, session.getUser().getEmail(), email)) {
        log.error(
            "Absence cancellation mail was rejected by platform SMTP for tenant {}", tenantId);
      }
    } catch (RuntimeException failure) {
      // No recipient, conversation or time in the log.
      log.error(
          "Absence cancellation mail failed for tenant {}: {}",
          tenantId,
          safeFailureReason(failure));
    }
  }

  private boolean wantsAppointmentMail(User asker) {
    if (asker == null || asker.getDeleteDate() != null) {
      return false;
    }
    var email = asker.getEmail();
    var dummySuffix = identityClientConfig.getEmailDummySuffix();
    return asker.isNotificationsEnabled()
        && deserializeNotificationSettingsOrDefaultIfNull(asker).isAppointmentNotificationEnabled()
        && !isBlank(email)
        && (isBlank(dummySuffix) || !email.endsWith(dummySuffix))
        // Accounts without a lifecycle row keep their established eligibility.
        && lifecycle
            .snapshot(asker.getUserId())
            .map(account -> account.status() == AccountInactivityService.Status.ACTIVE)
            .orElse(true);
  }

  /** The advice seeker's language; German, formal unless they chose otherwise, where none fits. */
  static Tone toneOf(User asker) {
    Tone tone;
    try {
      tone = asker.getLanguageCode() == null ? Tone.DE_FORMAL : Tone.of(asker.getLanguageCode());
    } catch (IllegalArgumentException noTemplateInThatLanguage) {
      tone = Tone.DE_FORMAL;
    }
    return tone == Tone.DE_FORMAL && !asker.isLanguageFormal() ? Tone.DE_INFORMAL : tone;
  }

  private static String baseUrl(String value) {
    if (isBlank(value)) {
      throw new IllegalStateException("Absence cancellation mail app URL is missing");
    }
    URI url = URI.create(value);
    if (!("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
        || url.getHost() == null
        || url.getUserInfo() != null
        || url.getQuery() != null
        || url.getFragment() != null) {
      throw new IllegalStateException("Absence cancellation mail app URL is invalid");
    }
    return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
  }
}
