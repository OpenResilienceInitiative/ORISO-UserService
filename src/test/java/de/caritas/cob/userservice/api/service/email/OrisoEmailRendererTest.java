package de.caritas.cob.userservice.api.service.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neovisionaries.i18n.LanguageCode;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Renders against the templates this service actually ships, rather than against a fixture.
 *
 * <p>That is the point of the check: the templates are generated in ORISO-Frontend and copied in,
 * so the thing worth testing here is that the copy on the classpath is complete and that
 * substitution does not corrupt it.
 */
class OrisoEmailRendererTest {

  private final OrisoEmailRenderer renderer = new OrisoEmailRenderer();

  @Test
  void pendingLocalesUseReviewedCopyUnlessDevExplicitlyOptsIn() {
    var devRenderer = new OrisoEmailRenderer(true);
    var reviewed = renderer.render("willkommen", OrisoEmailRenderer.Tone.DE_FORMAL, brand());

    for (var tone :
        List.of(
            OrisoEmailRenderer.Tone.FR,
            OrisoEmailRenderer.Tone.RU,
            OrisoEmailRenderer.Tone.TI,
            OrisoEmailRenderer.Tone.TR)) {
      var defaultMail = renderer.render("willkommen", tone, brand());
      assertThat(defaultMail).as("unreviewed %s uses reviewed copy", tone).isEqualTo(reviewed);

      var devMail = devRenderer.render("willkommen", tone, brand());
      assertThat(devMail.subject()).isNotEqualTo(reviewed.subject());
      assertThat(devMail.html()).contains("<html lang=\"" + tone.directory() + "\"");
      assertThat(devMail.text()).isNotEqualTo(reviewed.text());
    }
  }

  private static Map<String, String> brand() {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("platformName", "Online-Beratung");
    values.put("orgName", "Caritasverband Mainz");
    values.put("orgAddress", "Bahnhofstraße 6, 55116 Mainz");
    values.put("contactLine", "kontakt@example.org");
    values.put("logoUrl", "https://cdn.example.org/logo.png");
    values.put("primaryColor", "#a5000a");
    values.put("accentColor", "#cc1e1c");
    values.put("privacyUrl", "https://example.org/datenschutz");
    values.put("imprintUrl", "https://example.org/impressum");
    values.put("settingsUrl", "https://example.org/settings");
    values.put("unsubscribeUrl", "https://example.org/settings/notifications");
    values.put("appUrl", "https://example.org");
    return values;
  }

  /**
   * The generated templates hardcode a white button label. The label is derived from the brand
   * colour like the web app's on-primary (ADR-026 amendment 2026-10-02), in every shipped tone.
   */
  @Test
  void buttonLabelIsDerivedFromTheBrandColourInEveryTone() {
    for (var tone : OrisoEmailRenderer.Tone.values()) {
      Map<String, String> light = brand();
      light.put("primaryColor", "#f8e71c");
      light.put("accentColor", "#f8e71c");
      light.put("loginUrl", "https://example.org/login?token=abc");
      light.put("expiryMinutes", "15");
      Map<String, String> dark = new LinkedHashMap<>(light);
      dark.put("primaryColor", "#1c4f8f");
      dark.put("accentColor", "#1c4f8f");

      var yellow = renderer.render("anmeldelink", tone, light).html();
      var blue = renderer.render("anmeldelink", tone, dark).html();

      assertThat(yellow)
          .as("tone %s keeps the tenant colour on the button", tone)
          .contains("bgcolor=\"#f8e71c\" style=\"background-color:#f8e71c;")
          .contains("font-weight:600;color:#1f1c00;text-decoration:none")
          .doesNotContain("font-weight:600;color:#ffffff;text-decoration:none")
          .doesNotContain("{{");
      assertThat(blue)
          .as("tone %s keeps a white label on a dark colour", tone)
          .contains("font-weight:600;color:#ffffff;text-decoration:none");
    }
  }

  @Test
  void textLinksInBrandColourAreDarkenedButTheButtonIsNot() {
    Map<String, String> values = brand();
    values.put("primaryColor", "#f8e71c");
    values.put("accentColor", "#f8e71c");
    values.put("actionUrl", "https://example.org/accept");
    values.put("actionLabel", "Annehmen");
    values.put("fallbackHint", "Oder kopieren:");
    values.put("assurance", "Nicht weitergeben.");
    values.put("subject", "Einladung");
    values.put("preheader", "Hallo");
    values.put("footerNote", "Einladung");

    var html =
        renderer
            .render(
                "einladung-freitext",
                OrisoEmailRenderer.Tone.DE_FORMAL,
                values,
                Map.of("bodyHtml", "<p>Hallo</p>", "bodyText", "Hallo"))
            .html();

    assertThat(html).contains("background-color:#f8e71c;border-radius:999px;");
    assertThat(html).doesNotContain("color:#f8e71c;text-decoration:underline");
    assertThat(html)
        .containsPattern("color:#[0-9a-f]{6};text-decoration:underline;word-break:break-all");
  }

  @Test
  void aCallerThatSuppliesItsOwnLabelColourKeepsIt() {
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login?token=abc");
    values.put("expiryMinutes", "15");
    values.put("primaryTextColor", "#010203");
    values.put("primaryLinkColor", "#040506");

    var html = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values).html();

    assertThat(html).contains("font-weight:600;color:#010203;text-decoration:none");
  }

  @Test
  void aPrimaryColourWithoutHashIsWrittenBackAsValidCss() {
    for (boolean rolesSupplied : new boolean[] {false, true}) {
      Map<String, String> values = brand();
      values.put("primaryColor", "f8e71c");
      values.put("loginUrl", "https://example.org/login?token=abc");
      values.put("expiryMinutes", "15");
      if (rolesSupplied) {
        values.put("primaryTextColor", "#010203");
        values.put("primaryLinkColor", "#040506");
      }

      var html = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values).html();

      assertThat(html)
          .as("roles supplied: %s", rolesSupplied)
          .contains("background-color:#f8e71c;")
          .doesNotContain("background-color:f8e71c")
          .doesNotContain("bgcolor=\"f8e71c\"");
    }
  }

  @Test
  void rendersBothMimePartsAndTheSubject() {
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login?token=abc");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.subject()).isEqualTo("Ihr Anmeldelink für Online-Beratung");
    assertThat(email.html()).startsWith("<!DOCTYPE html>").contains("Ihr Anmeldelink");
    assertThat(email.html()).contains("https://example.org/login?token=abc");
    assertThat(email.text()).contains("Ihr Anmeldelink").doesNotContain("<table");
  }

  @Test
  void leavesNoPlaceholderBehindWhenEveryValueIsSupplied() {
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html()).doesNotContain("{{");
    assertThat(email.text()).doesNotContain("{{");
  }

  @Test
  void requestedContactSheetOmitsUnmaintainedFieldsInEveryLanguage() {
    for (var tone : OrisoEmailRenderer.Tone.values()) {
      Map<String, String> values = brand();
      values.put("consultantName", "Centre");
      values.put("consultantPhone", "+49 30 123");
      values.put("consultantHours", "");
      values.put("consultantEmail", "");
      values.put("messageUrl", "https://example.org/sessions/user/view/session/42");

      var email = renderer.render("beraterin-kontakt", tone, values);

      assertThat(email.html()).contains("+49 30 123").doesNotContain("{{", "bookingUrl");
      assertThat(email.text()).contains("+49 30 123").doesNotContain("{{", "bookingUrl");
      assertThat(email.html().split("class=\"row-value\"", -1)).hasSize(3);
    }
  }

  @Test
  void keepsAnUnsuppliedPlaceholderVisibleRatherThanBlankingIt() {
    // A visible {{expiryMinutes}} in a sent mail is a bug report. A silent blank
    // is a mail that quietly says the link expires in "" minutes.
    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, brand());

    assertThat(email.html()).contains("{{expiryMinutes}}");
  }

  @Test
  void escapesMarkupInTheHtmlPartButNotInTheTextPart() {
    Map<String, String> values = brand();
    values.put("username", "<b>Ann & Bob</b>");
    values.put("appUrl", "https://example.org");

    var email = renderer.render("email-geaendert", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html()).contains("&lt;b&gt;Ann &amp; Bob&lt;/b&gt;").doesNotContain("<b>Ann");
    assertThat(email.text()).contains("<b>Ann & Bob</b>");
  }

  @Test
  void selectsEveryStoredLanguageWithoutGermanFallback() {
    assertThat(OrisoEmailRenderer.Tone.of(LanguageCode.de))
        .isEqualTo(OrisoEmailRenderer.Tone.DE_FORMAL);
    assertThat(OrisoEmailRenderer.Tone.of(LanguageCode.en)).isEqualTo(OrisoEmailRenderer.Tone.EN);
    assertThat(OrisoEmailRenderer.Tone.of(LanguageCode.fr)).isEqualTo(OrisoEmailRenderer.Tone.FR);
    assertThat(OrisoEmailRenderer.Tone.of(LanguageCode.ru)).isEqualTo(OrisoEmailRenderer.Tone.RU);
    assertThat(OrisoEmailRenderer.Tone.of(LanguageCode.ti)).isEqualTo(OrisoEmailRenderer.Tone.TI);
    assertThat(OrisoEmailRenderer.Tone.of(LanguageCode.tr)).isEqualTo(OrisoEmailRenderer.Tone.TR);
    assertThatThrownBy(() -> OrisoEmailRenderer.Tone.of(null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("language");
  }

  @Test
  void knowsWhichOccasionsCarryNoUnsubscribeLink() {
    // ADR-019: a security or legal mail has no switch behind the link, so it
    // must not offer one.
    assertThat(renderer.isUnsubscribable("anmeldelink")).isFalse();
    assertThat(renderer.isUnsubscribable("einmalcode")).isFalse();
    assertThat(renderer.isUnsubscribable("avv-unterschrift")).isFalse();
    assertThat(renderer.isUnsubscribable("team-aenderung")).isTrue();
  }

  @Test
  void securityMailsDoNotLinkToASettingsScreenThatHasNoSwitch() {
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html()).doesNotContain("https://example.org/settings/notifications");
  }

  @Test
  void tellsTheUnsubscribeLinkWhichMailItCameFrom() {
    // A footer link that lands on a settings screen full of switches leaves the
    // recipient to work out which one produced the mail in their hand.
    Map<String, String> values = brand();
    values.put("teamChangeStatement", "Etwas hat sich geändert.");
    values.put("caseReference", "#1");
    values.put("teamChangedAt", "heute");

    var email = renderer.render("team-aenderung", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html())
        .contains("https://example.org/settings/notifications?mail=team-aenderung");
  }

  @Test
  void rendersEveryCallOccasionInEveryToneFromNativeResources() {
    var devRenderer = new OrisoEmailRenderer(true);
    Map<String, Map<OrisoEmailRenderer.Tone, String>> subjects =
        Map.of(
            "anruf-erinnerung",
                Map.of(
                    OrisoEmailRenderer.Tone.DE_FORMAL, "Eine Sitzung beginnt bald",
                    OrisoEmailRenderer.Tone.DE_INFORMAL, "Eine Sitzung beginnt bald",
                    OrisoEmailRenderer.Tone.EN, "A session is starting soon",
                    OrisoEmailRenderer.Tone.FR, "Une session va bientôt commencer",
                    OrisoEmailRenderer.Tone.RU, "Сеанс скоро начнётся",
                    OrisoEmailRenderer.Tone.TI, "እቲ ክፍለ ጊዜ ቀልጢፉ ክጅምር እዩ",
                    OrisoEmailRenderer.Tone.TR, "Bir oturum yakında başlayacak"),
            "anruf-einladung",
                Map.of(
                    OrisoEmailRenderer.Tone.DE_FORMAL, "Sie wurden zu einer Sitzung eingeladen",
                    OrisoEmailRenderer.Tone.DE_INFORMAL, "Du wurdest zu einer Sitzung eingeladen",
                    OrisoEmailRenderer.Tone.EN, "You have been invited to a session",
                    OrisoEmailRenderer.Tone.FR, "Vous êtes invité à une session",
                    OrisoEmailRenderer.Tone.RU, "Вас пригласили на сеанс",
                    OrisoEmailRenderer.Tone.TI, "ናብ ክፍለ ጊዜ ተዓዲምኩም",
                    OrisoEmailRenderer.Tone.TR, "Bir oturuma davet edildiniz"),
            "anruf-verpasst",
                Map.of(
                    OrisoEmailRenderer.Tone.DE_FORMAL, "Sie haben einen Anruf verpasst",
                    OrisoEmailRenderer.Tone.DE_INFORMAL, "Du hast einen Anruf verpasst",
                    OrisoEmailRenderer.Tone.EN, "You missed a call",
                    OrisoEmailRenderer.Tone.FR, "Vous avez manqué un appel",
                    OrisoEmailRenderer.Tone.RU, "Вы пропустили звонок",
                    OrisoEmailRenderer.Tone.TI, "ጻውዒት ሓሊፉኩም",
                    OrisoEmailRenderer.Tone.TR, "Bir aramayı kaçırdınız"));

    for (var occasion : subjects.entrySet()) {
      for (var toneAndSubject : occasion.getValue().entrySet()) {
        Map<String, String> values = brand();
        values.put("callUrl", "https://example.org/calls/open?room=alpha&via=matrix");

        var email = devRenderer.render(occasion.getKey(), toneAndSubject.getKey(), values);

        assertThat(email.subject()).isEqualTo(toneAndSubject.getValue()).doesNotContain("{{");
        assertThat(email.html())
            .contains("https://example.org/calls/open?room=alpha&amp;via=matrix")
            .contains("https://example.org/settings/notifications?mail=" + occasion.getKey())
            .doesNotContain("{{");
        assertThat(email.text())
            .contains("https://example.org/calls/open?room=alpha&via=matrix")
            .contains("https://example.org/settings/notifications?mail=" + occasion.getKey())
            .doesNotContain("{{");
      }
    }
  }

  @Test
  void existingAppointmentStillRendersCompletelyInEveryTone() {
    for (OrisoEmailRenderer.Tone tone : OrisoEmailRenderer.Tone.values()) {
      Map<String, String> values = brand();
      values.put("appointmentDate", "4 August 2026");
      values.put("appointmentTime", "14:30");
      values.put("appointmentType", "Video call");
      values.put("locationName", "Online counselling");
      values.put("locationAddress", "Secure account");
      values.put("appointmentUrl", "https://example.org/appointments/42?view=detail&from=mail");
      values.put("mapUrl", "https://example.org/map?q=mainz&zoom=12");

      // Unreviewed tones would fall back to German; render each tone as written.
      var email = new OrisoEmailRenderer(true).render("termin", tone, values);

      // ORISO-UserService#1874: the mail names no date, time, type or place, even when a caller
      // still hands them over; the appointment link leads to sign-in.
      assertThat(email.subject() + email.html() + email.text())
          .doesNotContain(
              "4 August 2026", "14:30", "Video call", "Online counselling", "Secure account");
      assertThat(email.subject()).doesNotContain("{{");
      assertThat(email.html())
          .contains("https://example.org/appointments/42?view=detail&amp;from=mail")
          .contains("https://example.org/settings/notifications?mail=termin")
          .doesNotContain("{{");
      assertThat(email.text())
          .contains("https://example.org/appointments/42?view=detail&from=mail")
          .doesNotContain("https://example.org/map")
          .contains("https://example.org/settings/notifications?mail=termin")
          .doesNotContain("{{");
    }
  }

  @Test
  void doesNotDecorateALinkASecurityMailNeverCarries() {
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html()).doesNotContain("mail=anmeldelink");
  }

  @Test
  void saysWhichTemplateIsMissingRatherThanFailingObscurely() {
    assertThatThrownBy(
            () -> renderer.render("no-such-mail", OrisoEmailRenderer.Tone.DE_FORMAL, brand()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no-such-mail");
  }

  @Test
  void everyTemplateInTheCatalogueRendersInEveryTone() {
    List<String> templateIds = catalogueTemplateIds();
    assertThat(templateIds).as("catalogue.json mails").isNotEmpty();
    var devRenderer = new OrisoEmailRenderer(true);

    for (String id : templateIds) {
      for (OrisoEmailRenderer.Tone tone : OrisoEmailRenderer.Tone.values()) {
        var email = devRenderer.render(id, tone, brand());
        assertThat(email.subject()).as("subject of %s/%s", id, tone).isNotBlank();
        assertThat(email.html()).as("html of %s/%s", id, tone).contains("<!DOCTYPE html>");
        assertThat(email.text()).as("text of %s/%s", id, tone).isNotBlank();
      }
    }
  }

  /**
   * Every mail id in catalogue.json, read independently of {@link OrisoEmailRenderer} — the point
   * is to notice a template that catalogue.json lists but the classpath copy is missing, which a
   * hand-picked subset id list cannot catch.
   */
  private static List<String> catalogueTemplateIds() {
    try (InputStream in =
        OrisoEmailRendererTest.class.getResourceAsStream("/emails/catalogue.json")) {
      JsonNode mails = new ObjectMapper().readTree(in).path("mails");
      List<String> ids = new ArrayList<>();
      for (Iterator<String> it = mails.fieldNames(); it.hasNext(); ) {
        ids.add(it.next());
      }
      return ids;
    } catch (IOException e) {
      throw new IllegalStateException("could not read emails/catalogue.json for the test", e);
    }
  }

  @Test
  void rendersTheLogoImageWhenALogoUrlIsConfigured() {
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html())
        .contains("<img src=\"https://cdn.example.org/logo.png\"")
        .doesNotContain("{{logoCell}}");
  }

  @Test
  void paintsTheLogoBoxInThePageColourSoABlockedImageShowsNoColouredBox() {
    // Frank, 2026-10-09: with remote images blocked, clients draw their own coloured
    // placeholder for the logo. The image background matches the page, so it blends in.
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    String html = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values).html();
    String img = html.substring(html.indexOf("<img"), html.indexOf('>', html.indexOf("<img")) + 1);

    assertThat(img).contains("background:#f2efef");
  }

  @Test
  void showsTheNameBesideADecorativeLogoSoAFailedImageRepeatsNothing() {
    // Frank, 2026-09-23: logo AND name. The name is text in the next cell, so the
    // logo is decorative: alt="" and never the platform name a second time.
    Map<String, String> values = brand();
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    String html = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values).html();
    String img = html.substring(html.indexOf("<img"), html.indexOf('>', html.indexOf("<img")) + 1);

    assertThat(img)
        .contains(" alt=\"\"")
        .contains("height=\"48\"")
        .contains("width:auto;height:48px;max-width:none")
        .doesNotContain("width=\"")
        .contains("border:0")
        .doesNotContain("Online-Beratung");
    assertThat(html.substring(html.indexOf("<img"))).contains(">Online-Beratung</td>");
  }

  @Test
  void scalesKnownLogoShapesTo48PixelsWithoutSquashing() {
    for (int[] dimensions :
        List.of(new int[] {1, 2}, new int[] {1, 1}, new int[] {3, 1}, new int[] {6, 1})) {
      Map<String, String> values = brand();
      values.put("logoWidth", Integer.toString(dimensions[0]));
      values.put("logoHeight", Integer.toString(dimensions[1]));
      String html =
          renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values).html();
      int width = 48 * dimensions[0] / dimensions[1];
      assertThat(html).contains("width=\"" + width + "\" height=\"48\"");
      assertThat(html).contains("width:" + width + "px;height:48px;");
      if (dimensions[0] > 3 * dimensions[1]) {
        assertThat(html)
            .contains("class=\"logo-cell logo-cell-wide\"")
            .contains(
                "class=\"sp logo-header logo-header-wide\"",
                "class=\"logo-wordmark logo-wordmark-wide\"")
            .contains(
                ".logo-cell-wide{display:block !important;padding-right:0 !important;"
                    + "padding-bottom:8px !important}",
                ".logo-wordmark-wide{display:block !important}")
            .doesNotContainPattern("\\.logo-wordmark[^{]*\\{[^}]*display:none")
            .contains(">Online-Beratung</td>")
            .contains("alt=\"Online-Beratung\"");
      } else {
        assertThat(html).doesNotContain("class=\"logo-cell logo-cell-wide\"");
      }
    }
  }

  @Test
  void ignoresInvalidLogoDimensionsWithoutHidingTheName() {
    for (String dimension : java.util.Arrays.asList(null, "0", "-1", "NaN", "Infinity", "broken")) {
      Map<String, String> values = brand();
      values.put("logoWidth", dimension);
      values.put("logoHeight", "1");
      String html =
          renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values).html();
      assertThat(html)
          .contains("width:auto;height:48px;")
          .doesNotContain("class=\"logo-cell logo-cell-wide\"");
    }
  }

  @Test
  void omitsTheLogoImageEntirelyWhenNoLogoUrlIsConfigured() {
    // email.brand.logo-url defaults to empty and is not set on any environment. An
    // <img src=""> renders as a broken-image icon next to the platform name, so a
    // blank logo URL must remove the image cell altogether and leave the text
    // wordmark to carry the header on its own.
    for (String id : catalogueTemplateIds()) {
      for (OrisoEmailRenderer.Tone tone : OrisoEmailRenderer.Tone.values()) {
        Map<String, String> values = brand();
        values.put("logoUrl", "");

        var email = renderer.render(id, tone, values);

        assertThat(email.html())
            .as("html of %s/%s with a blank logo URL", id, tone)
            .doesNotContain("<img")
            .doesNotContain("{{logoCell}}")
            .contains("Online-Beratung");
      }
    }
  }

  @Test
  void omitsTheLogoImageWhenTheValuesCarryNoLogoUrlAtAll() {
    Map<String, String> values = brand();
    values.remove("logoUrl");
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html()).doesNotContain("<img").doesNotContain("{{logoCell}}");
  }

  @Test
  void roundedBorderedTablesOptOutOfTheCollapsedBorderModel() {
    // The shared stylesheet sets table{border-collapse:collapse}, and CSS gives
    // border-radius no effect on a collapsed-border table: Roundcube (and every
    // engine following the spec) rounds the background but draws the 1px border
    // square. Each table combining a radius with a border must therefore carry
    // border-collapse:separate inline.
    Pattern table = Pattern.compile("<table[^>]*>");
    for (String id : catalogueTemplateIds()) {
      for (OrisoEmailRenderer.Tone tone : OrisoEmailRenderer.Tone.values()) {
        var email = renderer.render(id, tone, brand());
        Matcher tables = table.matcher(email.html());
        while (tables.find()) {
          String tag = tables.group();
          if (tag.contains("border-radius") && tag.contains("border:1px")) {
            assertThat(tag)
                .as("rounded bordered table in %s/%s", id, tone)
                .contains("border-collapse:separate");
          }
        }
      }
    }
  }

  /**
   * Frank, 2026-09-23: a sender value nobody entered is left out — the footer never shows a sample
   * address or an empty line where it would have been.
   */
  @Test
  void omitsEachSenderLine_When_itsValueIsBlank() {
    Map<String, String> values = brand();
    values.put("orgAddress", "");
    values.put("contactLine", "");
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html())
        .contains(">Caritasverband Mainz</div>")
        .doesNotContain("<div style=\"padding-top:2px;\"></div>")
        .doesNotContain("<div></div>");
    assertThat(email.text())
        .contains(
            "\nCaritasverband Mainz\n\nOnline-Beratung ist ein Angebot von Caritasverband"
                + " Mainz.\n")
        .doesNotContain("\n\n\n");
  }

  @Test
  void omitsTheOrganisationAndTheOfferedByLine_When_noSenderIsKnown() {
    Map<String, String> values = brand();
    values.put("orgName", "");
    values.put("orgAddress", "");
    values.put("contactLine", "");
    values.put("loginUrl", "https://example.org/login");
    values.put("expiryMinutes", "15");

    var email = renderer.render("anmeldelink", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html())
        .doesNotContain("ist ein Angebot von")
        .doesNotContain("line-height:20px;\"></div>")
        .contains(">Datenschutz</a>");
    assertThat(email.text())
        .doesNotContain("ist ein Angebot von")
        .contains("Datenschutz")
        .doesNotContain("\n\n\n");
  }

  /** A contract mail whose operator is unknown drops the sentence rather than "zwischen und". */
  @Test
  void dropsTheContractSentence_When_theOperatorIsUnknown() {
    Map<String, String> values = brand();
    values.put("orgName", "");
    values.put("tenantName", "Träger Nord");
    values.put("tenantNameDative", "Träger Nord");
    values.put("dpaUrl", "https://example.org/dpa-sign/t");
    values.put("dpaProvidedAt", "23.09.2026, 10:15 Uhr");
    values.put("dpaExpiresAt", "07.10.2026, 10:15 Uhr");
    values.put("offeringName", "Online-Beratung");

    var email = renderer.render("avv-unterschrift", OrisoEmailRenderer.Tone.DE_FORMAL, values);

    assertThat(email.html() + email.text())
        .doesNotContain("zwischen  und")
        .doesNotContain("Vertragsverhältnis zwischen");
  }
}
