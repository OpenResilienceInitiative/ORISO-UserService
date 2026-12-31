package de.caritas.cob.userservice.api.service.accountinvite.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.email.DataControllerMissingException;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.email.layout.BrandedEmail;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingFixture;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisation;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The invite mail now uses the ORISO e-mail design system instead of the hand-written layout, and
 * the operator's own subject and body are the content of that frame. These tests pin the two halves
 * that can silently go wrong: the authored text has to survive into the card, and the tenant's
 * branding has to reach the header.
 */
@ExtendWith(MockitoExtension.class)
class InviteFrameMailRendererTest {

  private static final String ACCEPT_URL = "https://admin.example.org/onboarding/accept?token=tok";

  @Mock private EmailBrandingResolver emailBrandingResolver;

  @ParameterizedTest
  @CsvSource({
    "fr,Accepter l’invitation",
    "ru,Принять приглашение",
    "ti,ዕድመ ተቐበሉ",
    "tr,Daveti kabul et"
  })
  void usesTheRequestedLanguageForTheInvitationFrame(String language, String actionLabel) {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Invitation", "Body", ACCEPT_URL, 42L, language);

    assertThat(mail.html()).contains("<html lang=\"" + language + "\">").contains(actionLabel);
    assertThat(mail.plainText()).contains(actionLabel);
  }

  @Test
  void unreviewedLanguageUsesReviewedGermanFrameAndLabelsByDefault() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                emailBrandingResolver, SenderOrganisationFixture.platformOwner(), false)
            .render("Invitation", "Body", ACCEPT_URL, 42L, "fr");

    assertThat(mail.html())
        .contains("<html lang=\"de\"")
        .contains("Einladung annehmen")
        .doesNotContain("Accepter l’invitation");
    assertThat(mail.plainText()).contains("Einladung annehmen");
  }

  /**
   * US#1029: an invitation reaches someone whose name and address an administrator entered, so it
   * must say who processes the data and why (Art. 14 GDPR / § 16 KDG), filled, in both parts.
   */
  @Test
  void anInvitationCarriesTheDataProtectionNoticeNamingTheController() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Einladung", "Hallo", ACCEPT_URL, 42L, "de");

    assertThat(mail.html())
        .contains("data-notice=\"art14\"")
        .contains("Hinweis zum Datenschutz (Art. 14 DSGVO / § 16 KDG)")
        .contains(SenderOrganisationFixture.PLATFORM_OWNER.name() + " hat uns Ihren Namen")
        .contains("90 Tage")
        .doesNotContain("{{");
    assertThat(mail.plainText())
        .contains("Hinweis zum Datenschutz (Art. 14 DSGVO / § 16 KDG)")
        .contains(SenderOrganisationFixture.PLATFORM_OWNER.name() + " hat uns Ihren Namen")
        .contains("Mehr dazu in der Datenschutzerklärung: http")
        .doesNotContain("{{");
  }

  /** The same frame also carries plain notices ("contract signed"): no invitation, no notice. */
  @Test
  void aNoticeWithoutAnInvitationCarriesNoDataProtectionNotice() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Vertrag unterzeichnet", "Danke", null, 42L, "de");

    assertThat(mail.html()).doesNotContain("data-notice=").doesNotContain("{{");
    assertThat(mail.plainText()).doesNotContain("Art. 14").doesNotContain("{{");
  }

  @Test
  void theNoticeFollowsTheInvitationLanguage() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Invitation", "Hello", ACCEPT_URL, 42L, "en");

    assertThat(mail.html()).contains("Data protection notice (Art. 14 GDPR / § 16 KDG)");
    assertThat(mail.plainText()).contains("Data protection notice (Art. 14 GDPR / § 16 KDG)");
  }

  /**
   * The notice may only name a legal entity as controller: the sender organisation, else the
   * operator. With neither entered, the invitation is refused rather than sent with a notice that
   * names a brand or nobody (fail-closed, like a missing privacy URL).
   */
  @Test
  void anInvitationIsRefused_When_noOrganisationCanBeNamedAsController() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    var renderer =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
            emailBrandingResolver, SenderOrganisationFixture.nobody());

    assertThatThrownBy(() -> renderer.render("Einladung", "Hallo", ACCEPT_URL, 42L, "de"))
        .isInstanceOf(DataControllerMissingException.class)
        .hasMessageContaining("names no controller");
  }

  /** A resolver whose Träger 7 has a display name and, separately, an entered legal name. */
  private static de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver
      traegerWithLegalName(SenderOrganisation legal) {
    var platform =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.PlatformOperatorOrganisationClient
                .class);
    org.mockito.Mockito.lenient()
        .when(platform.fetch())
        .thenReturn(java.util.Optional.of(SenderOrganisationFixture.PLATFORM_OWNER));
    var traeger =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.TraegerOrganisationClient.class);
    org.mockito.Mockito.lenient()
        .when(traeger.fetch(7L))
        .thenReturn(
            java.util.Optional.of(
                new SenderOrganisation("Träger Nord", "Nordweg 1, 20095 Hamburg", null)));
    org.mockito.Mockito.lenient()
        .when(traeger.legalEntity(org.mockito.ArgumentMatchers.eq(7L), anyBoolean()))
        .thenReturn(java.util.Optional.of(legal));
    return new de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver(
        platform, traeger);
  }

  /**
   * The notice names the Träger by its entered legal name, not its display name (ported from
   * #1921): the controller must be a legal entity.
   */
  @Test
  void theNoticeNamesTheTraegersLegalName_When_oneIsEntered() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                emailBrandingResolver,
                traegerWithLegalName(
                    new SenderOrganisation("Träger Nord gGmbH", "Nordweg 1, 20095 Hamburg", null)))
            .render("Einladung", "Hallo", ACCEPT_URL, 7L, "de");

    assertThat(mail.plainText())
        .contains("Träger Nord gGmbH hat uns Ihren Namen")
        .contains("Verantwortlich für diese Verarbeitung ist Träger Nord gGmbH.");
  }

  private de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver
      traegerUnreadable() {
    var platform =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.PlatformOperatorOrganisationClient
                .class);
    org.mockito.Mockito.lenient()
        .when(platform.fetch())
        .thenReturn(java.util.Optional.of(SenderOrganisationFixture.PLATFORM_OWNER));
    var traeger =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.TraegerOrganisationClient.class);
    org.mockito.Mockito.lenient()
        .when(traeger.fetch(7L))
        .thenReturn(java.util.Optional.of(new SenderOrganisation("Träger Nord", null, null)));
    org.mockito.Mockito.lenient()
        .when(traeger.legalEntity(org.mockito.ArgumentMatchers.eq(7L), anyBoolean()))
        .thenThrow(new IllegalStateException("Tenant 7 does not exist"));
    return new de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver(
        platform, traeger);
  }

  /** Sending fails rather than naming a controller it could not read (a stale or deleted id). */
  @Test
  void sendingAnInvitationFails_When_theTraegerCannotBeRead() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    var renderer =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
            emailBrandingResolver, traegerUnreadable());

    assertThatThrownBy(
            () ->
                renderer.render(
                    "Einladung",
                    "Hallo",
                    ACCEPT_URL,
                    7L,
                    "de",
                    true,
                    InviteFrameMailRenderer.ControllerLookup.STRICT))
        .isInstanceOf(IllegalStateException.class);
  }

  /** The Admin preview still renders, naming the sender organisation instead. */
  @Test
  void thePreviewFallsBackToTheSender_When_theTraegerCannotBeRead() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                emailBrandingResolver, traegerUnreadable())
            .render(
                "Einladung",
                "Hallo",
                ACCEPT_URL,
                7L,
                "de",
                true,
                InviteFrameMailRenderer.ControllerLookup.LENIENT);

    assertThat(mail.plainText()).contains("Träger Nord hat uns Ihren Namen");
  }

  /**
   * The preview must not treat a missing tenant as "Träger only reserved" and name the platform
   * owner: sending to that id fails, so the preview shows the sender organisation instead.
   */
  @Test
  void thePreviewDoesNotNameThePlatformOwner_When_theTraegerDoesNotExist() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    var platform =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.PlatformOperatorOrganisationClient
                .class);
    org.mockito.Mockito.lenient()
        .when(platform.fetch())
        .thenReturn(java.util.Optional.of(SenderOrganisationFixture.PLATFORM_OWNER));
    org.mockito.Mockito.lenient()
        .when(platform.legalEntity())
        .thenReturn(new SenderOrganisation("Plattform Betreiber gGmbH", null, null));
    var traeger =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.TraegerOrganisationClient.class);
    org.mockito.Mockito.lenient()
        .when(traeger.fetch(7L))
        .thenReturn(java.util.Optional.of(new SenderOrganisation("Träger Nord", null, null)));
    org.mockito.Mockito.lenient()
        .when(traeger.legalEntity(7L, true))
        .thenReturn(java.util.Optional.empty());
    org.mockito.Mockito.lenient()
        .when(traeger.legalEntity(7L, false))
        .thenThrow(new IllegalStateException("Tenant 7 does not exist"));
    var resolver =
        new de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver(
            platform, traeger);

    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver, resolver)
            .render(
                "Einladung",
                "Hallo",
                ACCEPT_URL,
                7L,
                "de",
                true,
                InviteFrameMailRenderer.ControllerLookup.LENIENT);

    assertThat(mail.plainText())
        .contains("Träger Nord hat uns Ihren Namen")
        .doesNotContain("Plattform Betreiber gGmbH");
  }

  /** The first admin of a Träger that is only reserved: the platform owner is the controller. */
  @Test
  void aReservedTraegerNamesThePlatformOwner() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    var platform =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.PlatformOperatorOrganisationClient
                .class);
    when(platform.legalEntity())
        .thenReturn(new SenderOrganisation("Plattform Betreiber gGmbH", null, null));
    var traeger =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.email.sender.TraegerOrganisationClient.class);
    when(traeger.legalEntity(99L, true)).thenReturn(java.util.Optional.empty());
    var resolver =
        new de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver(
            platform, traeger);

    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver, resolver)
            .render(
                "Einladung",
                "Hallo",
                ACCEPT_URL,
                99L,
                "de",
                true,
                InviteFrameMailRenderer.ControllerLookup.STRICT_MAY_BE_RESERVED);

    assertThat(mail.plainText()).contains("Plattform Betreiber gGmbH hat uns Ihren Namen");
  }

  /** Without an entered legal name the notice keeps today's sender organisation. */
  @Test
  void theNoticeKeepsTheSenderOrganisation_When_noLegalNameIsEntered() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                emailBrandingResolver,
                traegerWithLegalName(new SenderOrganisation(null, null, null)))
            .render("Einladung", "Hallo", ACCEPT_URL, 7L, "de");

    assertThat(mail.plainText()).contains("Träger Nord hat uns Ihren Namen");
  }

  /** An accept URL the frame refuses as a button must not take the notice with it. */
  @Test
  void anInvitationKeepsTheNotice_When_itsAcceptUrlIsRejectedAsAButton() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Einladung", "Hallo", "/relative/accept?token=t", 42L, "de");

    assertThat(mail.html()).contains("data-notice=\"art14\"").doesNotContain("Einladung annehmen");
  }

  @Test
  void rejectsAnUnknownInvitationLanguage() {
    assertThatThrownBy(() -> InviteFrameMailRenderer.Labels.forLanguage("uk"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("uk");
  }

  private BrandedEmail render(EmailBranding branding, String subject, String body, String action) {
    when(emailBrandingResolver.resolvePendingTenant(any())).thenReturn(branding);
    return InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
        .render(subject, body, action, 42L, "de");
  }

  /**
   * The point of the whole change: what the operator typed in the Admin panel — placeholders
   * already substituted by the caller — is what stands inside the ORISO card, paragraphs intact.
   */
  @Test
  void putsTheOperatorsSubjectAndBodyInsideTheOrisoFrame() {
    BrandedEmail mail =
        render(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL),
            "Ihre Einladung zu ORISO",
            "Hallo Maren Muster,\n\nSie wurden eingeladen, ein Konto einzurichten.",
            ACCEPT_URL);

    assertThat(mail.subject()).isEqualTo("Ihre Einladung zu ORISO");
    assertThat(mail.html())
        .startsWith("<!DOCTYPE html>")
        .as("the ORISO frame, not the old hand-written layout")
        .contains("border-radius:24px")
        .doesNotContain("{{")
        .contains("Ihre Einladung zu ORISO")
        .contains("Hallo Maren Muster,")
        .contains("Sie wurden eingeladen, ein Konto einzurichten.")
        .as("paragraphs are preserved rather than collapsed into one run of text")
        .contains("<p>Hallo Maren Muster,</p>")
        .as("the call to action and its copy-paste fallback both carry the accept URL")
        .contains("Einladung annehmen")
        .contains("Falls der Button nicht funktioniert")
        .as("the footer names the invitation, not signing in — this mail is neither")
        .contains("Diese E-Mail gehört zu Ihrer Einladung und lässt sich nicht abbestellen.")
        .doesNotContain("gehört zur Anmeldung")
        .containsOnlyOnce("<!DOCTYPE html>");
    assertThat(countOccurrences(mail.html(), ACCEPT_URL)).isEqualTo(3);

    assertThat(mail.plainText())
        .doesNotContain("<table")
        .doesNotContain("{{")
        .contains("Ihre Einladung zu ORISO")
        .contains("Hallo Maren Muster,")
        .contains("Einladung annehmen:")
        .contains("Diese E-Mail gehört zu Ihrer Einladung und lässt sich nicht abbestellen.")
        .contains(ACCEPT_URL);
  }

  /** The operator writes content, not markup — an authored tag must not reach the document. */
  @Test
  void escapesMarkupTheOperatorTypedIntoTheBody() {
    BrandedEmail mail =
        render(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL),
            "Einladung",
            "Hallo <script>alert(1)</script> Muster",
            ACCEPT_URL);

    assertThat(mail.html()).doesNotContain("<script>").contains("Hallo");
  }

  /** A tenant logo is delivered as an absolute image link, as an {@code <img>} in the header. */
  @Test
  void rendersTheTenantLogoAsAnAbsoluteImage() {
    BrandedEmail mail =
        render(
            new EmailBranding(
                "Träger Nord e.V.",
                "https://nord.example.org/service/tenant/public/branding/logo",
                "#1c4f8f",
                "https://nord.example.org/impressum",
                "https://nord.example.org/datenschutz"),
            "Einladung",
            "Hallo",
            ACCEPT_URL);

    assertThat(mail.html())
        .contains("<img src=\"https://nord.example.org/service/tenant/public/branding/logo\"")
        .as("the tenant name brands the header")
        .contains("Träger Nord e.V.")
        .as("the tenant colour reaches the accent bar and the button")
        .contains("#1c4f8f")
        .as("tenant imprint and privacy pointers, not the platform's")
        .contains("https://nord.example.org/impressum")
        .contains("https://nord.example.org/datenschutz");
  }

  /**
   * The Träger brands the header, but X in the footer's "X ist ein Angebot von Y" stays the
   * platform name (Frank, 2026-09-23). Y is the sender organisation: the operator here, because
   * this Träger has no organisation data of its own — see the sender-block tests below for the
   * Träger case.
   */
  @Test
  void footerNamesThePlatformAndItsOperator_evenWhenATraegerBrandsTheHeader() {
    BrandedEmail mail =
        render(
            new EmailBranding(
                "Caritasverband Musterstadt e.V.",
                null,
                "#1c4f8f",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"),
            "Einladung",
            "Hallo",
            ACCEPT_URL);

    assertThat(mail.html())
        .contains(">Online-Beratung ist ein Angebot von ORISO.</div>")
        .doesNotContain("Musterstadt e.V. ist ein Angebot von");
    assertThat(mail.plainText())
        .contains("\nOnline-Beratung ist ein Angebot von ORISO.\n")
        .doesNotContain("Musterstadt e.V. ist ein Angebot von");
  }

  /** Wide logo (above 3:1): on phones the name stacks under the logo, it is never hidden. */
  @Test
  void keepsTheTraegerNameVisibleBesideAWideLogoAlsoOnPhones() {
    BrandedEmail mail =
        render(
            new EmailBranding(
                "Träger Breit e.V.",
                "https://nord.example.org/service/tenant/public/branding/logo",
                "#1c4f8f",
                "https://nord.example.org/impressum",
                "https://nord.example.org/datenschutz",
                600,
                100),
            "Einladung",
            "Hallo",
            ACCEPT_URL);

    assertThat(mail.html())
        .contains("<img src=\"https://nord.example.org/service/tenant/public/branding/logo\"")
        .contains("class=\"logo-wordmark logo-wordmark-wide\"")
        .contains(">Träger Breit e.V.</td>")
        .contains(".logo-wordmark-wide{display:block !important}")
        .doesNotContainPattern("\\.logo-wordmark[^{]*\\{[^}]*display:none");
  }

  /** No logo means the text wordmark carries the header — never an {@code <img src="">}. */
  @Test
  void rendersNoImageAtAllWhenTheTenantHasNoLogo() {
    BrandedEmail mail =
        render(
            new EmailBranding(
                "Träger Ohne Logo",
                null,
                "#1c4f8f",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"),
            "Einladung",
            "Hallo",
            ACCEPT_URL);

    assertThat(mail.html()).doesNotContain("<img").contains("Träger Ohne Logo");
  }

  /**
   * ADR-026 amendment 2026-10-02: a light tenant colour is used as configured for stripe and button
   * (like the web app); the button label turns dark and text links are darkened.
   */
  @Test
  void keepsALightTenantColourAndDerivesTheButtonLabelFromIt() {
    BrandedEmail mail =
        render(
            new EmailBranding(
                "Träger Gelb",
                null,
                "#f8e71c",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"),
            "Einladung",
            "Hallo",
            ACCEPT_URL);

    assertThat(mail.html())
        .as("the button keeps the tenant colour")
        .contains("bgcolor=\"#f8e71c\" style=\"background-color:#f8e71c;border-radius:999px;\"")
        .as("the stripe keeps it too")
        .contains("bgcolor=\"#f8e71c\" style=\"height:4px")
        .as("the label is a dark tone of the same hue, not white")
        .contains("font-weight:600;color:#1f1c00;text-decoration:none")
        .doesNotContain("font-weight:600;color:#ffffff;text-decoration:none");
    assertThat(mail.branding().accentColor()).isEqualTo("#f8e71c");
    assertThat(mail.branding().primaryColor()).isEqualTo("#f8e71c");
    assertThat(mail.branding().buttonLabelColor()).isEqualTo("#1f1c00");
  }

  @Test
  void keepsTheWhiteLabelOnADarkTenantColour() {
    BrandedEmail mail =
        render(
            new EmailBranding(
                "Träger Blau",
                null,
                "#1c4f8f",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"),
            "Einladung",
            "Hallo",
            ACCEPT_URL);

    assertThat(mail.html())
        .contains("bgcolor=\"#1c4f8f\" style=\"background-color:#1c4f8f;border-radius:999px;\"")
        .contains("font-weight:600;color:#ffffff;text-decoration:none");
    assertThat(mail.branding().buttonLabelColor()).isEqualTo("#ffffff");
  }

  /** A mail without an action carries neither a button pointing nowhere nor a fallback line. */
  @Test
  void dropsTheCallToActionEntirelyWhenThereIsNoActionUrl() {
    BrandedEmail mail =
        render(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL),
            "Hinweis",
            "Der Vertrag ist unterschrieben.",
            null);

    assertThat(mail.html())
        .doesNotContain("Einladung annehmen")
        .doesNotContain("Falls der Button nicht funktioniert")
        .doesNotContain("{{ctaBlock}}")
        .contains("Der Vertrag ist unterschrieben.");
    assertThat(mail.plainText()).doesNotContain("Einladung annehmen").doesNotContain("{{");
  }

  /**
   * The same frame also carries mails that are not invitations and have no link at all — the
   * "contract signed" notice ({@code DpaSignedNoticeService}) is one. Its recipients must not be
   * told to keep a link to themselves that does not exist, nor that the mail belongs to an
   * invitation it has nothing to do with.
   */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "de | diesen Link | Einladung | Diese E-Mail wurde automatisch versendet. Bitte antworten Sie"
            + " nicht darauf.",
        "en | this link | invitation | This email was sent automatically. Please do not reply to it."
      })
  void withoutAnActionSaysNothingAboutALinkOrAnInvitation(
      String language, String linkSentence, String invitation, String neutralNote) {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));

    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Notice", "Der Vertrag ist unterschrieben.", null, 42L, language);

    assertNeutralFrame(mail, linkSentence, invitation, neutralNote);
  }

  /**
   * The informal German tone is in the catalogue too; no invite selects it yet, but its frame must
   * follow the same rule the day one does.
   */
  @Test
  void withoutAnActionTheInformalToneIsNeutralToo() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));

    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render(
                "Hinweis",
                "Der Vertrag ist unterschrieben.",
                null,
                42L,
                InviteFrameMailRenderer.Labels.of(Tone.DE_INFORMAL));

    assertNeutralFrame(
        mail,
        "diesen Link",
        "Einladung",
        "Diese E-Mail wurde automatisch versendet. Bitte antworte nicht darauf.");
  }

  /** With an action the invitation frame is unchanged: security line plus invitation footer. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "de | Wir fragen Sie nie per E-Mail nach Ihrem Passwort. Geben Sie diesen Link an niemanden"
            + " weiter. | Diese E-Mail gehört zu Ihrer Einladung und lässt sich nicht abbestellen."
            + " Bitte antworten Sie nicht darauf.",
        "en | We will never ask for your password by email. Do not pass this link on to anyone. |"
            + " This email is part of your invitation and cannot be unsubscribed from. Please do"
            + " not reply to it."
      })
  void withAnActionKeepsTheLinkSecurityLineAndTheInvitationFooter(
      String language, String securityLine, String invitationNote) {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));

    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Einladung", "Hallo", ACCEPT_URL, 42L, language);

    assertThat(mail.html()).contains(securityLine).contains(invitationNote).doesNotContain("{{");
    assertThat(mail.plainText())
        .contains(TEXT_RULE + "\n" + securityLine)
        .contains(invitationNote)
        .doesNotContain("{{");
  }

  /**
   * The plain-text divider that opens the fine print. It belongs to the fine print, as the HTML
   * divider does: a mail without the security line has no divider left over either.
   */
  private static final String TEXT_RULE = "-".repeat(64);

  private static void assertNeutralFrame(
      BrandedEmail mail, String linkSentence, String invitation, String neutralNote) {
    assertThat(mail.html())
        .contains("Der Vertrag ist unterschrieben.")
        .doesNotContain(linkSentence)
        .doesNotContain(invitation)
        .contains(neutralNote)
        .doesNotContain("{{");
    assertThat(mail.plainText())
        .contains("Der Vertrag ist unterschrieben.")
        .doesNotContain(linkSentence)
        .doesNotContain(invitation)
        .contains(neutralNote)
        .doesNotContain(TEXT_RULE)
        .doesNotContain("{{");
  }

  /** A relative or {@code javascript:} action is dropped, never interpolated into an href. */
  @Test
  void dropsAnActionUrlThatIsNotAbsoluteHttp() {
    BrandedEmail mail =
        render(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL),
            "Einladung",
            "Hallo",
            "javascript:alert(1)");

    assertThat(mail.html()).doesNotContain("javascript:").doesNotContain("Einladung annehmen");
  }

  /** English selects the English tone folder and the English frame wording. */
  @Test
  void rendersTheEnglishToneForAnEnglishInvite() {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            EmailBrandingFixture.neutralWithLinks(InviteFrameMailRendererFixture.APP_BASE_URL));

    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver)
            .render("Your invitation", "Hello Maren", ACCEPT_URL, 42L, "en");

    assertThat(mail.html())
        .contains("<html lang=\"en\"")
        .contains("Accept invitation")
        .contains("If the button does not work")
        .contains("This email is part of your invitation and cannot be unsubscribed from.")
        .doesNotContain("part of signing in")
        .contains("Privacy")
        .contains("Imprint");
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      count++;
    }
    return count;
  }

  // --- Sender block (Frank, 2026-09-23): Admin master data, Träger overrides field by field ---

  private static final long TRAEGER_ID = 42L;

  private BrandedEmail renderWithSenders(SenderOrganisationResolver senderOrganisations) {
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            new EmailBranding(
                "Träger Nord e.V.",
                null,
                "#1c4f8f",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"));
    return InviteFrameMailRendererFixture.inviteFrameMailRenderer(
            emailBrandingResolver, senderOrganisations)
        .render("Einladung", "Hallo", ACCEPT_URL, TRAEGER_ID, "de");
  }

  @Test
  void footer_namesTheTraeger_withThePlatformOwnersAddress_When_theTraegerHasNone() {
    BrandedEmail mail =
        renderWithSenders(
            SenderOrganisationFixture.resolving(
                SenderOrganisationFixture.PLATFORM_OWNER,
                Map.of(TRAEGER_ID, new SenderOrganisation("Träger Nord e.V.", null, null))));

    assertThat(mail.html())
        .contains(">Träger Nord e.V.</div>")
        .contains(">Betreiberweg 1, 10115 Berlin</div>")
        .contains(">info@betreiber.example</div>")
        .contains(">Online-Beratung ist ein Angebot von ORISO.</div>")
        .doesNotContain("ist ein Angebot von Träger Nord");
    assertThat(mail.plainText())
        .contains("\nTräger Nord e.V.\nBetreiberweg 1, 10115 Berlin\ninfo@betreiber.example\n")
        .contains("\nOnline-Beratung ist ein Angebot von ORISO.\n")
        .doesNotContain("ist ein Angebot von Träger Nord");
  }

  @Test
  void footer_usesTheTraegersOwnAddress_When_itHasOne() {
    BrandedEmail mail =
        renderWithSenders(
            SenderOrganisationFixture.resolving(
                SenderOrganisationFixture.PLATFORM_OWNER,
                Map.of(
                    TRAEGER_ID,
                    new SenderOrganisation("Träger Nord e.V.", "Nordstraße 5, 24103 Kiel", null))));

    assertThat(mail.html())
        .contains(">Nordstraße 5, 24103 Kiel</div>")
        .doesNotContain("Betreiberweg");
    assertThat(mail.plainText())
        .contains("\nTräger Nord e.V.\nNordstraße 5, 24103 Kiel\ninfo@betreiber.example\n");
  }

  /**
   * "X ist ein Angebot von Y" names the platform operator (Admin → Dokument-Stammdaten →
   * Betreiber), never the Träger — even when the Träger's own name and address fill the sender
   * block above it (Frank, 2026-09-23).
   */
  @Test
  void offeredByLine_namesThePlatformOperator_When_theTraegerHasItsOwnNameAndAddress() {
    BrandedEmail mail =
        renderWithSenders(
            SenderOrganisationFixture.resolving(
                SenderOrganisationFixture.PLATFORM_OWNER,
                Map.of(
                    TRAEGER_ID,
                    new SenderOrganisation("Träger Nord e.V.", "Nordstraße 5, 24103 Kiel", null))));

    assertThat(mail.html())
        .contains(">Träger Nord e.V.</div>")
        .contains(">Online-Beratung ist ein Angebot von ORISO.</div>")
        .doesNotContain("ist ein Angebot von Träger Nord");
    assertThat(mail.plainText())
        .contains("\nOnline-Beratung ist ein Angebot von ORISO.\n")
        .doesNotContain("ist ein Angebot von Träger Nord");
  }

  /** Without an operator name the sentence goes; the Träger never stands in for the operator. */
  @Test
  void offeredByLine_isOmitted_notFilledWithTheTraeger_When_theOperatorHasNoName() {
    BrandedEmail mail =
        renderWithSenders(
            SenderOrganisationFixture.resolving(
                new SenderOrganisation(null, "Betreiberweg 1, 10115 Berlin", null),
                Map.of(TRAEGER_ID, new SenderOrganisation("Träger Nord e.V.", null, null))));

    for (String part : new String[] {mail.html(), mail.plainText()}) {
      assertThat(part)
          .contains("Träger Nord e.V.")
          .doesNotContain("ist ein Angebot von")
          .doesNotContain("{{");
    }
    assertThat(mail.plainText()).doesNotContain("\n\n\n");
  }

  @Test
  void footer_hasNoSenderLines_When_nobodyEnteredAny() {
    // A plain notice: an invitation needs a controller for its data-protection notice (US#1029).
    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            new EmailBranding(
                "Träger Nord e.V.",
                null,
                "#1c4f8f",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"));
    BrandedEmail mail =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                emailBrandingResolver, SenderOrganisationFixture.nobody())
            .render("Vertrag unterzeichnet", "Hallo", null, TRAEGER_ID, "de");

    for (String part : new String[] {mail.html(), mail.plainText()}) {
      assertThat(part)
          .doesNotContain("Musterstraße")
          .doesNotContain("ist ein Angebot von")
          .doesNotContain("{{")
          .contains("Datenschutz")
          .contains("Impressum");
    }
    assertThat(mail.plainText()).doesNotContain("\n\n\n");
  }

  /**
   * End to end from what TenantService serves to what the recipient reads: the Träger's full legal
   * name is the sender, its own contact line replaces the platform owner's, and the address it did
   * not enter still comes from the platform owner.
   */
  @Test
  void footer_namesTheTraegersLegalNameAndContact_fromTheTenantServiceData() {
    BrandedEmail mail =
        renderWithSenders(
            SenderOrganisationFixture.resolvingTraegerFromTenantService(
                SenderOrganisationFixture.PLATFORM_OWNER,
                new de.caritas.cob.userservice.tenantadminservice.generated.web.model.TenantDTO()
                    .id(TRAEGER_ID)
                    .name("Caritas Nord")
                    .subdomain("nord")
                    .legalName("Caritasverband für die Erzdiözese Nord e.V.")
                    .contactEmail("beratung@caritas-nord.example")
                    .contactPhone("+49 431 123-0")));

    assertThat(mail.html())
        .contains(">Caritasverband für die Erzdiözese Nord e.V.</div>")
        .contains(">Betreiberweg 1, 10115 Berlin</div>")
        .contains(">beratung@caritas-nord.example · +49 431 123-0</div>")
        .doesNotContain("info@betreiber.example")
        // The Träger's legal name is the sender, never the operator in "X ist ein Angebot von Y".
        .contains(">Online-Beratung ist ein Angebot von ORISO.</div>")
        .doesNotContain("ist ein Angebot von Caritasverband");
    assertThat(mail.plainText())
        .contains(
            "\nCaritasverband für die Erzdiözese Nord e.V.\nBetreiberweg 1, 10115 Berlin\n"
                + "beratung@caritas-nord.example · +49 431 123-0\n")
        .doesNotContain("info@betreiber.example");
  }
}
