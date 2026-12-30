package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.PersonalReminder;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailDelivery;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailRouteService;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Settings;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

/** #1844: every silent exit of {@link ReminderMail#prepare} leaves one reason in the log. */
class ReminderMailSkipReasonTest {

  private static final long TENANT = 7L;
  private static final long REMINDER = 4242L;
  private static final String ADDRESS = "counsellor@example.org";
  private static final String DUMMY = "@dummy.example";
  private static final String APPOINTMENTS_ON = "{\"appointmentNotificationEnabled\":true}";

  private final TenantService tenants = mock(TenantService.class);
  private final TenantSystemEmailRouteService routes = mock(TenantSystemEmailRouteService.class);
  private final IdentityClientConfig identity = mock(IdentityClientConfig.class);
  private final TenantTemplateSupplier urls = mock(TenantTemplateSupplier.class);
  private final EmailBrandingResolver branding = mock(EmailBrandingResolver.class);
  private final TenantEmailBrandValues brandValues = mock(TenantEmailBrandValues.class);
  private final ReminderMail mail =
      new ReminderMail(
          tenants,
          routes,
          mock(TenantSystemEmailDelivery.class),
          urls,
          identity,
          branding,
          brandValues,
          new OrisoEmailRenderer());

  private final ListAppender<ILoggingEvent> events = new ListAppender<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(ReminderMail.class);

  private Consultant consultant;
  private User asker;
  private Session session;
  private PersonalReminder reminder;

  @BeforeEach
  void setUp() {
    events.start();
    logger.addAppender(events);
    logger.setLevel(Level.INFO);
    ReflectionTestUtils.setField(mail, "multitenancy", true);
    when(identity.getEmailDummySuffix()).thenReturn(DUMMY);
    when(urls.getTenantBaseUrl(org.mockito.ArgumentMatchers.any()))
        .thenReturn("https://tenant.example.org");
    when(routes.resolve(anyLong()))
        .thenReturn(
            Optional.of(
                new TenantSystemEmailRouteService.Route(
                    TenantSystemEmailRouteService.Mode.PLATFORM, null)));
    when(tenants.getRestrictedTenantDataFresh(TENANT))
        .thenReturn(new RestrictedTenantDTO().id(TENANT).settings(new Settings()));
    givenBrand();

    consultant = new Consultant();
    consultant.setEmail(ADDRESS);
    consultant.setNotificationsEnabled(true);
    consultant.setNotificationsSettings(APPOINTMENTS_ON);
    asker = new User();
    asker.setEmail("asker@example.org");
    asker.setNotificationsEnabled(true);
    asker.setNotificationsSettings(APPOINTMENTS_ON);
    session = new Session();
    session.setId(105L);
    session.setTenantId(TENANT);
    session.setConsultant(consultant);
    session.setUser(asker);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    reminder = new PersonalReminder();
    reminder.setId(REMINDER);
    reminder.setAppointment(appointment);
  }

  private void givenBrand() {
    var values = new java.util.LinkedHashMap<String, String>();
    values.put("orgName", "Testtraeger");
    values.put("orgAddress", "Teststrasse 1");
    values.put("contactLine", "kontakt@example.org");
    values.put("operatorName", "Testtraeger");
    values.put("platformName", "Testberatung");
    values.put("primaryColor", "#0f3b8f");
    values.put("accentColor", "#0f3b8f");
    values.put("logoCell", "");
    values.put("logoUrl", "https://tenant.example.org/logo.png");
    values.put("logoHeaderClass", "");
    values.put("logoWordmarkClass", "");
    values.put("privacyUrl", "https://tenant.example.org/datenschutz");
    values.put("imprintUrl", "https://tenant.example.org/impressum");
    when(brandValues.values(
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
        .thenReturn(values);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(events);
  }

  private ReminderMail.Prepared prepare(boolean forConsultant) {
    return mail.prepare(reminder, TENANT, forConsultant, "/sessions/x");
  }

  private List<String> lines() {
    return events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  private void assertSkippedWith(String reason) {
    assertThat(lines()).hasSize(1);
    var line = lines().getFirst();
    assertThat(line)
        .contains("reason=" + reason)
        .contains("reminderId=" + REMINDER)
        .contains("tenantId=" + TENANT)
        .doesNotContain("@")
        .doesNotContain("example");
    assertThat(events.list.getFirst().getLevel()).isEqualTo(Level.INFO);
  }

  @Test
  void logsNoAddress() {
    consultant.setEmail(" ");
    assertThat(prepare(true)).isNull();
    assertSkippedWith("NO_ADDRESS");
  }

  @Test
  void logsDummyAddress() {
    consultant.setEmail("someone" + DUMMY);
    assertThat(prepare(true)).isNull();
    assertSkippedWith("DUMMY_ADDRESS");
  }

  @Test
  void logsNotificationsOff() {
    consultant.setNotificationsEnabled(false);
    assertThat(prepare(true)).isNull();
    assertSkippedWith("NOTIFICATIONS_OFF");
  }

  @Test
  void logsAppointmentNotificationsOff() {
    consultant.setNotificationsSettings("{\"appointmentNotificationEnabled\":false}");
    assertThat(prepare(true)).isNull();
    assertSkippedWith("APPOINTMENT_NOTIFICATIONS_OFF");
  }

  @Test
  void logsTenantNotificationEmailsOff() {
    when(routes.resolve(anyLong())).thenReturn(Optional.empty());
    assertThat(prepare(true)).isNull();
    assertSkippedWith("TENANT_NOTIFICATION_EMAILS_OFF");
  }

  @Test
  void logsTenantUnavailable() {
    when(tenants.getRestrictedTenantDataFresh(TENANT)).thenReturn(null);
    assertThat(prepare(true)).isNull();
    assertSkippedWith("TENANT_UNAVAILABLE");
  }

  @Test
  void logsAskerPolicyDenied() {
    when(tenants.getRestrictedTenantDataFresh(TENANT))
        .thenReturn(
            new RestrictedTenantDTO()
                .id(TENANT)
                .settings(new Settings().featureAskerEmailEnabled(false)));
    assertThat(prepare(false)).isNull();
    assertSkippedWith("ASKER_POLICY_DENIED");
  }

  @Test
  void logsTheSameSkipOnlyOncePerReminder() {
    when(routes.resolve(anyLong())).thenReturn(Optional.empty());
    prepare(true);
    prepare(true);
    prepare(true);
    assertSkippedWith("TENANT_NOTIFICATION_EMAILS_OFF");
  }

  @Test
  void logsAgainWhenTheReasonChanges() {
    when(routes.resolve(anyLong())).thenReturn(Optional.empty());
    prepare(true);
    consultant.setNotificationsEnabled(false);
    prepare(true);
    assertThat(lines())
        .hasSize(2)
        .anyMatch(l -> l.contains("reason=TENANT_NOTIFICATION_EMAILS_OFF"))
        .anyMatch(l -> l.contains("reason=NOTIFICATIONS_OFF"));
  }

  @Test
  void reminderCarriesTheSharedMailDesignWithFooterLinks() {
    var content = prepare(false).content();

    assertThat(content.subject()).isEqualTo("Erinnerung an deinen Termin");
    assertThat(content.html()).contains("<table").contains("https://tenant.example.org/sessions/x");
    assertThat(content.text())
        .contains("https://tenant.example.org/sessions/x")
        .contains("https://tenant.example.org/impressum")
        .contains("https://tenant.example.org/datenschutz")
        .contains(
            "https://tenant.example.org/profile/einstellungen/email"
                + "?mail=selbsthilfe-termin-erinnerung-teilnahme")
        .doesNotContain("{{");
  }

  @Test
  void counsellorReminderLinksToTheCounsellorSwitch() {
    consultant.setLanguageCode(LanguageCode.en);
    consultant.setLanguageFormal(true);

    var content = prepare(true).content();

    assertThat(content.text())
        .contains("?mail=selbsthilfe-termin-erinnerung-beratung")
        .doesNotContain("{{");
  }

  @Test
  void languageWithoutTemplatesStillGetsTheGermanReminder() {
    asker.setLanguageCode(LanguageCode.es);

    assertThat(prepare(false).content().subject()).isEqualTo("Erinnerung an deinen Termin");
  }

  @Test
  void logsNothingWhenTheMailIsPrepared() {
    assertThat(prepare(true)).isNotNull();
    assertThat(lines()).isEmpty();
  }
}
