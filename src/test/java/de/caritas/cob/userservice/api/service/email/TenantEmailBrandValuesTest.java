package de.caritas.cob.userservice.api.service.email;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingFixture;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture;
import org.junit.jupiter.api.Test;

/**
 * The shared brand overlay of invite, DPA, existing-account setup, case handover, service notice
 * and appointment mails: a Träger's mail links to the Träger's own domain like its footer, a
 * platform mail to the platform URL.
 */
class TenantEmailBrandValuesTest {

  private final TenantEmailBrandValues values =
      new TenantEmailBrandValues(
          new OrisoEmailBrand(
              SenderOrganisationFixture.platformOwner(),
              EmailBrandingFixture.platform("https://app.example.org")),
          SenderOrganisationFixture.nobody(),
          "https://app.example.org");

  @Test
  void linksATraegersMailToTheTraegersDomain() {
    var branding =
        new EmailBranding(
            "Träger Nord",
            null,
            EmailBrandingFixture.TEST_COLOUR,
            "https://nord.app.example.org/impressum",
            "https://nord.app.example.org/datenschutz",
            null,
            null,
            "https://nord.app.example.org");

    var result = values.values(branding, null);

    assertThat(result.get("appUrl")).isEqualTo("https://nord.app.example.org");
    assertThat(result.get("unsubscribeUrl"))
        .isEqualTo("https://nord.app.example.org/profile/einstellungen/email");
  }

  @Test
  void linksAPlatformMailToThePlatform() {
    var result =
        values.values(EmailBrandingFixture.resolvedPlatform("https://app.example.org"), null);

    assertThat(result.get("appUrl")).isEqualTo("https://app.example.org");
    assertThat(result.get("settingsUrl"))
        .isEqualTo("https://app.example.org/profile/einstellungen/sicherheit");
  }
}
