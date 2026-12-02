package de.caritas.cob.userservice.api.service.absence;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ORISO-Frontend#2500: the installed yearly absence mail, filled the way the check fills it. */
class AbsenceYearlyCheckTemplateTest {

  private static final String LINK = "https://admin.example.test/admin/users/consultants/c-1";

  private final OrisoEmailRenderer renderer = new OrisoEmailRenderer(true);

  @Test
  void everyLanguage_Should_ShowTheRows_WithNothingLeftOpen() {
    for (var tone : Tone.values()) {
      var row =
          Map.of("counsellorName", "<b>Anna & Co</b>", "absentSince", "–", "counsellorUrl", LINK);
      var fragments =
          Map.of(
              "absentCounsellorRowsHtml",
              AbsenceYearlyCheck.fill(renderer.fragment(AbsenceYearlyCheck.ROW_HTML), row, true),
              "absentCounsellorRowsText",
              AbsenceYearlyCheck.fill(renderer.fragment(AbsenceYearlyCheck.ROW_TEXT), row, false));

      var email = renderer.render(AbsenceYearlyCheck.TEMPLATE, tone, values(), fragments);

      assertThat(email.subject()).as(tone.directory()).isNotBlank().doesNotContain("Anna");
      assertThat(email.html())
          .as(tone.directory())
          .contains("&lt;b&gt;Anna &amp; Co&lt;/b&gt;", LINK, "https://admin.example.test/admin")
          .doesNotContain("<b>Anna")
          .doesNotContain("{{");
      assertThat(email.text())
          .as(tone.directory())
          .contains("- <b>Anna & Co</b>, –: " + LINK)
          .doesNotContain("{{");
    }
  }

  private static Map<String, String> values() {
    var values = new HashMap<String, String>();
    values.put("platformName", "Configured Service");
    values.put("offeringName", "Configured Service");
    values.put("operatorName", "");
    values.put("logoUrl", "");
    values.put("primaryColor", "#123456");
    values.put("accentColor", "#123456");
    values.put("orgName", "");
    values.put("orgAddress", "");
    values.put("contactLine", "");
    values.put("privacyUrl", "https://tenant.example.test/datenschutz");
    values.put("imprintUrl", "https://tenant.example.test/impressum");
    values.put("appUrl", "https://tenant.example.test");
    values.put("settingsUrl", "https://tenant.example.test/profile/einstellungen");
    values.put("unsubscribeUrl", "https://tenant.example.test/profile/einstellungen/email");
    values.put("adminUrl", "https://admin.example.test/admin/users/consultants");
    values.put("absentCount", "1");
    return values;
  }
}
