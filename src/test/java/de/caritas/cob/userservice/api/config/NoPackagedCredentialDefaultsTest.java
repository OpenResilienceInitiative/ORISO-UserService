package de.caritas.cob.userservice.api.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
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

  /** {@code some.secret=value}; group 2 is the value. */
  private static final Pattern CREDENTIAL =
      Pattern.compile("^\\s*([\\w.\\-\\[\\]]*(?i:secret|password|key))\\s*[=:]\\s*(.*)$");

  /**
   * What a credential may be set to: empty, or a placeholder whose default is empty or another
   * placeholder.
   */
  private static final Pattern FROM_ENVIRONMENT =
      Pattern.compile("|\\$\\{[^}:]+(:(\\$\\{[^}]+\\})?)?\\}");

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

  private Stream<String> violationsIn(Path file) {
    try {
      List<String> lines = Files.readAllLines(file);
      return IntStream.range(0, lines.size())
          .filter(i -> isPackagedCredentialDefault(lines.get(i)))
          .mapToObj(i -> file + ":" + (i + 1) + " " + lines.get(i).strip());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean isPackagedCredentialDefault(String line) {
    var credential = CREDENTIAL.matcher(line);
    return !line.stripLeading().startsWith("#")
        && credential.matches()
        && !FROM_ENVIRONMENT.matcher(credential.group(2).strip()).matches();
  }

  @Test
  void rule_flagsLiteralsAndLiteralDefaults_butNotEnvironmentOrReferences() {
    assertThat(isPackagedCredentialDefault("a.hmac-secret=${A_SECRET:test-hmac-secret}")).isTrue();
    assertThat(isPackagedCredentialDefault("spring.datasource.password=test")).isTrue();
    assertThat(isPackagedCredentialDefault("x.api-key=${X_KEY:abc}")).isTrue();
    assertThat(isPackagedCredentialDefault("a.hmac-secret=${A_SECRET:}")).isFalse();
    assertThat(isPackagedCredentialDefault("a.hmac-secret=${A_SECRET}")).isFalse();
    assertThat(isPackagedCredentialDefault("calendar.feed.secret=${F:${a.hmac-secret}}")).isFalse();
    assertThat(isPackagedCredentialDefault("a.password=")).isFalse();
    assertThat(isPackagedCredentialDefault("# a.secret=${A:old}")).isFalse();
    assertThat(isPackagedCredentialDefault("a.secret-id=${A:abc}")).isFalse();
  }
}
