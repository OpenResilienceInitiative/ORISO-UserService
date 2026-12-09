package de.caritas.cob.userservice.api.service.journey;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RegistrationEntryTest {

  private static Map<String, Object> entry(String selection) {
    var entry = new HashMap<String, Object>();
    entry.put("topicSelection", selection);
    return entry;
  }

  @Test
  void theDefaultIsASingleTopic() {
    assertThatCode(() -> RegistrationEntry.check(RegistrationEntry.defaultEntry()))
        .doesNotThrowAnyException();
    org.assertj.core.api.Assertions.assertThat(
            RegistrationEntry.isMultiple(RegistrationEntry.defaultEntry()))
        .isFalse();
  }

  @Test
  void severalTopicsWithTextsPerLanguageAreAccepted() {
    var entry = entry("multiple");
    entry.put("topicsTitle", Map.of("de", "Welche Probleme?", "de@informal", "Welche?"));
    entry.put("topicsDescription", Map.of("en", "Tick all that apply"));
    entry.put("mainTitle", Map.of("tr", "x", "ti", "y", "ru", "z", "fr", "w"));
    entry.put("mainDescription", Map.of("de", "d".repeat(RegistrationEntry.MAX_DESCRIPTION)));
    assertThatCode(() -> RegistrationEntry.check(entry)).doesNotThrowAnyException();
    org.assertj.core.api.Assertions.assertThat(RegistrationEntry.isMultiple(entry)).isTrue();
  }

  @Test
  void anUnknownSelectionIsRefusedNamingTheField() {
    assertThatThrownBy(() -> RegistrationEntry.check(entry("several")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("entry.topicSelection");
    assertThatThrownBy(() -> RegistrationEntry.check(new HashMap<>()))
        .hasMessageContaining("entry.topicSelection");
  }

  @Test
  void topicPicturesMayBeShownOrHiddenWithEitherSelection() {
    for (var selection : java.util.List.of("single", "multiple")) {
      for (var icons : java.util.List.of("show", "hide")) {
        var entry = entry(selection);
        entry.put("topicIcons", icons);
        assertThatCode(() -> RegistrationEntry.check(entry)).doesNotThrowAnyException();
      }
    }
  }

  @Test
  void anUnknownTopicPictureSettingIsRefusedNamingTheField() {
    for (var icons : java.util.Arrays.asList("hidden", "", true, null)) {
      var entry = entry("single");
      entry.put("topicIcons", icons);
      assertThatThrownBy(() -> RegistrationEntry.check(entry))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("entry.topicIcons");
    }
  }

  @Test
  void anUnknownFieldIsRefused() {
    var entry = entry("single");
    entry.put("subtitle", Map.of("de", "x"));
    assertThatThrownBy(() -> RegistrationEntry.check(entry))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("subtitle");
  }

  @Test
  void aTextOutsideTheLanguagesOrTooLongIsRefusedNamingTheField() {
    var language = entry("multiple");
    language.put("mainTitle", Map.of("xx", "x"));
    assertThatThrownBy(() -> RegistrationEntry.check(language))
        .hasMessageContaining("entry.mainTitle")
        .hasMessageContaining("xx");

    var notText = entry("multiple");
    notText.put("topicsTitle", "Welche Probleme?");
    assertThatThrownBy(() -> RegistrationEntry.check(notText))
        .hasMessageContaining("entry.topicsTitle");

    var tooLong = entry("multiple");
    tooLong.put("topicsTitle", Map.of("de", "x".repeat(RegistrationEntry.MAX_TITLE + 1)));
    assertThatThrownBy(() -> RegistrationEntry.check(tooLong))
        .hasMessageContaining("entry.topicsTitle");
  }

  @Test
  void aMissingEntryIsRefused() {
    assertThatThrownBy(() -> RegistrationEntry.check(null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
