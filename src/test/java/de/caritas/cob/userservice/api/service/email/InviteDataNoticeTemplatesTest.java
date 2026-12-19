package de.caritas.cob.userservice.api.service.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * US#1029: every mail an invitee receives must carry the Art. 14 GDPR / § 16 KDG data-protection
 * notice, in every installed language. This fails as soon as a synced template or the exported
 * notice fragment of one language lacks it.
 *
 * <p>{@code konto-einrichten} carries the notice itself. {@code einladung-freitext} is also the
 * frame for plain notices without an invitation, so it carries the {@code {{dataNoticeBlock}}}
 * slot, which {@link OrisoEmailRenderer} fills from {@code fragments/data-notice.<tone>.*} for an
 * invitation only.
 */
class InviteDataNoticeTemplatesTest {

  private static final Path EMAILS = Path.of("src/main/resources/emails");
  static final String MARKER = "data-notice=\"art14\"";

  static List<String> tones() {
    return List.of("de-sie", "de-du", "en", "fr", "ru", "ti", "tr");
  }

  private static String read(String file) throws IOException {
    return Files.readString(EMAILS.resolve(file));
  }

  @ParameterizedTest
  @MethodSource("tones")
  void theInviteFrameLeavesTheNoticeSlotInBothParts(String tone) throws IOException {
    assertThat(read(tone + "/einladung-freitext.html")).contains("{{dataNoticeBlock}}");
    assertThat(read(tone + "/einladung-freitext.txt")).contains("{{dataNoticeBlock}}");
  }

  @ParameterizedTest
  @MethodSource("tones")
  void theExistingAccountMailCarriesTheNoticeInBothParts(String tone) throws IOException {
    assertThat(read(tone + "/konto-einrichten.html"))
        .contains(MARKER)
        .contains("{{dataControllerName}}");
    assertThat(read(tone + "/konto-einrichten.txt"))
        .contains("{{dataControllerName}}")
        .contains("{{privacyUrl}}");
  }

  @ParameterizedTest
  @MethodSource("tones")
  void theNoticeFragmentExistsForEveryLanguage(String tone) throws IOException {
    assertThat(read("fragments/data-notice." + tone + ".html"))
        .contains(MARKER)
        .contains("{{dataControllerName}}")
        .contains("{{privacyUrl}}")
        .contains("§ 16 KDG");
    assertThat(read("fragments/data-notice." + tone + ".txt"))
        .contains("{{dataControllerName}}")
        .contains("{{privacyUrl}}")
        .contains("§ 16 KDG");
  }

  /**
   * The existing-account mail is rendered with the sender block only; the controller the notice
   * names is derived from it, with the operator as fallback when no organisation was entered.
   */
  @Test
  void theExistingAccountMailNamesTheController_orFallsBackToTheOperator() {
    var renderer = new OrisoEmailRenderer();
    Map<String, String> values = new HashMap<>();
    values.put("platformName", "Online-Beratung");
    values.put("offeringName", "Online-Beratung");
    values.put("operatorName", "Betreiber e.V.");
    values.put("orgName", "Caritasverband Mainz");
    values.put("privacyUrl", "https://app.example.org/datenschutz");
    values.put("imprintUrl", "https://app.example.org/impressum");
    values.put("setupUrl", "https://app.example.org/setup?token=t");
    values.put("inviteExpiresAt", "10. August 2026");

    var named = renderer.render("konto-einrichten", OrisoEmailRenderer.Tone.DE_FORMAL, values);
    assertThat(named.html()).contains(MARKER).doesNotContain("{{dataControllerName}}");
    assertThat(named.text())
        .contains("Caritasverband Mainz hat uns Ihren Namen")
        .contains("Mehr dazu in der Datenschutzerklärung: https://app.example.org/datenschutz");

    values.put("orgName", "");
    var fallback = renderer.render("konto-einrichten", OrisoEmailRenderer.Tone.DE_FORMAL, values);
    assertThat(fallback.text()).contains("Betreiber e.V. hat uns Ihren Namen");

    // The account stays, so this variant promises no deletion date.
    assertThat(fallback.text()).doesNotContain("90 Tage");

    values.put("operatorName", " ");
    assertThatThrownBy(
            () -> renderer.render("konto-einrichten", OrisoEmailRenderer.Tone.DE_FORMAL, values))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("names no controller");
  }

  /**
   * The invitation notice promises deletion of unaccepted invitations after a fixed number of days
   * (pinned kit text, no placeholder). {@link InviteDataNoticeRetentionGuard} holds the purge
   * setting {@code account-invite.retention.days} to that number at startup; the copy of every
   * language and the shipped default must state the same number.
   */
  @ParameterizedTest
  @MethodSource("tones")
  void theRetentionTheNoticePromisesIsTheOneTheServiceEnforces(String tone) throws IOException {
    var properties = new java.util.Properties();
    try (var in = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
      properties.load(in);
    }
    String days = String.valueOf(InviteDataNoticeRetentionGuard.NOTICE_RETENTION_DAYS);
    assertThat(properties.getProperty("account-invite.retention.days")).isEqualTo(days);
    assertThat(read("fragments/data-notice." + tone + ".txt")).contains(" " + days + " ");
    assertThat(read("fragments/data-notice." + tone + ".html")).contains(" " + days + " ");
  }
}
