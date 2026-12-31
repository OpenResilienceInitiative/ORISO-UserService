package de.caritas.cob.userservice.api.service.accountinvite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.service.accountinvite.DpaForwardEmailService.DpaForwardEmailCommand;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteFrameMailRendererFixture;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailDispatchService;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailSendReceipt;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailTransport;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisation;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.notification.DefaultDpaSigningEmailDispatchService;
import de.caritas.cob.userservice.api.service.notification.DpaSigningMailRenderer;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Theming;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

/**
 * The DPA signing mail ("Vertragsunterlagen"), observed where the Admin wizard sees it: the preview
 * and the mail that reaches the transport. Everything between those two points is the production
 * object — the design-system template, the brand values, the tenant branding resolver, the SMTP
 * dispatcher — and only the tenant lookup, the SMTP settings read and the wire are stubbed.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DpaSigningMailDesignSystemTest {

  private static final String APP_ORIGIN = "https://app.example.org";
  private static final long TENANT_ID = 84L;
  private static final String TENANT_NAME = "Träger Nord & Söhne e.V.";
  private static final String SIGN_LINK = APP_ORIGIN + "/dpa-sign/single-use-token";

  /** 08:15 UTC on a summer-time day is 10:15 in Germany. */
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-09-23T08:15:00Z"), ZoneOffset.UTC);

  /** 22:43 UTC on 06.10. is already 00:43 on 07.10. in Germany. */
  private static final LocalDateTime EXPIRES_AT_UTC = LocalDateTime.parse("2026-10-06T22:43:00");

  private static final Pattern URL = Pattern.compile("https?://[^\"'<>\\s]+");

  @Mock private TenantService tenantService;
  @Mock private TenantTemplateSupplier tenantTemplateSupplier;
  @Mock private InviteMailTransport inviteMailTransport;

  private DefaultDpaSigningEmailDispatchService dispatch;
  private DpaForwardEmailService forward;

  @BeforeEach
  void setUp() {
    when(tenantService.getPlatformTenantDataFresh())
        .thenReturn(
            new RestrictedTenantDTO()
                .id(0L)
                .theming(
                    new de.caritas.cob.userservice.tenantservice.generated.web.model.Theming()
                        .primaryColor("#1c4f8f")));
    when(inviteMailTransport.send(any(), any(), any(), any(), any()))
        .thenReturn(new InviteMailSendReceipt("legal@example.org", Instant.now()));
    when(tenantTemplateSupplier.getTenantBaseUrl(any(RestrictedTenantDTO.class)))
        .thenReturn(APP_ORIGIN);
    wireWith(SenderOrganisationFixture.platformOwner());
  }

  /** Builds the production chain with the given Admin master data behind the footer. */
  private void wireWith(SenderOrganisationResolver senderOrganisations) {
    EmailBrandingResolver brandingResolver =
        new EmailBrandingResolver(
            tenantService, tenantTemplateSupplier, "Online-Beratung", "", APP_ORIGIN);
    DpaSigningMailRenderer renderer =
        new DpaSigningMailRenderer(
            brandingResolver,
            InviteFrameMailRendererFixture.tenantEmailBrandValues(senderOrganisations, APP_ORIGIN),
            new OrisoEmailRenderer());
    InviteMailDispatchService mailDispatch =
        new InviteMailDispatchService(
            de.caritas.cob.userservice.api.service.email.PlatformSmtpSettingsFixture.configured(
                "smtp-user", "smtp-pass"),
            inviteMailTransport,
            InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                brandingResolver, senderOrganisations),
            de.caritas.cob.userservice.api.service.accountinvite.mail.TenantMailRoutingFixture
                .platformRoutes(),
            de.caritas.cob.userservice.api.service.accountinvite.mail.TenantMailRoutingFixture
                .unusedRelay());
    dispatch = new DefaultDpaSigningEmailDispatchService(renderer, mailDispatch, CLOCK);
    forward = new DpaForwardEmailService(tenantService, dispatch, APP_ORIGIN);
  }

  @Test
  void preview_isTheOrisoDesignSystemFrame_notTheHandBuiltCard() {
    givenRegisteredTenant();

    String html = forward.previewSigningMail(TENANT_ID).html();

    assertThat(html)
        .startsWith("<!DOCTYPE html>")
        .contains("background-color:#f2efef")
        .contains("width=\"600\"")
        .contains("font-family:Inter")
        .contains(" ist ein Angebot von ORISO.")
        .contains("lässt sich nicht abbestellen")
        .contains("Träger Nord &amp; Söhne e.V.")
        .doesNotContain("#f3f2f2")
        .doesNotContain("#cbc8c8")
        .doesNotContain("font-family:Arial,sans-serif")
        .doesNotContain("{{");
  }

  @Test
  void preview_offersTheSignLinkAsButtonAndAsCopyLinkFallback() {
    givenRegisteredTenant();
    String sampleLink = APP_ORIGIN + "/dpa-sign/" + DpaForwardEmailService.SAMPLE_SIGN_TOKEN;

    String html = forward.previewSigningMail(TENANT_ID).html();

    assertThat(html)
        .contains(">Vertrag öffnen</a>")
        .contains("Falls der Button nicht funktioniert, kopieren Sie diesen Link in Ihren Browser:")
        .contains(">" + sampleLink + "</a>");
    assertThat(html.split(Pattern.quote("href=\"" + sampleLink + "\""), -1)).hasSize(3);
  }

  /** Frank, 2026-09-23: the mail says "Vertragsunterlagen", never "AVV" or the long form. */
  @Test
  void copy_saysVertragsunterlagen_neverAvvOrAuftragsverarbeitungsvertrag() {
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    for (String part : List.of(mail.subject(), mail.html(), mail.text())) {
      assertThat(part).doesNotContain("AVV").doesNotContain("Auftragsverarbeitungsvertrag");
    }
    assertThat(mail.html())
        .contains(">Die Vertragsunterlagen liegen zur Bestätigung bereit</h1>")
        .contains("Für Träger Nord &amp; Söhne e.V. wurden Vertragsunterlagen erstellt.")
        .contains(
            "Ohne die Bestätigung der Vertragsunterlagen bleibt die Beratung für diesen Träger"
                + " gesperrt.");
    assertThat(mail.text())
        .contains(
            "Ohne die Bestätigung der Vertragsunterlagen bleibt die Beratung für diesen Träger"
                + " gesperrt.");
  }

  /**
   * The Träger brands the header, but "X ist ein Angebot von Y" describes the platform: X is the
   * platform name the platform admin configured, Y the operator — never the Träger.
   */
  @Test
  void footer_namesThePlatformAndItsOperator_evenThoughATraegerBrandsTheMail() {
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    assertThat(offeredByLine(mail.text()))
        .isEqualTo("Online-Beratung ist ein Angebot von ORISO.")
        .doesNotContain("Träger Nord");
    assertThat(mail.html())
        .contains(">Online-Beratung ist ein Angebot von ORISO.</div>")
        .doesNotContain("e.V. ist ein Angebot von");
  }

  /** A Träger name ending in "e.V." must not end the fine print with "e.V..". */
  @Test
  void finePrint_endsWithASingleFullStop_When_theTraegerNameEndsWithAnAbbreviation() {
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    assertThat(mail.html() + mail.text()).doesNotContain("e.V..");
    assertThat(mail.html())
        .contains("Vertragsverhältnis zwischen ORISO und Träger Nord &amp; Söhne e.V.</td>");
    assertThat(mail.text())
        .contains("Vertragsverhältnis zwischen ORISO und Träger Nord & Söhne e.V.\n");
  }

  /** "zwischen … und" takes the dative; the subject's "für" keeps the accusative. */
  @Test
  void finePrint_putsTheFallbackInTheDative_When_theTenantIsOnlyReserved() {
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    var preview = forward.previewSigningMail(TENANT_ID);

    assertThat(preview.subject()).isEqualTo("Vertragsunterlagen für Ihre Organisation");
    assertThat(preview.html())
        .contains("Vertragsverhältnis zwischen ORISO und Ihrer Organisation.</td>")
        .contains("Für Ihre Organisation wurden Vertragsunterlagen erstellt.");
  }

  @Test
  void subject_namesTheTraeger() {
    givenRegisteredTenant();

    assertThat(forward.previewSigningMail(TENANT_ID).subject())
        .isEqualTo("Vertragsunterlagen für Träger Nord & Söhne e.V.");
  }

  @Test
  void subject_fallsBackToIhreOrganisation_When_theTenantIsOnlyReserved() {
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(forward.previewSigningMail(TENANT_ID).subject())
        .isEqualTo("Vertragsunterlagen für Ihre Organisation");
  }

  @Test
  void send_showsProvisionAndExpiryInGermanLocalTime_inBothParts() {
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    assertThat(mail.html()).contains("23.09.2026, 10:15 Uhr").contains("07.10.2026, 00:43 Uhr");
    assertThat(mail.text()).contains("23.09.2026, 10:15 Uhr").contains("07.10.2026, 00:43 Uhr");
  }

  @Test
  void send_transmitsBothMimePartsWithTheSubjectAndTheSignLink() {
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    assertThat(mail.subject()).isEqualTo("Vertragsunterlagen für Träger Nord & Söhne e.V.");
    assertThat(mail.html()).startsWith("<!DOCTYPE html>").contains("href=\"" + SIGN_LINK + "\"");
    assertThat(mail.text())
        .isNotBlank()
        .doesNotContain("<")
        .contains(SIGN_LINK)
        .contains("Träger: " + TENANT_NAME);
  }

  @Test
  void preview_isByteIdenticalToTheMailThatIsSent() {
    givenRegisteredTenant();

    var preview =
        dispatch.preview(TENANT_ID, "legal@example.org", TENANT_NAME, SIGN_LINK, EXPIRES_AT_UTC);
    dispatch.send(TENANT_ID, "legal@example.org", TENANT_NAME, SIGN_LINK, EXPIRES_AT_UTC);

    SentMail sent = captureSentMail();
    assertThat(sent.subject()).isEqualTo(preview.subject());
    assertThat(sent.html()).isEqualTo(preview.html());
  }

  @Test
  void send_carriesTheTenantBrandingLikeTheInviteMail() {
    givenRegisteredTenant();

    String html = sendSigningLink().html();

    assertThat(html)
        .contains("src=\"" + APP_ORIGIN + "/service/tenant/public/branding/84/logo\"")
        .contains("background-color:#0a5c36");
  }

  @Test
  void send_linksOnlyIntoTheConfiguredOrigin_neverAHardCodedHost() {
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    List<String> urls = urlsIn(mail.html() + "\n" + mail.text());
    assertThat(urls).isNotEmpty().allMatch(url -> url.startsWith(APP_ORIGIN + "/"));
  }

  // --- Sender block (Frank, 2026-09-23) ---

  @Test
  void footer_namesThePlatformOwner_withItsAddress_When_theTraegerHasNoAddress() {
    wireWith(
        SenderOrganisationFixture.resolving(
            SenderOrganisationFixture.PLATFORM_OWNER,
            Map.of(TENANT_ID, new SenderOrganisation(TENANT_NAME, null, null))));
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    assertThat(mail.html())
        .contains(">ORISO</div>")
        .contains(">Betreiberweg 1, 10115 Berlin</div>")
        .contains(">info@betreiber.example</div>");
    assertThat(mail.text())
        .contains("\nORISO\nBetreiberweg 1, 10115 Berlin\ninfo@betreiber.example\n");
  }

  /**
   * Deliberately not the Träger's own address: the signing mail is the operator's, and its fine
   * print names the operator as the Träger's contract partner. A Träger overlay would make it read
   * "zwischen Träger Nord … und Träger Nord …".
   */
  @Test
  void footer_staysTheOperators_When_theTraegerHasItsOwnAddress() {
    wireWith(
        SenderOrganisationFixture.resolving(
            SenderOrganisationFixture.PLATFORM_OWNER,
            Map.of(
                TENANT_ID, new SenderOrganisation(TENANT_NAME, "Nordstraße 5, 24103 Kiel", null))));
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    assertThat(mail.html() + mail.text()).doesNotContain("Nordstraße 5");
    assertThat(mail.text())
        .contains("Vertragsverhältnis zwischen ORISO und Träger Nord & Söhne e.V.\n")
        .contains("\nORISO\nBetreiberweg 1, 10115 Berlin\n");
  }

  @Test
  void footer_hasNoSenderLinesAndNoContractSentence_When_nobodyEnteredAny() {
    wireWith(SenderOrganisationFixture.nobody());
    givenRegisteredTenant();

    SentMail mail = sendSigningLink();

    for (String part : List.of(mail.html(), mail.text())) {
      assertThat(part)
          .doesNotContain("Musterstraße")
          .doesNotContain("ist ein Angebot von")
          .doesNotContain("Vertragsverhältnis zwischen")
          .doesNotContain("{{");
    }
  }

  // --- Salutation (ORISO-Admin#842) ---

  @Test
  void salutation_addressesTheRecipientByName_inBothParts() {
    SentMail mail = forwardFromOnboarding("  Dr. Zoë  D'Angelo-Müller ");

    assertThat(mail.text()).contains("\nGuten Tag Dr. Zoë D'Angelo-Müller,\n");
    assertThat(mail.html()).contains("Guten Tag Dr. Zoë D&#39;Angelo-Müller,");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "",
        "  ",
        "...",
        "https://evil.example/login",
        "Erika <a href=\"x\">Muster</a>",
        "Rufen Sie 0900 123456 an",
        "erika@example.org"
      })
  void salutation_staysNeutral_When_thereIsNoPlausibleName(String recipientName) {
    SentMail mail = forwardFromOnboarding(recipientName);

    assertThat(mail.text()).contains("\nGuten Tag,\n");
    assertThat(mail.html()).contains("Guten Tag,").doesNotContain("{{");
  }

  @Test
  void salutation_staysNeutral_When_theNameIsLongerThanANameIs() {
    assertThat(forwardFromOnboarding("a".repeat(101)).text()).contains("\nGuten Tag,\n");
  }

  /** "evil.example" would be linked by most mail clients; "evil. example" is not. */
  @Test
  void salutation_doesNotCarryADomainName() {
    assertThat(forwardFromOnboarding("Dr.Muster evil.example").text())
        .contains("\nGuten Tag Dr. Muster evil. example,\n");
  }

  @Test
  void preview_showsTheNeutralSalutation() {
    givenRegisteredTenant();

    assertThat(forward.previewSigningMail(TENANT_ID).html()).contains("Guten Tag,");
  }

  private SentMail forwardFromOnboarding(String recipientName) {
    givenRegisteredTenant();
    forward.sendSigningLink(
        DpaForwardEmailCommand.forReservedTenant(
            TENANT_ID, "legal@example.org", recipientName, SIGN_LINK, EXPIRES_AT_UTC));
    return captureSentMail();
  }

  private SentMail sendSigningLink() {
    forward.sendSigningLink(
        new DpaForwardEmailCommand(TENANT_ID, "legal@example.org", SIGN_LINK, EXPIRES_AT_UTC));
    return captureSentMail();
  }

  private SentMail captureSentMail() {
    ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
    verify(inviteMailTransport)
        .send(any(), eq("legal@example.org"), subject.capture(), html.capture(), text.capture());
    return new SentMail(subject.getValue(), html.getValue(), text.getValue());
  }

  private void givenRegisteredTenant() {
    RestrictedTenantDTO tenant =
        new RestrictedTenantDTO()
            .id(TENANT_ID)
            .name(TENANT_NAME)
            .theming(
                new Theming().logo("data:image/png;base64,iVBORw0KGgo=").primaryColor("#0a5c36"));
    when(tenantService.getRestrictedTenantData(TENANT_ID)).thenReturn(tenant);
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID)).thenReturn(tenant);
  }

  private static String offeredByLine(String text) {
    return text.lines()
        .filter(line -> line.contains("ist ein Angebot von"))
        .findFirst()
        .orElseThrow();
  }

  private static List<String> urlsIn(String document) {
    Matcher matcher = URL.matcher(document);
    java.util.ArrayList<String> urls = new java.util.ArrayList<>();
    while (matcher.find()) {
      urls.add(matcher.group());
    }
    return urls;
  }

  private record SentMail(String subject, String html, String text) {}
}
