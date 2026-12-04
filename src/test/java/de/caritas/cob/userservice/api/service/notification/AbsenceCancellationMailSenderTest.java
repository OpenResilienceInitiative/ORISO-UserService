package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Settings;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** ORISO-Frontend#2500: the e-mail to an advice seeker whose appointment an absence cancelled. */
class AbsenceCancellationMailSenderTest {

  private static final long TENANT = 40L;
  private static final long SESSION = 7L;
  private static final String BASE_URL = "https://tenant.example.test";
  private static final String LINK = BASE_URL + "/sessions/user/view/session/" + SESSION;

  private final SessionRepository sessions = mock(SessionRepository.class);
  private final IdentityClientConfig identity = mock(IdentityClientConfig.class);
  private final AccountInactivityService lifecycle = mock(AccountInactivityService.class);
  private final TenantSystemEmailRouteService routes = mock(TenantSystemEmailRouteService.class);
  private final TenantSystemEmailDelivery delivery = mock(TenantSystemEmailDelivery.class);
  private final TenantService tenants = mock(TenantService.class);
  private final TenantTemplateSupplier tenantUrls = mock(TenantTemplateSupplier.class);
  private final EmailBrandingResolver branding = mock(EmailBrandingResolver.class);
  private final TenantEmailBrandValues brandValues = mock(TenantEmailBrandValues.class);
  private final TenantSystemEmailRouteService.Route route =
      new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.OWN, "#123456");
  private final AbsenceCancellationMailSender sender =
      new AbsenceCancellationMailSender(
          sessions,
          identity,
          lifecycle,
          routes,
          delivery,
          tenants,
          tenantUrls,
          branding,
          brandValues,
          new OrisoEmailRenderer(true));
  // 10:00 in Berlin, winter time.
  private final AbsenceCancellationMailSender.Mail mail =
      new AbsenceCancellationMailSender.Mail(SESSION);
  private final RestrictedTenantDTO tenant =
      new RestrictedTenantDTO().id(TENANT).subdomain("tenant");
  private User asker;

  @BeforeEach
  void setUp() {
    asker = new User();
    asker.setUserId("asker");
    asker.setEmail("asker@example.test");
    asker.setNotificationsEnabled(true);
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    asker.setLanguageCode(LanguageCode.de);
    asker.setLanguageFormal(true);
    var session = new Session();
    session.setId(SESSION);
    session.setUser(asker);
    session.setTenantId(TENANT);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    when(sessions.findById(SESSION)).thenReturn(Optional.of(session));
    when(identity.getEmailDummySuffix()).thenReturn("@dummy.example.test");
    when(lifecycle.snapshot("asker")).thenReturn(Optional.empty());
    when(routes.resolve(TENANT)).thenReturn(Optional.of(route));
    when(tenants.getRestrictedTenantDataFresh(TENANT)).thenReturn(tenant);
    when(tenantUrls.getTenantBaseUrl(tenant)).thenReturn(BASE_URL);
    prepareBrand();
    when(delivery.sendConfirmed(anyLong(), any(), any(), any(), any())).thenReturn(true);
  }

  @Test
  void send_Should_TellTheAdviceSeekerWhichAppointmentIsCancelled() {
    sender.send(mail);

    var sent = ArgumentCaptor.forClass(RenderedEmail.class);
    verify(delivery)
        .sendConfirmed(
            eq(TENANT),
            eq(route),
            eq(AbsenceCancellationMailSender.PURPOSE),
            eq("asker@example.test"),
            sent.capture());
    var email = sent.getValue();
    assertThat(email.subject()).isEqualTo("Ihr Termin wurde abgesagt");
    // ORISO-UserService#1874: e-mail is not end-to-end encrypted; no date or time anywhere.
    assertThat(email.text()).contains(LINK).doesNotContain("{{", "2026", "10:00", "Uhrzeit");
    assertThat(email.subject() + email.html()).doesNotContain("2026", "10:00");
    assertThat(email.html()).contains(LINK).doesNotContain("{{");
  }

  @Test
  void send_Should_FillEveryLanguageAndTone() {
    var languages =
        new LanguageCode[] {
          LanguageCode.de,
          LanguageCode.de,
          LanguageCode.en,
          LanguageCode.fr,
          LanguageCode.ru,
          LanguageCode.ti,
          LanguageCode.tr
        };
    for (int i = 0; i < languages.length; i++) {
      asker.setLanguageCode(languages[i]);
      asker.setLanguageFormal(i != 1);
      sender.send(mail);
    }

    var sent = ArgumentCaptor.forClass(RenderedEmail.class);
    verify(delivery, times(languages.length))
        .sendConfirmed(anyLong(), any(), any(), any(), sent.capture());
    assertThat(sent.getAllValues())
        .allSatisfy(
            email -> {
              assertThat(email.text()).contains(LINK).doesNotContain("{{", "10:00");
              assertThat(email.html()).contains(LINK).doesNotContain("{{");
            })
        .extracting(RenderedEmail::subject)
        .doesNotHaveDuplicates();
    asker.setLanguageCode(LanguageCode.ar);
    assertThat(AbsenceCancellationMailSender.toneOf(asker))
        .as("a language without templates falls back to German")
        .isEqualTo(OrisoEmailRenderer.Tone.DE_FORMAL);
  }

  @Test
  void send_Should_SendNothing_When_TheAdviceSeekerTurnedAppointmentMailsOff() {
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":false}");
    sender.send(mail);
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    asker.setNotificationsEnabled(false);
    sender.send(mail);

    verifyNoInteractions(delivery);
  }

  @Test
  void send_Should_SendNothing_ToADummyAddressOrAnAccountThatIsNotActive() {
    asker.setEmail("asker@dummy.example.test");
    sender.send(mail);
    asker.setEmail("asker@example.test");
    when(lifecycle.snapshot("asker"))
        .thenReturn(
            Optional.of(
                new AccountInactivityService.Snapshot(
                    "asker",
                    TENANT,
                    6,
                    1,
                    null,
                    null,
                    AccountInactivityService.Status.SUSPENDED,
                    0,
                    null)));
    sender.send(mail);

    verifyNoInteractions(delivery);
  }

  @Test
  void send_Should_SendNothing_When_TheTraegerDoesNotMailAdviceSeekersOrSwitchedSystemMailOff() {
    tenant.settings(new Settings().featureAskerEmailEnabled(false));
    sender.send(mail);
    tenant.settings(null);
    when(routes.resolve(TENANT)).thenReturn(Optional.empty());
    sender.send(mail);

    verifyNoInteractions(delivery);
  }

  @Test
  void send_Should_UseTheLegacyTenant_ForAConversationWithoutTenantId() {
    var legacy = new Session();
    legacy.setId(SESSION);
    legacy.setUser(asker);
    legacy.setConversationType(ConversationType.AGENCY_COUNSELLING);
    when(sessions.findById(SESSION)).thenReturn(Optional.of(legacy));
    var legacyTenant = new RestrictedTenantDTO().id(1L).subdomain("legacy");
    when(routes.resolve(1L)).thenReturn(Optional.of(route));
    when(tenants.getRestrictedTenantDataFresh(1L)).thenReturn(legacyTenant);
    when(tenantUrls.getTenantBaseUrl(legacyTenant)).thenReturn(BASE_URL);

    sender.send(mail);

    verify(delivery)
        .sendConfirmed(
            eq(1L),
            eq(route),
            eq(AbsenceCancellationMailSender.PURPOSE),
            eq("asker@example.test"),
            any());
  }

  @Test
  void send_Should_LogAFailedDelivery_InsteadOfThrowing() {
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
    when(branding.resolveNotification(anyLong(), eq(BASE_URL))).thenReturn(tenantBrand);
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
    when(brandValues.values(eq(tenantBrand), anyLong())).thenReturn(values);
  }
}
