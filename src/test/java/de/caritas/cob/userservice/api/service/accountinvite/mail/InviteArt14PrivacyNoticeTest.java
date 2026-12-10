package de.caritas.cob.userservice.api.service.accountinvite.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteFrameMailRenderer.Labels;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.email.layout.BrandedEmail;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisation;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationResolver;
import java.util.Map;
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
 */
@ExtendWith(MockitoExtension.class)
class InviteArt14PrivacyNoticeTest {

  private static final String ACCEPT_URL = "https://admin.example.org/onboarding/accept?token=tok";
  private static final String PRIVACY_URL = "https://nord.example.org/datenschutz";
  private static final long TRAEGER_ID = 42L;

  @Mock private EmailBrandingResolver emailBrandingResolver;

  private static EmailBranding traegerBranding() {
    return new EmailBranding(
        "Träger Nord e.V.", null, "#1c4f8f", "https://nord.example.org/impressum", PRIVACY_URL);
  }

  private BrandedEmail render(
      SenderOrganisationResolver senders, String body, String action, Labels labels) {
    when(emailBrandingResolver.resolvePendingTenant(any())).thenReturn(traegerBranding());
    return InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver, senders)
        .render("Einladung", body, action, TRAEGER_ID, labels);
  }

  private static SenderOrganisationResolver traegerSender(String traegerName) {
    return SenderOrganisationFixture.resolving(
        SenderOrganisationFixture.PLATFORM_OWNER,
        Map.of(TRAEGER_ID, new SenderOrganisation(traegerName, null, null)));
  }

  /** Every installed invite language has its own, complete notice wording. */
  @ParameterizedTest
  @EnumSource(Tone.class)
  void everyInviteLanguageDefinesTheNotice(Tone tone) {
    Labels labels = Labels.of(tone);

    assertThat(labels.privacyNoticeHeading()).isNotBlank();
    assertThat(labels.privacyNoticeLinkLabel()).isNotBlank();
    assertThat(labels.privacyNoticeText())
        .as("the notice names the controller")
        .contains(InviteFrameMailRenderer.CONTROLLER_TOKEN);
    if (tone != Tone.DE_FORMAL && tone != Tone.DE_INFORMAL) {
      assertThat(labels.privacyNoticeText())
          .as("a translated notice, not the German text copied into another language")
          .isNotEqualTo(Labels.of(Tone.DE_FORMAL).privacyNoticeText());
    }
  }

  /** The notice reaches both MIME parts of every invite language, with a working link. */
  @ParameterizedTest
  @EnumSource(Tone.class)
  void everyInviteMailCarriesTheNoticeInHtmlAndText(Tone tone) {
    Labels labels = Labels.of(tone);
    BrandedEmail mail = render(traegerSender("Träger Nord e.V."), "Hallo", ACCEPT_URL, labels);

    assertThat(mail.html())
        .contains(labels.privacyNoticeHeading())
        .contains("Träger Nord e.V.")
        .contains("<a href=\"" + PRIVACY_URL + "\"")
        .contains(labels.privacyNoticeLinkLabel())
        .doesNotContain(InviteFrameMailRenderer.CONTROLLER_TOKEN)
        .doesNotContain("{{");
    assertThat(mail.plainText())
        .contains(labels.privacyNoticeHeading())
        .contains("Träger Nord e.V.")
        .contains(labels.privacyNoticeLinkLabel() + ": " + PRIVACY_URL)
        .doesNotContain(InviteFrameMailRenderer.CONTROLLER_TOKEN);
  }

  /**
   * The notice is not part of the admin-editable template: an empty body, or a body that tries to
   * look like the end of the mail, still gets it — after the authored text, so it cannot be cut.
   */
  @Test
  void theNoticeDoesNotDependOnTheAuthoredText() {
    Labels german = Labels.of(Tone.DE_FORMAL);
    BrandedEmail empty = render(traegerSender("Träger Nord e.V."), "", ACCEPT_URL, german);
    BrandedEmail authored =
        render(
            traegerSender("Träger Nord e.V."),
            "Hallo,\n\nbitte nehmen Sie die Einladung an.",
            ACCEPT_URL,
            german);

    assertThat(empty.html()).contains(german.privacyNoticeHeading());
    assertThat(empty.plainText()).contains(german.privacyNoticeHeading());
    assertThat(authored.html().indexOf(german.privacyNoticeHeading()))
        .isGreaterThan(authored.html().indexOf("bitte nehmen Sie die Einladung an."));
  }

  /** The Träger that imported the counsellor is named; a tenant-admin invite names the operator. */
  @Test
  void namesTheSenderOrganisationAsController_andFallsBackToTheOperator() {
    Labels german = Labels.of(Tone.DE_FORMAL);

    BrandedEmail traeger = render(traegerSender("Träger Nord e.V."), "Hallo", ACCEPT_URL, german);
    BrandedEmail platform =
        render(SenderOrganisationFixture.platformOwner(), "Hallo", ACCEPT_URL, german);
    BrandedEmail nobody = render(SenderOrganisationFixture.nobody(), "Hallo", ACCEPT_URL, german);

    assertThat(noticeOf(traeger.plainText(), german)).contains("Träger Nord e.V.");
    assertThat(noticeOf(platform.plainText(), german))
        .contains(SenderOrganisationFixture.PLATFORM_OWNER.name());
    assertThat(noticeOf(nobody.plainText(), german))
        .as("no organisation data entered: the brand name, never an empty controller")
        .contains("Träger Nord e.V.");
  }

  /** The controller name is user-controlled data and must be escaped in the HTML part. */
  @Test
  void escapesTheControllerNameInHtml() {
    BrandedEmail mail =
        render(traegerSender("A & B <script>e.V."), "Hallo", ACCEPT_URL, Labels.of(Tone.DE_FORMAL));

    assertThat(mail.html()).doesNotContain("<script>e.V.").contains("A &amp; B &lt;script&gt;e.V.");
  }

  /** A mail without an invite action (the DPA "contract signed" notice) is not an invitation. */
  @Test
  void aMailWithoutAnInviteActionCarriesNoInviteNotice() {
    Labels german = Labels.of(Tone.DE_FORMAL);
    BrandedEmail mail = render(traegerSender("Träger Nord e.V."), "Hallo", null, german);

    assertThat(mail.html()).doesNotContain(german.privacyNoticeHeading());
    assertThat(mail.plainText()).doesNotContain(german.privacyNoticeHeading());
  }

  private static String noticeOf(String text, Labels labels) {
    int start = text.indexOf(labels.privacyNoticeHeading());
    assertThat(start).as("notice present").isNotNegative();
    return text.substring(start);
  }
}
