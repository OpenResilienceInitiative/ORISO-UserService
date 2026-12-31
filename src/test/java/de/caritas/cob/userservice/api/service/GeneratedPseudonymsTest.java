package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.text.Normalizer;
import org.junit.jupiter.api.Test;

class GeneratedPseudonymsTest {
  private final GeneratedPseudonyms vocabulary = new GeneratedPseudonyms();

  @Test
  void canonicalHandleSetMatchesTheActualFrontendFunctionExactly() throws Exception {
    var fixture =
        new ObjectMapper()
            .readTree(getClass().getResourceAsStream("/identity/frontend-generated-handles.json"));
    var bases = vocabulary.handleBasesSnapshot();
    assertThat(bases)
        .allSatisfy(base -> assertThat(vocabulary.containsHandle(base + "_1000")).isTrue());
    assertThat(fixture.get("formatVersion").asInt()).isEqualTo(1);
    assertThat(bases.size()).isEqualTo(fixture.get("count").asInt());
    String canonical = String.join("\n", bases.stream().sorted().toList()) + "\n";
    byte[] digest =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(java.util.HexFormat.of().formatHex(digest))
        .isEqualTo(fixture.get("sha256").asText());
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> bases.add("unapproved"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void germanUmlautsUseTheFrontendSpellingRatherThanDroppingDots() {
    assertThat(vocabulary.contains("loewe_mika_1234")).isTrue();
    assertThat(vocabulary.contains("baer_mika_1234")).isTrue();
  }

  @Test
  void cyrillicAnimalsUseTheArtworkWordTheFrontendWrites() {
    assertThat(vocabulary.containsHandle("owl_slava_1234")).isTrue();
    assertThat(vocabulary.containsHandle("nightingale_slava_1234")).isTrue();
    assertThat(vocabulary.containsHandle("owl_personal_1234")).isFalse();
  }

  @Test
  void cyrillicGivenNamesAreSpelledInLatinLikeTheFrontend() {
    // ORISO-Frontend#3011: "Женя" stays in the display name, the User-ID carries "zhenya".
    assertThat(GeneratedPseudonyms.handleBase("swallow", "Женя")).isEqualTo("swallow_zhenya");
    assertThat(GeneratedPseudonyms.handleBase("owl", "Валя")).isEqualTo("owl_valya");
    assertThat(GeneratedPseudonyms.handleBase("owl", "Їжак Щука Ёж"))
        .isEqualTo("owl_yizhak_shchuka_yozh");
    assertThat(GeneratedPseudonyms.handleBase("owl", "Ґанна Єва Ірина"))
        .isEqualTo("owl_ganna_yeva_irina");
    assertThat(GeneratedPseudonyms.handleBase("owl", "Подъезд Соль")).isEqualTo("owl_podezd_sol");
    assertThat(vocabulary.containsHandle("swallow_zhenya_1234")).isTrue();
    assertThat(vocabulary.containsHandle("owl_valya_1234")).isTrue();
    assertThat(vocabulary.containsHandle("owl_zhenyaa_1234")).isFalse();
  }

  @Test
  void stillAcceptsHandlesOfFrontendsThatDroppedTheCyrillicGivenName() {
    // Tabs opened before ORISO-Frontend#3011 still send the animal alone.
    assertThat(vocabulary.containsHandle("owl_1234")).isTrue();
    assertThat(vocabulary.containsHandle("swallow_1234")).isTrue();
    assertThat(vocabulary.handleBasesSnapshot()).doesNotContain("owl", "swallow");
  }

  @Test
  void stillAcceptsHandlesOfFrontendsThatDroppedTheCyrillicAnimal() {
    assertThat(vocabulary.containsHandle("slava_1234")).isTrue();
    assertThat(vocabulary.handleBasesSnapshot()).doesNotContain("slava");
  }

  @Test
  void supportsEveryCuratedLocaleAndBothGenderGroupsWithUnicode() throws Exception {
    var languages =
        new ObjectMapper()
            .readTree(getClass().getResourceAsStream("/identity/pseudonym-vocabulary.json"))
            .get("languages");
    assertThat(languages.size()).isEqualTo(6);
    for (var language : languages) {
      for (var group : language.get("groups")) {
        for (var animal : group.get("animals")) {
          String full =
              group.get("adjectives").get(0).asText()
                  + " "
                  + animal.asText()
                  + " "
                  + language.get("names").get(0).asText();
          assertThat(vocabulary.contains(full)).as(full).isTrue();
          assertThat(vocabulary.contains(Normalizer.normalize(full, Normalizer.Form.NFD))).isTrue();
        }
      }
    }
  }

  @Test
  void handlesMatchTheRegistrationUsernameFormatAndCannotCarryArbitraryText() {
    assertThat(vocabulary.contains("katze_mika_1234")).isTrue();
    assertThat(vocabulary.contains("oriso_9999")).isTrue();
    assertThat(vocabulary.containsHandle("Behutsames Pferd Jules")).isFalse();
    for (var invalid :
        new String[] {
          "Dr Alice Personal",
          "katze_mika",
          "katze_mika_0000",
          "katze_mika_12345",
          "katze_mika_1234 extra",
          "<script>",
          " ruhige Katze Mika",
          ""
        }) {
      assertThat(vocabulary.contains(invalid)).as(invalid).isFalse();
    }
  }

  @Test
  void acceptsTheGeometryAndPersonsNamesTheFrontendRolls() {
    // ORISO-Admin#1527 / ORISO-Frontend#3104: colour + shape, colour + given name.
    assertThat(vocabulary.containsHandle("blau_kreis_4821")).isTrue();
    assertThat(vocabulary.containsHandle("blue_circle_4821")).isTrue();
    assertThat(vocabulary.containsHandle("blau_mika_4821")).isTrue();
    assertThat(vocabulary.containsHandle("blue_zhenya_4821")).isTrue();
    assertThat(vocabulary.contains("Blauer Kreis 4821")).isTrue();
    assertThat(vocabulary.contains("Blau Mika 4821")).isTrue();
  }

  @Test
  void refusesSetNamesTheFrontendNeverRolls() {
    // Symbol pairs are never rolled, and a set name always carries its four digits.
    assertThat(vocabulary.containsHandle("gelb_stern_4821")).isFalse();
    assertThat(vocabulary.containsHandle("rosa_dreieck_4821")).isFalse();
    assertThat(vocabulary.containsHandle("azul_cruz_4821")).isFalse();
    assertThat(vocabulary.containsHandle("blau_kreis_99")).isFalse();
    assertThat(vocabulary.contains("Gelber Stern 4821")).isFalse();
    assertThat(vocabulary.contains("Blauer Kreis")).isFalse();
    assertThat(vocabulary.contains("Blauer Kreis 0821")).isFalse();
  }

  @Test
  void refusesATriangleInEveryColour() throws Exception {
    // Coloured triangles were badges in the Nazi camps; the Frontend no longer rolls the shape.
    assertThat(vocabulary.containsHandle("blau_dreieck_4821")).isFalse();
    assertThat(vocabulary.containsHandle("vert_triangle_4821")).isFalse();
    assertThat(vocabulary.containsHandle("blue_triangle_4821")).isFalse();
    assertThat(vocabulary.contains("Blaues Dreieck 4821")).isFalse();
    var setNames =
        new ObjectMapper()
            .readTree(getClass().getResourceAsStream("/identity/set-pseudonym-names.json"));
    for (var list : new String[] {"handleBases", "displayNames"}) {
      assertThat(setNames.get(list)).isNotEmpty();
      assertThat(setNames.get(list))
          .extracting(name -> name.asText().toLowerCase(java.util.Locale.ROOT))
          .noneMatch(name -> name.matches(".*(dreieck|tri[aá]ng|треугольник|трикутник).*"));
    }
  }
}
