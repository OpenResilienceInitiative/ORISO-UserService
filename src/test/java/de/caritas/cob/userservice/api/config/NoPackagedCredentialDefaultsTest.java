package de.caritas.cob.userservice.api.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Everything under {@code src/main/resources} ships inside the jar, so a default there is a value
 * this repository publishes (#1197). A credential (a key ending in secret, password or key) may
 * only come from the environment: {@code ${VAR}}, {@code ${VAR:}} or a reference to another
 * property. Dummy values for the test suite belong in {@code
 * src/test/resources/application-testing-credentials.properties}, which is not packaged.
 */
class NoPackagedCredentialDefaultsTest {

  private static final Path RESOURCES = Path.of("src/main/resources");

  private static final Pattern CREDENTIAL_KEY = Pattern.compile("(?i).*(secret|password|key)");

  /**
   * What a credential may be set to: empty, or a placeholder whose default is empty or another
   * placeholder without a default of its own.
   */
  private static final Pattern FROM_ENVIRONMENT =
      Pattern.compile("|\\$\\{[^}:]+(:(\\$\\{[^}:]+:?\\})?)?\\}");

  @Test
  void packagedProperties_defaultNoCredential() throws IOException {
    List<String> violations;
    try (Stream<Path> files = Files.list(RESOURCES)) {
      violations =
          files
              .filter(p -> p.toString().endsWith(".properties"))
              .flatMap(this::violationsIn)
              .toList();
    }
    assertThat(violations).isEmpty();
  }

  // Properties.load parses entries the way Spring does: any separator, continuation lines.
  private Stream<String> violationsIn(Path file) {
    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
      return violationsIn(reader).map(entry -> file + ": " + entry);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Stream<String> violationsIn(Reader reader) throws IOException {
    var properties = new Properties();
    properties.load(reader);
    return properties.stringPropertyNames().stream()
        .sorted()
        .filter(key -> isPackagedCredentialDefault(key, properties.getProperty(key)))
        .map(key -> key + "=" + properties.getProperty(key));
  }

  static boolean isPackagedCredentialDefault(String key, String value) {
    return CREDENTIAL_KEY.matcher(key).matches()
        && !FROM_ENVIRONMENT.matcher(value.strip()).matches();
  }

  private static boolean flagged(String text) throws IOException {
    return violationsIn(new StringReader(text)).findAny().isPresent();
  }

  @Test
  void rule_flagsLiteralsAndLiteralDefaults_butNotEnvironmentOrReferences() throws IOException {
    assertThat(flagged("a.hmac-secret=${A_SECRET:test-hmac-secret}")).isTrue();
    assertThat(flagged("spring.datasource.password=test")).isTrue();
    assertThat(flagged("x.api-key=${X_KEY:abc}")).isTrue();
    assertThat(flagged("a.hmac-secret=${A_SECRET:${B_SECRET:published-secret}}")).isTrue();
    assertThat(flagged("spring.datasource.password published-password")).isTrue();
    assertThat(flagged("spring.datasource.\\\n  password=published-password")).isTrue();
    assertThat(flagged("a.password=${A:}\\\n  published")).isTrue();
    assertThat(flagged("a.hmac-secret=${A_SECRET:}")).isFalse();
    assertThat(flagged("a.hmac-secret=${A_SECRET}")).isFalse();
    assertThat(flagged("calendar.feed.secret=${F:${a.hmac-secret}}")).isFalse();
    assertThat(flagged("a.hmac-secret=${A_SECRET:${B_SECRET:}}")).isFalse();
    assertThat(flagged("a.password=")).isFalse();
    assertThat(flagged("# a.secret=${A:old}")).isFalse();
    assertThat(flagged("a.secret-id=${A:abc}")).isFalse();
  }
}
