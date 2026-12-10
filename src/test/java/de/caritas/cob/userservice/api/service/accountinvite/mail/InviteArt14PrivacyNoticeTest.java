package de.caritas.cob.userservice.api.service.accountinvite.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteFrameMailRenderer.InviteNotice;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteFrameMailRenderer.Labels;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.email.layout.BrandedEmail;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.email.sender.PlatformOperatorOrganisationClient;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisation;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver;
import de.caritas.cob.userservice.api.service.email.sender.TraegerOrganisationClient;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Invitees are data subjects whose name and e-mail address an administrator entered (CSV import or
 * single invite), so the first mail they get has to carry the information of Art. 14 GDPR / KDG
 * (ORISO-UserService#1029). These tests fail as soon as one invite language, or one way of
 * authoring the invite text, produces a mail without that notice.
 *
 * <p>The footer already prints the sender organisation and a privacy link, so every assertion about
 * the notice's content is made on the notice section alone (see {@link #noticeHtml}).
 */
@ExtendWith(MockitoExtension.class)
class InviteArt14PrivacyNoticeTest {

  private static final String ACCEPT_URL = "https://admin.example.org/onboarding/accept?token=tok";
  private static final String PRIVACY_URL = "https://nord.example.org/datenschutz";
  private static final long TRAEGER_ID = 42L;
  private static final Labels GERMAN = Labels.of(Tone.DE_FORMAL);

  @Mock private EmailBrandingResolver emailBrandingResolver;

  private static EmailBranding traegerBranding() {
    return new EmailBranding(
        "Träger Nord e.V.", null, "#1c4f8f", "https://nord.example.org/impressum", PRIVACY_URL);
  }

  private BrandedEmail render(
      SenderOrganisationResolver senders,
      Long tenantId,
      String body,
      String action,
      Labels labels) {
    return render(senders, tenantId, body, action, labels, new InviteNotice(tenantId));
  }

  private BrandedEmail render(
      SenderOrganisationResolver senders,
      Long tenantId,
      String body,
      String action,
      Labels labels,
      InviteNotice notice) {
    when(emailBrandingResolver.resolvePendingTenant(any())).thenReturn(traegerBranding());
    return InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver, senders)
        .render("Einladung", body, action, tenantId, labels, notice);
  }

  private BrandedEmail render(SenderOrganisationResolver senders, Labels labels) {
    return render(senders, TRAEGER_ID, "Hallo", ACCEPT_URL, labels);
  }

  private static SenderOrganisationResolver traeger(SenderOrganisation own) {
    return SenderOrganisationFixture.resolving(
        SenderOrganisationFixture.PLATFORM_OWNER, Map.of(TRAEGER_ID, own));
  }

  private static SenderOrganisationResolver traegerNamed(String name) {
    return traeger(new SenderOrganisation(name, "Nordstraße 5, 24103 Kiel", null));
  }

  /** Every installed invite language has its own, complete notice wording. */
  @ParameterizedTest
  @EnumSource(Tone.class)
  void everyInviteLanguageDefinesTheNotice(Tone tone) {
    Labels labels = Labels.of(tone);

    assertThat(labels.privacyNoticeHeading()).isNotBlank();
    assertThat(labels.privacyNoticeLinkLabel()).isNotBlank();
    assertThat(labels.unnamedController()).isNotBlank();
    assertThat(labels.privacyNoticeText())
        .as("the notice names the controller exactly once")
        .containsOnlyOnce(InviteFrameMailRenderer.CONTROLLER_TOKEN);
    if (tone != Tone.DE_FORMAL && tone != Tone.DE_INFORMAL) {
      assertThat(labels.privacyNoticeText())
          .as("a translated notice, not the German text copied into another language")
          .isNotEqualTo(GERMAN.privacyNoticeText());
    }
  }

  /** The notice reaches both MIME parts of every invite language, with a working link. */
  @ParameterizedTest
  @EnumSource(Tone.class)
  void everyInviteMailCarriesTheNoticeInHtmlAndText(Tone tone) {
    Labels labels = Labels.of(tone);
    BrandedEmail mail = render(traegerNamed("Träger Nord e.V."), labels);

    assertThat(noticeHtml(mail.html(), labels))
        .contains("Träger Nord e.V., Nordstraße 5, 24103 Kiel")
        .contains("<a href=\"" + PRIVACY_URL + "\"")
        .contains(labels.privacyNoticeLinkLabel())
        .doesNotContain(InviteFrameMailRenderer.CONTROLLER_TOKEN)
        .doesNotContain("{{");
    assertThat(noticeText(mail.plainText(), labels))
        .contains("Träger Nord e.V., Nordstraße 5, 24103 Kiel")
        .contains(labels.privacyNoticeLinkLabel() + ": " + PRIVACY_URL)
        .doesNotContain(InviteFrameMailRenderer.CONTROLLER_TOKEN);
    assertThat(mail.html()).containsOnlyOnce(labels.privacyNoticeHeading()).doesNotContain("{{");
  }

  /** The notice follows the button, so it never pushes the call to action down. */
  @Test
  void theNoticeFollowsTheCallToAction() {
    BrandedEmail mail = render(traegerNamed("Träger Nord e.V."), GERMAN);

    assertThat(mail.html().indexOf(GERMAN.privacyNoticeHeading()))
        .isGreaterThan(mail.html().indexOf(GERMAN.fallbackHint()))
        .isLessThan(mail.html().indexOf(GERMAN.assurance()));
    assertThat(mail.plainText().indexOf(GERMAN.privacyNoticeHeading()))
        .isGreaterThan(mail.plainText().indexOf(ACCEPT_URL))
        .isLessThan(mail.plainText().indexOf(GERMAN.assurance()));
  }

  /**
   * The notice is not part of the admin-editable template: an empty body, or a body that tries to
   * pull a slot in or to imitate the notice, still gets exactly one real notice.
   */
  @Test
  void theNoticeDoesNotDependOnTheAuthoredText() {
    BrandedEmail empty =
        render(traegerNamed("Träger Nord e.V."), TRAEGER_ID, "", ACCEPT_URL, GERMAN);
    BrandedEmail hostile =
        render(
            traegerNamed("Träger Nord e.V."),
            TRAEGER_ID,
            "Hallo {{inviteNoticeHtml}} {{inviteNoticeText}}",
            ACCEPT_URL,
            GERMAN);

    assertThat(empty.html()).containsOnlyOnce(GERMAN.privacyNoticeHeading());
    assertThat(empty.plainText()).containsOnlyOnce(GERMAN.privacyNoticeHeading());
    assertThat(hostile.html()).containsOnlyOnce(GERMAN.privacyNoticeHeading());
    assertThat(hostile.plainText()).containsOnlyOnce(GERMAN.privacyNoticeHeading());
  }

  /**
   * The operator processes a Träger's data on its behalf and must never be named as that Träger's
   * controller — not even when the Träger has entered no name and the footer falls back to the
   * operator's.
   */
  @Test
  void aTraegerWithoutItsOwnNameIsNotReplacedByThePlatformOwner() {
    BrandedEmail mail = render(traeger(new SenderOrganisation(null, "Nordstraße 5", null)), GERMAN);

    assertThat(noticeText(mail.plainText(), GERMAN))
        .contains("Verantwortlich für die Verarbeitung: " + GERMAN.unnamedController() + ".")
        .doesNotContain(SenderOrganisationFixture.PLATFORM_OWNER.name());
  }

  /** A brand or product name is never presented as the legal controller. */
  @Test
  void noEnteredOrganisationNamesNoBrandAsController() {
    BrandedEmail mail =
        render(SenderOrganisationFixture.nobody(), null, "Hallo", ACCEPT_URL, GERMAN);

    assertThat(noticeText(mail.plainText(), GERMAN))
        .contains("Verantwortlich für die Verarbeitung: " + GERMAN.unnamedController() + ".")
        .doesNotContain("Träger Nord e.V.")
        .doesNotContain("Online-Beratung");
  }

  /** A platform invitation (no Träger yet) names the platform owner with its entered details. */
  @Test
  void aPlatformInvitationNamesThePlatformOwner() {
    BrandedEmail mail =
        render(SenderOrganisationFixture.platformOwner(), null, "Hallo", ACCEPT_URL, GERMAN);

    assertThat(noticeText(mail.plainText(), GERMAN))
        .contains(
            "Verantwortlich für die Verarbeitung: ORISO, Betreiberweg 1, 10115 Berlin,"
                + " info@betreiber.example.");
  }

  /** The controller name is user-controlled data and must be escaped in the HTML part. */
  @Test
  void escapesTheControllerNameInHtml() {
    BrandedEmail mail = render(traegerNamed("A & B <script>e.V."), GERMAN);

    assertThat(noticeHtml(mail.html(), GERMAN))
        .doesNotContain("<script>e.V.")
        .contains("A &amp; B &lt;script&gt;e.V.");
  }

  /** A mail that is not an invitation (the DPA "contract signed" notice) gets no notice. */
  @Test
  void aMailThatIsNotAnInvitationCarriesNoNotice() {
    BrandedEmail withoutAction =
        render(traegerNamed("Träger Nord e.V."), TRAEGER_ID, "Hallo", null, GERMAN, null);
    BrandedEmail withAction =
        render(traegerNamed("Träger Nord e.V."), TRAEGER_ID, "Hallo", ACCEPT_URL, GERMAN, null);

    assertThat(withoutAction.html())
        .doesNotContain(GERMAN.privacyNoticeHeading())
        .doesNotContain("{{");
    assertThat(withoutAction.plainText()).doesNotContain(GERMAN.privacyNoticeHeading());
    assertThat(withAction.html()).doesNotContain(GERMAN.privacyNoticeHeading());
  }

  /** A legal name ending in an abbreviation does not print a double full stop. */
  @Test
  void aLegalNameEndingInAnAbbreviationKeepsOneFullStop() {
    BrandedEmail mail =
        render(traeger(new SenderOrganisation("Caritasverband Nord e.V.", null, null)), GERMAN);

    assertThat(noticeText(mail.plainText(), GERMAN))
        .contains("Verantwortlich für die Verarbeitung: Caritasverband Nord e.V. Die Daten")
        .doesNotContain("e.V..");
    assertThat(noticeHtml(mail.html(), GERMAN)).doesNotContain("e.V..");
  }

  /**
   * The first admin of a new Träger is invited before its tenant exists: the reserved id has no
   * Träger yet, so the platform owner — who entered the invitee — is named.
   */
  @Test
  void aReservedTraegerIdNamesThePlatformOwner() {
    BrandedEmail mail =
        render(
            SenderOrganisationFixture.platformOwner(),
            9_999L,
            "Hallo",
            ACCEPT_URL,
            GERMAN,
            new InviteNotice(9_999L, true));

    assertThat(noticeText(mail.plainText(), GERMAN))
        .contains("Verantwortlich für die Verarbeitung: ORISO, Betreiberweg 1");
  }

  /**
   * A further founding admin of a Träger that has since been created still carries the reservation
   * token, but the Träger exists now and is named — not the operator.
   */
  @Test
  void aReservedTraegerThatExistsByNowIsNamed() {
    BrandedEmail mail =
        render(
            traegerNamed("Träger Nord e.V."),
            TRAEGER_ID,
            "Hallo",
            ACCEPT_URL,
            GERMAN,
            new InviteNotice(TRAEGER_ID, true));

    assertThat(noticeText(mail.plainText(), GERMAN)).contains("Träger Nord e.V., Nordstraße 5");
  }

  /** An invitation without a usable link still says in its footer that it is an invitation. */
  @Test
  void anInvitationWithoutAButtonKeepsTheInvitationFooter() {
    BrandedEmail mail =
        render(traegerNamed("Träger Nord e.V."), TRAEGER_ID, "Hallo", "/relative", GERMAN);

    assertThat(mail.plainText())
        .contains(GERMAN.invitationNote())
        .doesNotContain(GERMAN.neutralNote());
  }

  /** An invitation whose accept URL is too malformed for a button still carries the notice. */
  @Test
  void anInvitationWithAMalformedAcceptUrlStillCarriesTheNotice() {
    BrandedEmail mail =
        render(traegerNamed("Träger Nord e.V."), TRAEGER_ID, "Hallo", "/onboarding/accept", GERMAN);

    assertThat(mail.html()).containsOnlyOnce(GERMAN.privacyNoticeHeading()).doesNotContain("{{");
    assertThat(mail.plainText()).containsOnlyOnce(GERMAN.privacyNoticeHeading());
  }

  /**
   * When the Träger cannot be read, the invitation fails instead of naming the wrong controller.
   */
  @Test
  void failsWhenTheControllerCannotBeResolved() {
    PlatformOperatorOrganisationClient platform = mock(PlatformOperatorOrganisationClient.class);
    when(platform.fetch()).thenReturn(Optional.of(SenderOrganisationFixture.PLATFORM_OWNER));
    TraegerOrganisationClient traeger = mock(TraegerOrganisationClient.class);
    when(traeger.fetch(TRAEGER_ID)).thenReturn(Optional.empty());
    when(traeger.legalEntity(TRAEGER_ID, false)).thenThrow(new IllegalStateException("unreadable"));
    when(emailBrandingResolver.resolvePendingTenant(any())).thenReturn(traegerBranding());
    InviteFrameMailRenderer renderer =
        InviteFrameMailRendererFixture.inviteFrameMailRenderer(
            emailBrandingResolver, new SenderOrganisationResolver(platform, traeger));

    assertThatThrownBy(
            () ->
                renderer.render(
                    "Einladung",
                    "Hallo",
                    ACCEPT_URL,
                    TRAEGER_ID,
                    GERMAN,
                    new InviteNotice(TRAEGER_ID)))
        .isInstanceOf(IllegalStateException.class);
  }

  /** The notice's own table row, from its heading to the end of that row. */
  private static String noticeHtml(String html, Labels labels) {
    int start = html.indexOf(labels.privacyNoticeHeading());
    assertThat(start).as("notice present").isNotNegative();
    return html.substring(start, html.indexOf("</tr>", start));
  }

  /** The notice's lines in the text part, up to the blank line that ends it. */
  private static String noticeText(String text, Labels labels) {
    int start = text.indexOf(labels.privacyNoticeHeading());
    assertThat(start).as("notice present").isNotNegative();
    return text.substring(start, text.indexOf("\n\n", start));
  }
}
