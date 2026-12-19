package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * ORISO-Frontend#2974, "Sofort absagen + Mail" (19 Dec 2026): the counsellor learns by e-mail that
 * an appointment no longer takes place, without the advice seeker, the date or the time.
 */
class SeekerChatDeletionCancellationMailSenderTest {

  private static final long TENANT = 40L;
  private static final String BASE_URL = "https://tenant.example.test";
  private static final String COUNSELLOR = "counsellor-1";

  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final IdentityClientConfig identity = mock(IdentityClientConfig.class);
  private final TenantSystemEmailRouteService routes = mock(TenantSystemEmailRouteService.class);
  private final TenantSystemEmailDelivery delivery = mock(TenantSystemEmailDelivery.class);
  private final TenantService tenants = mock(TenantService.class);
  private final TenantTemplateSupplier tenantUrls = mock(TenantTemplateSupplier.class);
  private final EmailBrandingResolver branding = mock(EmailBrandingResolver.class);
  private final TenantEmailBrandValues brandValues = mock(TenantEmailBrandValues.class);
  private final TenantSystemEmailRouteService.Route route =
      new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.OWN, "#123456");
  private final SeekerChatDeletionCancellationMailSender sender =
      new SeekerChatDeletionCancellationMailSender(
          consultants,
          identity,
          routes,
          delivery,
          tenants,
          tenantUrls,
          branding,
          brandValues,
          new OrisoEmailRenderer(true));
  private final SeekerChatDeletionCancellationMailSender.Mail mail =
      new SeekerChatDeletionCancellationMailSender.Mail(COUNSELLOR);
  private Consultant counsellor;

  @BeforeEach
  void setUp() {
    counsellor = new Consultant();
    counsellor.setId(COUNSELLOR);
    counsellor.setTenantId(TENANT);
    counsellor.setEmail("counsellor@example.test");
    counsellor.setNotificationsEnabled(true);
    counsellor.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    counsellor.setLanguageCode(LanguageCode.de);
    counsellor.setLanguageFormal(true);
    when(consultants.findByIdAndDeleteDateIsNull(COUNSELLOR)).thenReturn(Optional.of(counsellor));
    when(identity.getEmailDummySuffix()).thenReturn("@dummy.example.test");
    when(routes.resolve(TENANT)).thenReturn(Optional.of(route));
    var tenant = new RestrictedTenantDTO().id(TENANT).subdomain("tenant");
    when(tenants.getRestrictedTenantDataFresh(TENANT)).thenReturn(tenant);
    when(tenantUrls.getTenantBaseUrl(tenant)).thenReturn(BASE_URL);
    prepareBrand();
    when(delivery.sendConfirmed(anyLong(), any(), any(), any(), any())).thenReturn(true);
  }

  @Test
  void send_Should_tellTheCounsellorTheAppointmentIsOff_withoutDateOrAdviceSeeker() {
    sender.send(mail);

    var sent = ArgumentCaptor.forClass(RenderedEmail.class);
    verify(delivery)
        .sendConfirmed(
            eq(TENANT),
            eq(route),
            eq(SeekerChatDeletionCancellationMailSender.PURPOSE),
            eq("counsellor@example.test"),
            sent.capture());
    var email = sent.getValue();
    assertThat(email.subject()).isEqualTo("Ihr Termin wurde abgesagt");
    assertThat(email.text())
        .contains("Der geplante Termin findet nicht statt.")
        .contains(BASE_URL + "/booking/events")
        .doesNotContain("{{");
    assertThat(email.html()).contains(BASE_URL + "/booking/events").doesNotContain("{{");
  }

  @Test
  void send_Should_respectTheCounsellorsAppointmentMailSwitch() {
    counsellor.setNotificationsSettings("{\"appointmentNotificationEnabled\":false}");

    sender.send(mail);

    verifyNoInteractions(delivery);
  }

  @Test
  void send_Should_sendNothing_When_notificationsAreOffTheAddressIsADummyOrTheCounsellorIsGone() {
    counsellor.setNotificationsEnabled(false);
    sender.send(mail);
    counsellor.setNotificationsEnabled(true);
    counsellor.setEmail("counsellor@dummy.example.test");
    sender.send(mail);
    when(consultants.findByIdAndDeleteDateIsNull(COUNSELLOR)).thenReturn(Optional.empty());
    sender.send(mail);

    verifyNoInteractions(delivery);
  }

  @Test
  void send_Should_sendNothing_When_theTraegerSwitchedSystemMailOff() {
    when(routes.resolve(TENANT)).thenReturn(Optional.empty());

    sender.send(mail);

    verifyNoInteractions(delivery);
  }

  @Test
  void send_Should_logAFailedDelivery_insteadOfThrowing() {
    when(delivery.sendConfirmed(anyLong(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("smtp down"));

    assertThatCode(() -> sender.send(mail)).doesNotThrowAnyException();
  }

  private void prepareBrand() {
    EmailBranding tenantBrand =
        new EmailBranding(
            "Configured Service",
            null,
            "#123456",
            BASE_URL + "/impressum",
            BASE_URL + "/datenschutz");
    when(branding.resolveNotification(TENANT, BASE_URL)).thenReturn(tenantBrand);
    Map<String, String> values = new HashMap<>();
    values.put("platformName", "Configured Service");
    values.put("offeringName", "Configured Service");
    values.put("operatorName", "");
    values.put("logoUrl", "");
    values.put("primaryColor", "#123456");
    values.put("accentColor", "#123456");
    values.put("orgName", "");
    values.put("orgAddress", "");
    values.put("contactLine", "");
    values.put("privacyUrl", BASE_URL + "/datenschutz");
    values.put("imprintUrl", BASE_URL + "/impressum");
    when(brandValues.values(eq(tenantBrand), eq(TENANT))).thenReturn(values);
  }
}
