package de.caritas.cob.userservice.api.service.notification;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsOrDefaultIfNull;
import static de.caritas.cob.userservice.api.service.helper.MailService.safeFailureReason;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * ORISO-Frontend#2974, "Sofort absagen + Mail" (19 Dec 2026): tells the counsellor by e-mail that
 * appointments of a chat no longer take place, because the advice seeker deleted the chat. It is
 * the counsellor's cancellation mail of a group date (template {@code
 * selbsthilfe-termin-abgesagt-beratung}), sent once the cancellation is committed, through the
 * Träger's mail route, and only to a counsellor who keeps appointment mails on. It names neither
 * the advice seeker nor a date or time (ORISO-UserService#1874) and links to the counsellor's
 * calendar. A mail that fails is logged without the recipient; the cancellation stays.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SeekerChatDeletionCancellationMailSender {

  /** One mail for the counsellor of the chat, however many appointments it cancelled. */
  public record Mail(String consultantId) {}

  static final String TEMPLATE = "selbsthilfe-termin-abgesagt-beratung";

  /** TenantService tells purposes apart only as notification or not; this is the same mail. */
  static final TenantSystemEmailDelivery.Purpose PURPOSE =
      TenantSystemEmailDelivery.Purpose.SELF_HELP_APPOINTMENT_CANCELLED;

  private static final Pattern UNRESOLVED = Pattern.compile("\\{\\{\\s*[\\w.]+\\s*}}");

  private final ConsultantRepository consultants;
  private final IdentityClientConfig identityClientConfig;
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

  @Async
  @TransactionalEventListener
  public void send(Mail mail) {
    Long tenantId = null;
    try {
      var counsellor =
          TenantContext.supplyAcrossTenants(
                  () -> consultants.findByIdAndDeleteDateIsNull(mail.consultantId()))
              .orElse(null);
      if (counsellor == null || !wantsAppointmentMail(counsellor)) {
        return;
      }
      tenantId = counsellor.getTenantId();
      if (tenantId == null || tenantId <= 0) {
        throw new IllegalStateException("The counsellor has no tenant");
      }
      var route = routes.resolve(tenantId);
      if (route.isEmpty()) {
        return;
      }
      var tenant = tenants.getRestrictedTenantDataFresh(tenantId);
      if (tenant == null || !Objects.equals(tenant.getId(), tenantId)) {
        throw new IllegalStateException("The tenant of the counsellor is unavailable");
      }
      String baseUrl =
          baseUrl(
              multitenancyEnabled ? tenantTemplates.getTenantBaseUrl(tenant) : applicationBaseUrl);
      var tone = renderer.deliveryTone(CalendarMoveProposalMailSender.toneOf(counsellor));
      var values =
          new LinkedHashMap<>(
              brandValues.values(branding.resolveNotification(tenantId, baseUrl), tenantId));
      values.put("appUrl", baseUrl);
      values.put("settingsUrl", baseUrl + "/profile/einstellungen");
      values.put("unsubscribeUrl", baseUrl + "/profile/einstellungen/email");
      // The chat is archived for deletion; the calendar shows the appointment as cancelled.
      values.put("appointmentUrl", baseUrl + "/booking/events");
      var email = renderer.render(TEMPLATE, tone, values);
      if (UNRESOLVED.matcher(email.subject()).find()
          || UNRESOLVED.matcher(email.html()).find()
          || UNRESOLVED.matcher(email.text()).find()) {
        throw new IllegalStateException("Cancellation template data is incomplete");
      }
      if (!delivery.sendConfirmed(tenantId, route.get(), PURPOSE, counsellor.getEmail(), email)) {
        log.error("Cancellation mail was rejected by platform SMTP for tenant {}", tenantId);
      }
    } catch (RuntimeException failure) {
      // No recipient and no time in the log.
      log.error(
          "Cancellation mail after a chat deletion failed for tenant {}: {}",
          tenantId,
          safeFailureReason(failure));
    }
  }

  private boolean wantsAppointmentMail(Consultant consultant) {
    var email = consultant.getEmail();
    var dummySuffix = identityClientConfig.getEmailDummySuffix();
    return consultant.isNotificationsEnabled()
        && deserializeNotificationSettingsOrDefaultIfNull(consultant)
            .isAppointmentNotificationEnabled()
        && !isBlank(email)
        && (isBlank(dummySuffix) || !email.endsWith(dummySuffix));
  }

  private static String baseUrl(String value) {
    if (isBlank(value)) {
      throw new IllegalStateException("Cancellation mail app URL is missing");
    }
    URI url = URI.create(value);
    if (!("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
        || url.getHost() == null
        || url.getUserInfo() != null
        || url.getQuery() != null
        || url.getFragment() != null) {
      throw new IllegalStateException("Cancellation mail app URL is invalid");
    }
    return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
  }
}
