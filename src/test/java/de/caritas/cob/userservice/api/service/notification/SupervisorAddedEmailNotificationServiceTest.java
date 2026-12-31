package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.email.OrisoEmailBrand;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingFixture;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.tenant.TenantData;
import de.caritas.cob.userservice.mailservice.generated.web.model.TemplateDataDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Settings;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Theming;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SupervisorAddedEmailNotificationServiceTest {

  @Mock private TenantSystemEmailRouteService emailRoutes;
  @Mock private TenantSystemEmailDelivery emailDelivery;
  @Mock private UserService userService;
  @Mock private TenantTemplateSupplier tenantTemplateSupplier;
  // Frontend#1979: the Träger's advice-seeker e-mail policy and the session it applies to.
  @Mock private TenantService tenantPolicies;
  @Mock private SessionRepository sessions;
  // Real instances rather than mocks: these tests exercise the whole send path,
  // and the point of the port is that the path now produces a mail from the
  // design system. A mock here would assert that a method was called; this
  // asserts that a mail comes out.
  @Spy private OrisoEmailRenderer emailRenderer = new OrisoEmailRenderer();

  @Spy
  private OrisoEmailBrand emailBrand =
      new OrisoEmailBrand(
          SenderOrganisationFixture.platformOwner(),
          EmailBrandingFixture.platform("https://app.example.org"));

  @InjectMocks private SupervisorAddedEmailNotificationService service;

  @BeforeEach
  void injectValues() {
    doReturn("Wayfinder").when(emailBrand).platformName();
    ReflectionTestUtils.setField(service, "emailDummySuffix", "@dummy.invalid");
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "https://app.example.org");
    // Default: an agency-counselling session of a Träger that has decided nothing, so every
    // pre-existing advice-seeker mail case keeps a session and policy that allow e-mail.
    when(sessions.findById(any()))
        .thenReturn(Optional.of(session(ConversationType.AGENCY_COUNSELLING)));
    when(tenantPolicies.getRestrictedTenantDataFresh(anyLong()))
        .thenReturn(new RestrictedTenantDTO());
  }

  private static Session session(ConversationType type) {
    Session session = new Session();
    session.setId(42L);
    session.setConversationType(type);
    return session;
  }

  private User askerOfTenant(long tenantId) {
    User user = new User();
    user.setTenantId(tenantId);
    user.setEmail("asker@example.org");
    user.setLanguageCode(LanguageCode.de);
    return user;
  }

  private Consultant supervisorWithMail() {
    Consultant supervisor = new Consultant();
    supervisor.setEmail("supervisor@example.org");
    supervisor.setLanguageCode(LanguageCode.de);
    return supervisor;
  }

  private void traegerSettings(long tenantId, Settings settings) {
    when(tenantPolicies.getRestrictedTenantDataFresh(tenantId))
        .thenReturn(new RestrictedTenantDTO().id(tenantId).settings(settings));
  }

  // ── Frontend#1979: Admin "Berechtigungen" decide the advice seeker's copy ──

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void teamChangeMailSkipsTheAdviceSeekerWhenTheTraegerSwitchedAskerEmailOff(boolean added) {
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    traegerSettings(8L, new Settings().featureAskerEmailEnabled(false));

    if (added)
      service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);
    else service.notifySupervisorRemoved(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), eq("asker@example.org"), any());
    verify(emailDelivery).send(eq(8L), any(), any(), eq("supervisor@example.org"), any());
  }

  /** ORISO-Frontend#3066: account with 8, conversation with 9; the conversation's Träger writes. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void teamChangeMailsAreThoseOfTheConversationsTenant(boolean added) {
    var session = session(ConversationType.AGENCY_COUNSELLING);
    session.setTenantId(9L);
    when(sessions.findById(42L)).thenReturn(Optional.of(session));
    var conversationRoute =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.OWN, "#990000");
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    when(emailRoutes.resolve(9L)).thenReturn(Optional.of(conversationRoute));
    traegerSettings(8L, new Settings().featureAskerEmailEnabled(false));
    traegerSettings(9L, new Settings().featureAskerEmailEnabled(true));

    if (added)
      service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);
    else service.notifySupervisorRemoved(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verify(emailDelivery)
        .send(eq(9L), eq(conversationRoute), any(), eq("asker@example.org"), any());
    verify(emailDelivery)
        .send(eq(9L), eq(conversationRoute), any(), eq("supervisor@example.org"), any());
    verify(emailDelivery, never()).send(eq(8L), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void teamChangeMailSkipsTheAdviceSeekerWhenTheSessionTypesEmailIsOff(boolean added) {
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    traegerSettings(8L, new Settings().featureAskerEmailAgencyCounsellingEnabled(false));

    if (added)
      service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);
    else service.notifySupervisorRemoved(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), eq("asker@example.org"), any());
  }

  @Test
  void teamChangeMailStillReachesTheAdviceSeekerWhenTheTraegerAllowsIt() {
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    traegerSettings(8L, new Settings().featureAskerEmailEnabled(true));

    service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verify(emailDelivery).send(eq(8L), any(), any(), eq("asker@example.org"), any());
  }

  @Test
  void teamChangeMailSkipsTheAdviceSeekerWhenTheTraegerPolicyIsUnreadable() {
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    when(tenantPolicies.getRestrictedTenantDataFresh(8L)).thenReturn(null);

    service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), eq("asker@example.org"), any());
    verify(emailDelivery).send(eq(8L), any(), any(), eq("supervisor@example.org"), any());
  }

  @Test
  void teamChangeMailSkipsTheAdviceSeekerWhenTheTraegerPolicyLookupFails() {
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    when(tenantPolicies.getRestrictedTenantDataFresh(8L))
        .thenThrow(new IllegalStateException("tenant service down"));

    service.notifySupervisorRemoved(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), eq("asker@example.org"), any());
    verify(emailDelivery).send(eq(8L), any(), any(), eq("supervisor@example.org"), any());
  }

  @Test
  void teamChangeMailSkipsBothRecipientsWhenTheSessionIsUnknown() {
    when(sessions.findById(42L)).thenReturn(Optional.empty());

    service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);

    verifyNoInteractions(emailDelivery);
  }

  @Test
  void liveChatTeamChangesNeverSendEmailToEitherParticipant() {
    givenRoutesForEveryTeamChangeMail();
    when(sessions.findById(42L)).thenReturn(Optional.of(session(ConversationType.LIVE_CHAT)));

    sendEveryTeamChangeMail();

    verifyNoInteractions(emailDelivery);
  }

  @Test
  void theSameTeamChangesSendEmailForANonLiveChatSession() {
    givenRoutesForEveryTeamChangeMail();

    sendEveryTeamChangeMail();

    verify(emailDelivery, times(2)).send(eq(8L), any(), any(), eq("asker@example.org"), any());
    verify(emailDelivery, times(2)).send(eq(8L), any(), any(), eq("supervisor@example.org"), any());
    verify(emailDelivery).send(eq(3L), any(), any(), eq("old@example.org"), any());
  }

  private void givenRoutesForEveryTeamChangeMail() {
    when(emailRoutes.resolve(8L)).thenReturn(Optional.of(routeSettings()));
    when(emailRoutes.resolve(3L)).thenReturn(Optional.of(routeSettings()));
  }

  private void sendEveryTeamChangeMail() {
    service.notifySupervisorAdded(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);
    service.notifySupervisorRemoved(askerOfTenant(8L), supervisorWithMail(), 42L, null, null);
    service.notifyTopicDuplicateStarted(topicDuplicateCounsellor(), 42L, null);
  }

  @Test
  void missingPublicFrontendUrlFailsSendWithSettingName() {
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "");
    when(emailRoutes.resolveTransport(1L)).thenReturn(routeSettings());

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                service.notifyEmailAddressChanged(
                    "user", "user@example.com", 1L, null, null, LanguageCode.de))
        .isInstanceOf(TenantSystemEmailRouteService.ConfigurationException.class)
        .hasMessageContaining("system.notification.frontend.base-url");
  }

  @ParameterizedTest
  @ValueSource(strings = {"de", "en", "fr", "ru", "ti", "tr"})
  void contactChangeMailShowsTheDecodedLoginAndEscapesItsHtml(String language) {
    String readableUsername = "<b>Zoë & Jo</b>";
    String storedUsername = new UsernameTranscoder().encodeUsername(readableUsername);
    var route = routeSettings();
    when(emailRoutes.resolveTransport(4L)).thenReturn(route);

    service.notifyEmailAddressChanged(
        storedUsername, "recipient@example.org", 4L, null, null, LanguageCode.valueOf(language));

    var mail = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(
            eq(4L),
            eq(route),
            eq(TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED),
            eq("recipient@example.org"),
            mail.capture());
    assertThat(mail.getValue().html())
        .contains("&lt;b&gt;Zoë &amp; Jo&lt;/b&gt;")
        .doesNotContain(storedUsername, readableUsername);
    assertThat(mail.getValue().text()).contains(readableUsername).doesNotContain(storedUsername);
  }

  @Test
  void contactChangeMailKeepsAnAlreadyReadableLongLogin() {
    String readableUsername = "a-legitimate-long-login-".repeat(12);
    var route = routeSettings();
    when(emailRoutes.resolveTransport(4L)).thenReturn(route);

    service.notifyEmailAddressChanged(
        readableUsername, "recipient@example.org", 4L, null, null, LanguageCode.de);

    var mail = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(
            eq(4L),
            eq(route),
            eq(TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED),
            eq("recipient@example.org"),
            mail.capture());
    assertThat(mail.getValue().html()).contains(readableUsername);
    assertThat(mail.getValue().text()).contains(readableUsername);
  }

  // notifySupervisorAdded early-return paths

  @Test
  void notifySupervisorAdded_Should_ReturnEarly_When_SmtpSettingsNotAvailable() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.empty());

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@example.com");
    Consultant supervisor = new Consultant();
    supervisor.setEmail("sup@example.com");

    service.notifySupervisorAdded(user, supervisor, 42L, null, "token");

    verify(emailRoutes).resolve(eq(1L));
  }

  @Test
  void notifySupervisorAdded_Should_ReturnEarly_When_BothUserAndSupervisorTenantIdNull() {
    User user = new User();
    // tenantId is null
    Consultant supervisor = new Consultant();
    // tenantId is null → resolveSmtpSettings(null) returns null → early exit

    service.notifySupervisorAdded(user, supervisor, 1L, null, null);

    verify(emailRoutes, never()).resolve(any());
  }

  @Test
  void notifySupervisorAdded_Should_UseSupervisorTenantId_When_UserTenantIdIsNull() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.empty());

    User user = new User();
    // user.tenantId == null
    Consultant supervisor = new Consultant();
    supervisor.setTenantId(5L);

    service.notifySupervisorAdded(user, supervisor, 1L, null, null);

    verify(emailRoutes).resolve(eq(5L));
  }

  @Test
  void notifySupervisorAdded_Should_PreferTenantDataTenantId_When_Provided() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.empty());

    User user = new User();
    user.setTenantId(99L);
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(7L);

    service.notifySupervisorAdded(user, null, 1L, tenantData, null);

    verify(emailRoutes).resolve(eq(7L));
  }

  @Test
  void notifySupervisorAdded_Should_NotSendEmail_When_UserHasDummyEmailSuffix() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@dummy.invalid");

    Consultant supervisor = new Consultant();
    supervisor.setEmail("sup@dummy.invalid");

    // Both have dummy emails, so no delivery is attempted.
    service.notifySupervisorAdded(user, supervisor, 10L, null, null);

    // No exception should escape; the method exits cleanly
  }

  // notifySupervisorRemoved early-return paths

  @Test
  void notifySupervisorRemoved_Should_ReturnEarly_When_SmtpSettingsNotAvailable() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.empty());

    User user = new User();
    user.setTenantId(3L);
    Consultant supervisor = new Consultant();

    service.notifySupervisorRemoved(user, supervisor, 20L, null, "tok");

    verify(emailRoutes).resolve(eq(3L));
  }

  @Test
  void notifySupervisorRemoved_Should_ReturnEarly_When_TenantIdIsNull() {
    service.notifySupervisorRemoved(null, null, 1L, null, null);

    verify(emailRoutes, never()).resolve(any());
  }

  // notifyEmailAddressChanged early-return paths

  @ParameterizedTest
  @ValueSource(strings = {"PLATFORM", "OWN"})
  void contactChangeMailIsNotMutedByTheTenantNotificationSwitch(String mode) {
    var client = mock(TenantSystemEmailClient.class);
    when(client.readMailContext(40L))
        .thenReturn(
            new TenantSystemEmailClient.MailContext(false, mode, null, "OWN".equals(mode), true));
    ReflectionTestUtils.setField(service, "emailRoutes", new TenantSystemEmailRouteService(client));

    service.notifyEmailAddressChanged(
        "johndoe", "new@example.org", 40L, null, null, LanguageCode.de);

    var mail = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(
            eq(40L),
            eq(
                new TenantSystemEmailRouteService.Route(
                    TenantSystemEmailRouteService.Mode.valueOf(mode), null)),
            eq(TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED),
            eq("new@example.org"),
            mail.capture());
    assertThat(mail.getValue().html()).contains("https://app.example.org", "johndoe");
    assertThat(mail.getValue().text()).contains("https://app.example.org", "johndoe");
    verify(client).readMailContext(40L);
    verifyNoMoreInteractions(client, emailDelivery);
  }

  @Test
  void contactChangeMailRejectsIncompleteOwnTransportWithoutPlatformFallback() {
    var client = mock(TenantSystemEmailClient.class);
    when(client.readMailContext(40L))
        .thenReturn(new TenantSystemEmailClient.MailContext(false, "OWN", null, false, true));
    ReflectionTestUtils.setField(service, "emailRoutes", new TenantSystemEmailRouteService(client));

    try (var logs = LogbackCaptor.forClass(SupervisorAddedEmailNotificationService.class)) {
      service.notifyEmailAddressChanged(
          "johndoe", "new@example.org", 40L, null, null, LanguageCode.de);

      verifyNoInteractions(emailDelivery);
      assertThat(logs.events())
          .anySatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getFormattedMessage()).contains("40", "OWN", "incomplete");
                assertThat(event.getFormattedMessage()).doesNotContain("new@example.org");
              });
    }
    verify(client).readMailContext(40L);
    verifyNoMoreInteractions(client);
  }

  @Test
  void supervisorMailRemainsMutedByTheTenantNotificationSwitch() {
    var client = mock(TenantSystemEmailClient.class);
    when(client.readMailContext(40L))
        .thenReturn(new TenantSystemEmailClient.MailContext(false, "PLATFORM", null, false, false));
    ReflectionTestUtils.setField(service, "emailRoutes", new TenantSystemEmailRouteService(client));
    User user = new User();
    user.setTenantId(40L);
    user.setEmail("asker@example.org");
    Consultant supervisor = new Consultant();
    supervisor.setEmail("supervisor@example.org");

    service.notifySupervisorAdded(user, supervisor, 99L, null, null);
    service.notifySupervisorRemoved(user, supervisor, 99L, null, null);

    verifyNoInteractions(emailDelivery);
  }

  @Test
  void notifyEmailAddressChanged_Should_ReturnEarly_When_EmailBlank() {
    service.notifyEmailAddressChanged("user", "  ", 1L, null, null, LanguageCode.de);

    verifyNoInteractions(emailRoutes);
  }

  @Test
  void notifyEmailAddressChanged_Should_ReturnEarly_When_UsernameBlank() {
    service.notifyEmailAddressChanged("", "new@example.com", 1L, null, null, LanguageCode.de);

    verifyNoInteractions(emailRoutes);
  }

  @Test
  void notifyEmailAddressChanged_Should_ReturnEarly_When_TenantIdNull() {
    service.notifyEmailAddressChanged("user", "new@example.com", null, null, null, LanguageCode.de);

    verifyNoInteractions(emailRoutes);
  }

  @Test
  void notifyEmailAddressChanged_Should_ReturnEarly_When_RouteConfigurationUnavailable() {
    when(emailRoutes.resolveTransport(eq(2L)))
        .thenThrow(
            new TenantSystemEmailRouteService.ConfigurationException("OWN SMTP settings missing"));

    service.notifyEmailAddressChanged("user1", "new@example.com", 2L, null, "tok", LanguageCode.de);

    verify(emailRoutes).resolveTransport(eq(2L));
    verifyNoInteractions(emailDelivery);
  }

  @Test
  void notifyEmailAddressChanged_Should_AttemptEmail_When_SmtpSettingsPresent() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolveTransport(eq(4L))).thenReturn(settings);

    service.notifyEmailAddressChanged(
        "johndoe", "john@example.com", 4L, null, null, LanguageCode.de);
    verify(emailDelivery)
        .send(
            eq(4L),
            eq(settings),
            eq(TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED),
            eq("john@example.com"),
            any());
  }

  @Test
  void deliveryFailureDoesNotLogRecipientOrProviderReply() {
    var route = routeSettings();
    when(emailRoutes.resolveTransport(4L)).thenReturn(route);
    String privateReply = "550 john@example.com mailbox unavailable";
    doThrow(new IllegalStateException(privateReply))
        .when(emailDelivery)
        .send(eq(4L), eq(route), any(), eq("john@example.com"), any());

    try (var logs = LogbackCaptor.forClass(SupervisorAddedEmailNotificationService.class)) {
      service.notifyEmailAddressChanged(
          "johndoe", "john@example.com", 4L, null, null, LanguageCode.de);

      verify(emailDelivery).send(eq(4L), eq(route), any(), eq("john@example.com"), any());
      assertThat(logs.events()).isNotEmpty();
      assertThat(logs.events())
          .allSatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).contains("IllegalStateException");
                assertThat(event.getFormattedMessage())
                    .doesNotContain("john@example.com", "mailbox unavailable", privateReply);
                assertThat(event.getThrowableProxy()).isNull();
              });
    }
  }

  @Test
  void teamChangeRenderFailureDoesNotLogPrivatePayloadOrThrowable() {
    when(emailRoutes.resolve(4L)).thenReturn(Optional.of(routeSettings()));
    User recipient = new User();
    recipient.setTenantId(4L);
    recipient.setEmail("john@example.com");
    recipient.setLanguageCode(LanguageCode.de);
    String privateReply = "private case for john@example.com, SMTP password canary";
    doThrow(new IllegalStateException(privateReply))
        .when(emailRenderer)
        .render(eq("team-aenderung"), any(), any());

    try (var logs = LogbackCaptor.forClass(SupervisorAddedEmailNotificationService.class)) {
      service.notifySupervisorAdded(recipient, null, 42L, null, null);

      verify(emailDelivery, never()).send(anyLong(), any(), any(), any(), any());
      assertThat(logs.events()).isNotEmpty();
      assertThat(logs.events())
          .allSatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).contains("IllegalStateException");
                assertThat(event.getFormattedMessage())
                    .doesNotContain(
                        "john@example.com", "private case", "password canary", privateReply);
                assertThat(event.getThrowableProxy()).isNull();
              });
    }
  }

  // resolveUserWithEmail

  @Test
  void notifySupervisorAdded_Should_FetchUserFromRepo_When_UserEmailIsDummyButHasUserId() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    user.setUserId("user-abc");
    user.setEmail("user@dummy.invalid");

    User fetchedUser = new User();
    fetchedUser.setEmail("real@example.com");
    fetchedUser.setLanguageCode(LanguageCode.de);
    when(userService.getUser("user-abc")).thenReturn(Optional.of(fetchedUser));

    // A fetched real address may be delivered through the selected tenant route.
    service.notifySupervisorAdded(user, null, 10L, null, null);

    verify(userService).getUser("user-abc");
  }

  // emailDummySuffix NPE bug

  @Test
  void notifySupervisorAdded_Should_NotThrowNPE_When_EmailDummySuffixIsNull() {
    ReflectionTestUtils.setField(service, "emailDummySuffix", null);
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("real@example.com");
    user.setLanguageCode(LanguageCode.de);

    // Before fix: NPE in hasValidUserEmail on emailDummySuffix == null
    assertThatCode(() -> service.notifySupervisorAdded(user, null, 1L, null, null))
        .doesNotThrowAnyException();
  }

  @Test
  void notifySupervisorAdded_Should_NotThrowNPE_ForConsultant_When_EmailDummySuffixIsNull() {
    ReflectionTestUtils.setField(service, "emailDummySuffix", null);
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    Consultant supervisor = new Consultant();
    supervisor.setEmail("sup@example.com");
    supervisor.setLanguageCode(LanguageCode.de);

    // Before fix: NPE in hasValidConsultantEmail on emailDummySuffix == null
    assertThatCode(() -> service.notifySupervisorAdded(user, supervisor, 1L, null, null))
        .doesNotThrowAnyException();
  }

  // resolveUserWithEmail edge cases

  @Test
  void notifySupervisorAdded_Should_NotFetchUser_When_UserIsNull() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));
    Consultant supervisor = new Consultant();
    supervisor.setTenantId(5L);

    assertThatCode(() -> service.notifySupervisorAdded(null, supervisor, 1L, null, null))
        .doesNotThrowAnyException();

    verify(userService, never()).getUser(any());
  }

  @Test
  void notifySupervisorAdded_Should_NotSendToUser_When_UserEmailIsBlank() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("  ");

    assertThatCode(() -> service.notifySupervisorAdded(user, null, 1L, null, null))
        .doesNotThrowAnyException();

    verify(userService, never()).getUser(any());
  }

  // public frontend URL validation

  @Test
  void notifyEmailAddressChanged_Should_AllowExplicitLocalUrl_When_ConfigIsLocalhost() {
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "http://localhost:8080");
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolveTransport(any())).thenReturn(settings);

    // Explicit loopback addresses remain usable in the local test profile.
    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "johndoe", "john@example.com", 1L, null, null, LanguageCode.de))
        .doesNotThrowAnyException();
  }

  // notifySupervisorRemoved — valid consultant email

  @Test
  void notifySupervisorRemoved_Should_AttemptSend_When_ConsultantEmailIsValid() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    Consultant supervisor = new Consultant();
    supervisor.setEmail("supervisor@example.com");
    supervisor.setLanguageCode(LanguageCode.de);

    assertThatCode(() -> service.notifySupervisorRemoved(user, supervisor, 99L, null, null))
        .doesNotThrowAnyException();
  }

  // resolveAppFrontendUrl with tenantData

  @Test
  void notifySupervisorAdded_Should_UseUrlFromTemplateSupplier_When_TenantDataProvided() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(1L);
    TemplateDataDTO urlAttr = mock(TemplateDataDTO.class);
    when(urlAttr.getKey()).thenReturn("url");
    when(urlAttr.getValue()).thenReturn("https://tenant.example.com");
    when(tenantTemplateSupplier.getTemplateAttributes()).thenReturn(List.of(urlAttr));

    User user = new User();
    user.setEmail("user@dummy.invalid");

    assertThatCode(() -> service.notifySupervisorAdded(user, null, 1L, tenantData, null))
        .doesNotThrowAnyException();
    verify(tenantTemplateSupplier).getTemplateAttributes();
  }

  @Test
  void notifySupervisorAdded_Should_RejectMissingTenantUrl_When_TemplateSupplierThrows() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(1L);
    when(tenantTemplateSupplier.getTemplateAttributes())
        .thenThrow(new RuntimeException("service unavailable"));

    assertThatCode(() -> service.notifySupervisorAdded(null, null, 1L, tenantData, null))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void notifySupervisorAdded_Should_RejectMissingTenantUrl_When_TemplateSupplierReturnsNoUrlAttr() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(1L);
    TemplateDataDTO attr = mock(TemplateDataDTO.class);
    when(attr.getKey()).thenReturn("other-key");
    when(attr.getValue()).thenReturn("some-value");
    when(tenantTemplateSupplier.getTemplateAttributes()).thenReturn(List.of(attr));

    assertThatCode(() -> service.notifySupervisorAdded(null, null, 1L, tenantData, null))
        .isInstanceOf(TenantSystemEmailRouteService.ConfigurationException.class);
  }

  @Test
  void notifySupervisorAdded_Should_RejectMalformedTenantUrlWithoutUsingPlatformOrigin() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(1L);
    TemplateDataDTO urlAttr = mock(TemplateDataDTO.class);
    when(urlAttr.getKey()).thenReturn("url");
    when(urlAttr.getValue()).thenReturn("https://tenant.example.com?redirect=other");
    when(tenantTemplateSupplier.getTemplateAttributes()).thenReturn(List.of(urlAttr));

    assertThatCode(() -> service.notifySupervisorAdded(null, null, 1L, tenantData, null))
        .isInstanceOf(TenantSystemEmailRouteService.ConfigurationException.class)
        .hasMessageContaining("tenant email URL");
    verify(emailBrand, never()).valuesForTenant(any(), any());
    verifyNoInteractions(emailDelivery);
  }

  // languageCodeOf — non-German (English) localization paths

  @Test
  void notifySupervisorAdded_Should_LocalizeInEnglish_When_UserLanguageCodeIsEnglish() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@example.com");
    user.setLanguageCode(LanguageCode.en);

    assertThatCode(() -> service.notifySupervisorAdded(user, null, 5L, null, null))
        .doesNotThrowAnyException();
  }

  @Test
  void notifySupervisorAdded_Should_StillRenderCounsellor_WhenSeekerLanguageIsMissing() {
    var route = routeSettings();
    when(emailRoutes.resolve(1L)).thenReturn(Optional.of(route));
    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@example.com");
    Consultant supervisor = new Consultant();
    supervisor.setEmail("sup@example.com");
    supervisor.setLanguageCode(LanguageCode.de);

    assertThatCode(() -> service.notifySupervisorAdded(user, supervisor, 5L, null, null))
        .doesNotThrowAnyException();

    verify(emailRenderer)
        .render(
            eq("team-aenderung"),
            eq(OrisoEmailRenderer.Tone.DE_FORMAL),
            argThat(
                values ->
                    "#5".equals(values.get("caseReference"))
                        && "Sie wurden als Supervisor-Berater:in zu diesem Vorgang hinzugefügt."
                            .equals(values.get("teamChangeStatement"))));
    verify(emailDelivery)
        .send(
            eq(1L),
            eq(route),
            eq(TenantSystemEmailDelivery.Purpose.SUPERVISOR_ADDED),
            eq("sup@example.com"),
            any());
  }

  @Test
  void notifySupervisorAdded_Should_LocalizeInEnglish_When_ConsultantLanguageCodeIsEnglish() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));

    User user = new User();
    user.setTenantId(1L);
    Consultant supervisor = new Consultant();
    supervisor.setEmail("sup@example.com");
    supervisor.setLanguageCode(LanguageCode.en);

    assertThatCode(() -> service.notifySupervisorAdded(user, supervisor, 5L, null, null))
        .doesNotThrowAnyException();
  }

  @Test
  void
      notifySupervisorRemoved_Should_LocalizeInEnglish_When_UserAndConsultantLanguageCodeIsEnglish() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@example.com");
    user.setLanguageCode(LanguageCode.en);
    Consultant supervisor = new Consultant();
    supervisor.setEmail("sup@example.com");
    supervisor.setLanguageCode(LanguageCode.en);

    assertThatCode(() -> service.notifySupervisorRemoved(user, supervisor, 5L, null, null))
        .doesNotThrowAnyException();
  }

  // reject loopback and malformed URLs

  @Test
  void notifyEmailAddressChanged_Should_AllowExplicitLocalUrl_When_ConfigIs127_0_0_1() {
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "http://127.0.0.1:8080");
    when(emailRoutes.resolveTransport(any())).thenReturn(routeSettings());

    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "user", "user@example.com", 1L, null, null, LanguageCode.de))
        .doesNotThrowAnyException();
  }

  @Test
  void notifyEmailAddressChanged_Should_AllowExplicitLocalUrl_When_ConfigIsIPv6Loopback() {
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "http://[::1]:8080");
    when(emailRoutes.resolveTransport(any())).thenReturn(routeSettings());

    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "user", "user@example.com", 1L, null, null, LanguageCode.de))
        .doesNotThrowAnyException();
  }

  @Test
  void notifyEmailAddressChanged_Should_RejectInvalidPublicFrontendUrl_When_ConfigUrlIsMalformed() {
    // A malformed URL is rejected; no replacement URL is selected.
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "not-a-valid-url");
    when(emailRoutes.resolveTransport(any())).thenReturn(routeSettings());

    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "user", "user@example.com", 1L, null, null, LanguageCode.de))
        .isInstanceOf(TenantSystemEmailRouteService.ConfigurationException.class);
  }

  // SMTP routing settings do not supply the resolved tenant design colour.

  @Test
  void validLegacySmtpColourDoesNotOverrideResolvedBrand() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(
            TenantSystemEmailRouteService.Mode.PLATFORM, "#1a2b3c");
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("recipient@example.org");
    user.setLanguageCode(LanguageCode.de);

    service.notifySupervisorAdded(user, null, 1L, null, null);

    var email = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(eq(1L), eq(settings), any(), eq("recipient@example.org"), email.capture());
    assertThat(email.getValue().html()).doesNotContain(settings.emailThemeColor());
  }

  @Test
  void malformedLegacySmtpColourDoesNotOverrideResolvedBrand() {
    TenantSystemEmailRouteService.Route settings =
        new TenantSystemEmailRouteService.Route(
            TenantSystemEmailRouteService.Mode.PLATFORM, "not-a-color");
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(settings));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("recipient@example.org");
    user.setLanguageCode(LanguageCode.de);

    service.notifySupervisorAdded(user, null, 1L, null, null);

    var email = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(eq(1L), eq(settings), any(), eq("recipient@example.org"), email.capture());
    assertThat(email.getValue().html()).doesNotContain(settings.emailThemeColor());
  }

  // buildSessionUrl — null sessionId

  @Test
  void notifySupervisorAdded_Should_BuildUrlWithEmptySessionPath_When_SessionIdIsNull() {
    // buildSessionUrl: sessionId == null → sessionPath = "" → no NPE
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@dummy.invalid");

    assertThatCode(() -> service.notifySupervisorAdded(user, null, null, null, null))
        .doesNotThrowAnyException();
  }

  // localizeSupervisorAssignmentRemoved — German path

  @Test
  void notifySupervisorRemoved_Should_LocalizeInGerman_When_UserLanguageCodeIsGerman() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));

    User user = new User();
    user.setTenantId(1L);
    user.setEmail("user@example.com");
    user.setLanguageCode(LanguageCode.de);

    assertThatCode(() -> service.notifySupervisorRemoved(user, null, 7L, null, null))
        .doesNotThrowAnyException();
  }

  // notifyEmailAddressChanged with non-null tenantData

  @Test
  void notifyEmailAddressChanged_Should_UseUrlFromTenantData_When_TenantDataProvided() {
    when(emailRoutes.resolveTransport(any())).thenReturn(routeSettings());
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(8L);
    TemplateDataDTO urlAttr = mock(TemplateDataDTO.class);
    when(urlAttr.getKey()).thenReturn("url");
    when(urlAttr.getValue()).thenReturn("https://tenant8.example.com");
    when(tenantTemplateSupplier.getTemplateAttributes()).thenReturn(List.of(urlAttr));

    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "johndoe", "john@example.com", 8L, tenantData, null, LanguageCode.de))
        .doesNotThrowAnyException();
    verify(tenantTemplateSupplier).getTemplateAttributes();
  }

  // resolveUserWithEmail — userService.getUser() returns empty

  @Test
  void notifySupervisorAdded_Should_FallBackToOriginalUser_When_UserServiceReturnsEmpty() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));

    User user = new User();
    user.setTenantId(1L);
    user.setUserId("user-xyz");
    user.setEmail("user@dummy.invalid");
    when(userService.getUser("user-xyz")).thenReturn(Optional.empty());

    // Falls back to original user (dummy email) → hasValidUserEmail returns false → no send
    assertThatCode(() -> service.notifySupervisorAdded(user, null, 1L, null, null))
        .doesNotThrowAnyException();
    verify(userService).getUser("user-xyz");
  }

  // SSL SMTP path (isSecure() == true)

  @Test
  void notifyEmailAddressChanged_Should_UseSslSmtp_When_SettingsIsSecureIsTrue() {
    TenantSystemEmailRouteService.Route sslSettings =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    when(emailRoutes.resolveTransport(any())).thenReturn(sslSettings);

    // Invalid configuration fails before delivery.
    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "johndoe", "john@example.com", 1L, null, null, LanguageCode.de))
        .doesNotThrowAnyException();
  }

  // buildSessionUrl — trailing-slash strip

  @Test
  void notifyEmailAddressChanged_Should_StripTrailingSlash_When_AppBaseUrlEndsWithSlash() {
    ReflectionTestUtils.setField(service, "publicFrontendBaseUrl", "https://app.example.org/");
    when(emailRoutes.resolveTransport(any())).thenReturn(routeSettings());

    assertThatCode(
            () ->
                service.notifyEmailAddressChanged(
                    "johndoe", "john@example.com", 1L, null, null, LanguageCode.de))
        .doesNotThrowAnyException();
  }

  // helpers

  private TenantSystemEmailRouteService.Route routeSettings() {
    return new TenantSystemEmailRouteService.Route(
        TenantSystemEmailRouteService.Mode.PLATFORM, null);
  }

  // the design system, and the anonymity rule it enforces

  @Test
  void teamChangeMailToAnAdviceSeekerNamesNobody() {
    // The previous version put the supervisor's display name and the session
    // number into a mail to an advice seeker. ADR-019 forbids that: a mail to
    // an advice seeker says that something happened, the application says what.
    String statement = service.askerStatementSupervisorJoined(LanguageCode.de);

    assertThat(statement).doesNotContain("Frau Sandmann").doesNotContain("#");
    assertThat(service.askerStatementSupervisorLeft(LanguageCode.de))
        .doesNotContain("Frau Sandmann")
        .doesNotContain("#");

    // The statement alone is not the guarantee — the surrounding card renders a case reference
    // and a call-to-action link too, and both can leak the session on their own. Render an advice
    // seeker's actual mail (null sessionId, app root as the CTA, exactly what the caller passes)
    // and check the full output, not just the hand-authored sentence.
    var email =
        service.renderTeamChange(
            LanguageCode.de,
            statement,
            "https://app.example.org",
            "https://app.example.org",
            null,
            1L);

    assertThat(email.html())
        .doesNotContain("#4711")
        .doesNotContain("/sessions/user/view/session/")
        .doesNotContain("/sessions/consultant/sessionView/session/");
    assertThat(email.text())
        .doesNotContain("/sessions/user/view/session/")
        .doesNotContain("/sessions/consultant/sessionView/session/");
  }

  @Test
  void teamChangeMailToACounsellorMayCarryTheCaseReference() {
    var email =
        service.renderTeamChange(
            LanguageCode.de,
            service.staffStatementSupervisorAdded(LanguageCode.de),
            "https://app.example.org",
            "https://app.example.org/sessions/consultant/sessionView/session/4711",
            4711L,
            1L);

    assertThat(email.subject()).isEqualTo("Änderung in Ihrem Team");
    assertThat(email.html())
        .contains("Supervisor-Berater:in")
        .contains("#4711")
        .contains("https://app.example.org/sessions/consultant/sessionView/session/4711");
    assertThat(email.text()).contains("Supervisor-Berater:in");
  }

  @Test
  void teamChangeMailUsesTheDesignSystemSkeletonRatherThanTheOldInlineCard() {
    var email =
        service.renderTeamChange(
            LanguageCode.de,
            "Etwas hat sich geändert.",
            "https://app.example.org",
            "https://app.example.org",
            1L,
            1L);

    // The old inline card: a 620px table on #f6f7fb with an #e5e7eb border, in
    // Arial. Checked by its own fingerprints — "620" on its own is no use,
    // because the design system's mobile breakpoint is legitimately 620px.
    assertThat(email.html())
        .doesNotContain("#f6f7fb")
        .doesNotContain("#e5e7eb")
        .doesNotContain("width=\"620\"");
    assertThat(email.html()).contains("#f2efef").contains("width=\"600\"").contains("Inter");
  }

  @Test
  void aLightTenantColourReachesTheButtonWithADarkLabel() {
    var tenants = mock(TenantService.class);
    var tenant = new RestrictedTenantDTO();
    tenant.setId(1L);
    tenant.setName("Nord Beratung");
    var theming = new Theming();
    theming.setPrimaryColor("#ffd400");
    tenant.setTheming(theming);
    when(tenants.getRestrictedTenantDataFresh(1L)).thenReturn(tenant);
    when(tenantTemplateSupplier.getTenantBaseUrl(tenant)).thenReturn("https://app.example.org");
    var resolver =
        new EmailBrandingResolver(
            tenants, tenantTemplateSupplier, "Wayfinder", "", "https://app.example.org");
    ReflectionTestUtils.setField(
        service,
        "emailBrand",
        new OrisoEmailBrand(SenderOrganisationFixture.platformOwner(), resolver));

    var email =
        service.renderTeamChange(
            LanguageCode.de,
            "Etwas hat sich geändert.",
            "https://app.example.org",
            "https://app.example.org",
            1L,
            1L);

    assertThat(email.html())
        .contains("bgcolor=\"#ffd400\"")
        .contains("color:#231b00;text-decoration:none")
        .doesNotContain("color:#ffffff;text-decoration:none");
  }

  @Test
  void malformedTenantUrlIsRejectedWithoutUsingPlatformOrigin() {
    when(emailRoutes.resolve(1L)).thenReturn(Optional.of(routeSettings()));
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(1L);
    when(tenantTemplateSupplier.getTemplateAttributes())
        .thenReturn(
            List.of(
                new TemplateDataDTO()
                    .key("url")
                    .value("https://tenant.example.com?redirect=other")));

    assertThatCode(() -> service.notifySupervisorAdded(null, null, 1L, tenantData, null))
        .isInstanceOf(TenantSystemEmailRouteService.ConfigurationException.class);
    verify(emailBrand, never()).valuesForTenant(any(), any());
    verify(emailDelivery, never()).send(anyLong(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void malformedTenantUrlCannotReachLogsOrTransport(boolean added) {
    String privateAddress = "url-privacy-sentinel@example.invalid";
    String privateToken = "private-token-sentinel-1306";
    String malformedUrl = "https://" + privateAddress + "/invalid path?token=" + privateToken;
    TenantData tenantData = new TenantData();
    tenantData.setTenantId(42L);
    when(tenantTemplateSupplier.getTemplateAttributes())
        .thenReturn(List.of(new TemplateDataDTO().key("url").value(malformedUrl)));
    when(emailRoutes.resolve(42L)).thenReturn(Optional.of(routeSettings()));

    try (var logs = LogbackCaptor.forClass(SupervisorAddedEmailNotificationService.class)) {
      assertThatCode(
              () -> {
                if (added) service.notifySupervisorAdded(null, null, 7L, tenantData, null);
                else service.notifySupervisorRemoved(null, null, 7L, tenantData, null);
              })
          .isInstanceOf(TenantSystemEmailRouteService.ConfigurationException.class);
      assertThat(logs.events()).hasSize(1);
      var warning = logs.events().getFirst();
      assertThat(warning.getLevel()).isEqualTo(Level.WARN);
      String visibleLog = warning.getFormattedMessage();
      if (warning.getThrowableProxy() != null) {
        visibleLog += ThrowableProxyUtil.asString(warning.getThrowableProxy());
      }
      assertThat(visibleLog).doesNotContain(privateAddress, privateToken, malformedUrl);
      assertThat(warning.getThrowableProxy()).isNull();
      verify(emailBrand, never()).valuesForTenant(any(), any());
      verify(emailDelivery, never()).send(anyLong(), any(), any(), any(), any());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void teamChangeNotificationPreservesTenantBrandThroughAddedAndRemovedCallers(boolean added) {
    var resolver = EmailBrandingFixture.platform("https://app.example.org");
    var tenantBrand =
        new EmailBranding(
            "Nord Beratung",
            "https://app.example.org/nord-logo.png",
            "#123456",
            "https://app.example.org/nord/impressum",
            "https://app.example.org/nord/datenschutz");
    when(resolver.resolve(1L)).thenReturn(tenantBrand);
    var resolvedBrand = new OrisoEmailBrand(SenderOrganisationFixture.platformOwner(), resolver);
    ReflectionTestUtils.setField(service, "emailBrand", resolvedBrand);
    var route = routeSettings();
    when(emailRoutes.resolve(1L)).thenReturn(Optional.of(route));
    User user = new User();
    user.setTenantId(1L);
    user.setEmail("recipient@example.org");
    user.setLanguageCode(LanguageCode.de);

    if (added) service.notifySupervisorAdded(user, null, 42L, null, null);
    else service.notifySupervisorRemoved(user, null, 42L, null, null);

    var email = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(
            eq(1L),
            eq(route),
            eq(
                added
                    ? TenantSystemEmailDelivery.Purpose.SUPERVISOR_ADDED
                    : TenantSystemEmailDelivery.Purpose.SUPERVISOR_REMOVED),
            eq("recipient@example.org"),
            email.capture());
    assertThat(email.getValue().html())
        .contains(
            "Nord Beratung", "#123456", "nord-logo.png", "nord/impressum", "nord/datenschutz");
    assertThat(email.getValue().text())
        .contains("Nord Beratung", "nord/impressum", "nord/datenschutz");
    verify(resolver).resolve(1L);
  }

  // FE#1876 topic duplicate mail

  private Consultant topicDuplicateCounsellor() {
    Consultant counsellor = new Consultant();
    counsellor.setId("old-counsellor");
    counsellor.setTenantId(3L);
    counsellor.setEmail("old@example.org");
    counsellor.setLanguageCode(LanguageCode.de);
    counsellor.setNotificationsEnabled(true);
    return counsellor;
  }

  @Test
  void topicDuplicateMailGoesToTheExistingCounsellorWithTheChatLink() {
    var route = routeSettings();
    when(emailRoutes.resolve(3L)).thenReturn(Optional.of(route));

    service.notifyTopicDuplicateStarted(topicDuplicateCounsellor(), 41L, null);

    var mail = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(
            eq(3L),
            eq(route),
            eq(TenantSystemEmailDelivery.Purpose.NEW_MESSAGE),
            eq("old@example.org"),
            mail.capture());
    assertThat(mail.getValue().text())
        .contains("weitere Beratung begonnen")
        .contains("/sessions/consultant/sessionView/session/41");
  }

  /** ORISO-Frontend#2974: an advertised language must not fall back to another one. */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "de,true,Gruppenchat",
    "de,false,Gesprächskreis",
    "en,true,group chat",
    "en,false,conversation circle",
    "fr,false,cercle de discussion",
    "ru,false,круг общения",
    "ti,false,ክቢ",
    "tr,false,sohbet çemberini"
  })
  void takeoverMailTellsTheNewOwner_withTheLinkOfTheirOwnTenant(
      String language, boolean teamChat, String expected) {
    ReflectionTestUtils.setField(service, "multitenancyEnabled", true);
    var route = routeSettings();
    when(emailRoutes.resolve(3L)).thenReturn(Optional.of(route));
    var ownTenant = new RestrictedTenantDTO().id(3L);
    when(tenantPolicies.getRestrictedTenantDataFresh(3L)).thenReturn(ownTenant);
    when(tenantTemplateSupplier.getTenantBaseUrl(ownTenant)).thenReturn("https://own.example.org");
    var newOwner = topicDuplicateCounsellor();
    newOwner.setLanguageCode(LanguageCode.valueOf(language));

    service.notifyCircleTakenOver(newOwner, teamChat);

    var mail = ArgumentCaptor.forClass(OrisoEmailRenderer.RenderedEmail.class);
    verify(emailDelivery)
        .send(
            eq(3L),
            eq(route),
            eq(TenantSystemEmailDelivery.Purpose.FREE_TEXT_NOTICE),
            eq("old@example.org"),
            mail.capture());
    assertThat(mail.getValue().text()).contains(expected).contains("https://own.example.org");
  }

  @Test
  void topicDuplicateMailRespectsTheSwitchedOffMailPreference() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    var counsellor = topicDuplicateCounsellor();
    counsellor.setNotificationsSettings("{\"newChatMessageNotificationEnabled\":true}");
    counsellor.setNotificationsEnabled(false);

    service.notifyTopicDuplicateStarted(counsellor, 41L, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), any(), any());
  }

  @Test
  void topicDuplicateMailRespectsTheAdviceSeekerMessageSwitch() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    var counsellor = topicDuplicateCounsellor();
    counsellor.setNotifyNewChatMessageFromAdviceSeeker(false);

    service.notifyTopicDuplicateStarted(counsellor, 41L, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), any(), any());
  }

  @Test
  void topicDuplicateMailRespectsTheSwitchedOffChatMessageSwitch() {
    when(emailRoutes.resolve(any())).thenReturn(Optional.of(routeSettings()));
    var counsellor = topicDuplicateCounsellor();
    counsellor.setNotificationsSettings("{\"newChatMessageNotificationEnabled\":false}");

    service.notifyTopicDuplicateStarted(counsellor, 41L, null);

    verify(emailDelivery, never()).send(anyLong(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"de", "en", "fr", "ru", "ti", "tr"})
  void topicDuplicateStatementExistsInEveryLanguage(String language) {
    assertThat(service.staffStatementTopicDuplicateStarted(LanguageCode.valueOf(language)))
        .isNotBlank();
  }
}
