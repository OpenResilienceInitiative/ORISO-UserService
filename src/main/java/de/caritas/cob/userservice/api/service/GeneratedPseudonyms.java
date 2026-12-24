package de.caritas.cob.userservice.api.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Accepts the two documented generator formats, never a client-provided "generated" flag. */
@Component
public final class GeneratedPseudonyms {
  /**
   * Cyrillic to Latin for the given name in the User-ID, as ORISO-Frontend#3011 writes it: Russian
   * spelling plus the Ukrainian letters. A Cyrillic letter without an entry stays and the slug
   * drops it, like the Frontend.
   */
  private static final Map<Character, String> CYRILLIC_TO_LATIN =
      Map.ofEntries(
          Map.entry('а', "a"),
          Map.entry('б', "b"),
          Map.entry('в', "v"),
          Map.entry('г', "g"),
          Map.entry('ґ', "g"),
          Map.entry('д', "d"),
          Map.entry('е', "e"),
          Map.entry('ё', "yo"),
          Map.entry('є', "ye"),
          Map.entry('ж', "zh"),
          Map.entry('з', "z"),
          Map.entry('и', "i"),
          Map.entry('і', "i"),
          Map.entry('ї', "yi"),
          Map.entry('й', "y"),
          Map.entry('к', "k"),
          Map.entry('л', "l"),
          Map.entry('м', "m"),
          Map.entry('н', "n"),
          Map.entry('о', "o"),
          Map.entry('п', "p"),
          Map.entry('р', "r"),
          Map.entry('с', "s"),
          Map.entry('т', "t"),
          Map.entry('у', "u"),
          Map.entry('ф', "f"),
          Map.entry('х', "kh"),
          Map.entry('ц', "ts"),
          Map.entry('ч', "ch"),
          Map.entry('ш', "sh"),
          Map.entry('щ', "shch"),
          Map.entry('ъ', ""),
          Map.entry('ы', "y"),
          Map.entry('ь', ""),
          Map.entry('э', "e"),
          Map.entry('ю', "yu"),
          Map.entry('я', "ya"));

  private final JsonNode languages;
  private final Set<String> handleBases;

  /**
   * Handles of older Frontends that dropped Cyrillic text, which tabs opened before an update still
   * send: before ORISO-Frontend#2986 the animal ({@code alex_7009} instead of {@code
   * swallow_alex_7009}), before ORISO-Frontend#3011 the given name ({@code swallow_7009} instead of
   * {@code swallow_zhenya_7009}).
   */
  private final Set<String> legacyHandleBases;

  /**
   * ORISO-Admin#1527 / ORISO-Frontend#3104: under the geometry and persons avatar sets the Frontend
   * names an advice seeker colour + shape ("Blauer Kreis 4821", {@code blau_kreis_4821}) or colour
   * + given name ("Blau Mika 4821", {@code blau_mika_4821}). Generated from the Frontend's own
   * builders by scripts/contracts/sync-pseudonym-vocabulary.mjs.
   */
  private final Set<String> setHandleBases;

  private final Set<String> setDisplayNames;

  public GeneratedPseudonyms() {
    try (var input =
        GeneratedPseudonyms.class.getResourceAsStream("/identity/pseudonym-vocabulary.json")) {
      if (input == null) throw new IllegalStateException("Missing pseudonym vocabulary");
      languages = new ObjectMapper().readTree(input).get("languages");
      Set<String> bases = new HashSet<>();
      Set<String> legacyBases = new HashSet<>();
      for (JsonNode language : languages) {
        JsonNode stems = language.path("animalStems");
        for (JsonNode group : language.get("groups")) {
          for (JsonNode animal : group.get("animals")) {
            String label = animal.asText();
            // The generator writes a label its slug cannot spell with the artwork's stem.
            String word = stems.path(label).asText(label);
            for (JsonNode name : language.get("names")) {
              bases.add(handleBase(word, name.asText()));
              // Every older spelling: Cyrillic animal and/or given name dropped by the slug.
              for (String animalWord : List.of(word, label)) {
                legacyBases.add(handleBase(animalWord, name.asText()));
                legacyBases.add(legacyHandleBase(animalWord, name.asText()));
              }
            }
          }
        }
      }
      handleBases = Set.copyOf(bases);
      legacyBases.removeAll(handleBases);
      legacyHandleBases = Set.copyOf(legacyBases);
    } catch (IOException invalid) {
      throw new IllegalStateException("Invalid pseudonym vocabulary", invalid);
    }
    try (var input =
        GeneratedPseudonyms.class.getResourceAsStream("/identity/set-pseudonym-names.json")) {
      if (input == null) throw new IllegalStateException("Missing set pseudonym names");
      JsonNode setNames = new ObjectMapper().readTree(input);
      setHandleBases = textsOf(setNames.get("handleBases"));
      setDisplayNames = textsOf(setNames.get("displayNames"));
    } catch (IOException invalid) {
      throw new IllegalStateException("Invalid set pseudonym names", invalid);
    }
  }

  private static Set<String> textsOf(JsonNode values) {
    Set<String> texts = new HashSet<>();
    for (JsonNode value : values) texts.add(value.asText());
    return Set.copyOf(texts);
  }

  /** The Frontend's handle base: animal word plus the given name spelled in Latin letters. */
  static String handleBase(String animal, String name) {
    return legacyHandleBase(animal, latinGivenName(name));
  }

  private static String legacyHandleBase(String animal, String name) {
    String base = slug(animal + " " + name);
    if (base.isEmpty()) base = "oriso";
    return base.substring(0, Math.min(25, base.length())).replaceAll("_+$", "");
  }

  private static String latinGivenName(String name) {
    StringBuilder latin = new StringBuilder(name.length());
    for (char letter : name.toCharArray()) {
      if (letter < '\u0400' || letter > '\u04ff') {
        latin.append(letter);
        continue;
      }
      char lower = Character.toLowerCase(letter);
      latin.append(CYRILLIC_TO_LATIN.getOrDefault(lower, String.valueOf(lower)));
    }
    return latin.toString();
  }

  /** Package-local immutable view for the cross-repository exact-set contract. */
  Set<String> handleBasesSnapshot() {
    return handleBases;
  }

  public boolean contains(String candidate) {
    if (candidate == null || candidate.isEmpty() || candidate.length() > 255) return false;
    String value = Normalizer.normalize(candidate, Normalizer.Form.NFC);
    if (containsHandle(value)) return true;
    // A set name keeps its four digits in the display name: "Blauer Kreis 4821".
    if (value.matches(".+ [1-9][0-9]{3}")
        && setDisplayNames.contains(value.substring(0, value.length() - 5))) return true;
    for (JsonNode language : languages) {
      for (JsonNode name : language.get("names")) {
        String suffix = " " + name.asText();
        if (!value.endsWith(suffix)) continue;
        String phrase = value.substring(0, value.length() - suffix.length());
        for (JsonNode group : language.get("groups")) {
          for (JsonNode animal : group.get("animals")) {
            String animalSuffix = " " + animal.asText();
            if (!phrase.endsWith(animalSuffix)) continue;
            String adjective = phrase.substring(0, phrase.length() - animalSuffix.length());
            for (JsonNode allowed : group.get("adjectives")) {
              if (allowed.asText().equals(adjective)) return true;
            }
          }
        }
      }
    }
    return false;
  }

  public boolean containsHandle(String candidate) {
    if (candidate == null || !candidate.matches("[a-z0-9_]{1,25}_[1-9][0-9]{3}")) return false;
    String base = candidate.substring(0, candidate.length() - 5);
    return handleBases.contains(base)
        || legacyHandleBases.contains(base)
        || setHandleBases.contains(base);
  }

  private static String slug(String value) {
    String germanSpelling =
        Normalizer.normalize(value, Normalizer.Form.NFC)
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("Ä", "ae")
            .replace("Ö", "oe")
            .replace("Ü", "ue")
            .replace("ß", "ss");
    return Normalizer.normalize(germanSpelling, Normalizer.Form.NFD)
        .replaceAll("[\\u0300-\\u036f]", "")
        .toLowerCase(Locale.ROOT)
        .replaceAll("[^a-z0-9]+", "_")
        .replaceAll("^_+|_+$", "")
        .replaceAll("_{2,}", "_");
  }
}
