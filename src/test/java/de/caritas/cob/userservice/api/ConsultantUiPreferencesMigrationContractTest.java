package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** ORISO-Frontend#2558: the preferences column is added empty; no existing row changes. */
class ConsultantUiPreferencesMigrationContractTest {

  private static final String FOLDER =
      "db/changelog/changeset/20261130_consultant_ui_preferences_2558/";

  @Test
  void migrationShouldOnlyAddANullableJsonColumn() throws Exception {
    String statements =
        Arrays.stream(read(FOLDER + "migrate.sql").split("\n"))
            .filter(line -> !line.trim().startsWith("--"))
            .collect(Collectors.joining("\n"))
            .toLowerCase();

    assertThat(statements)
        .contains("alter table consultant")
        .contains("add column if not exists ui_preferences json null")
        .doesNotContain("update ")
        .doesNotContain("delete ")
        .doesNotContain("insert ");
  }

  @Test
  void rollbackShouldDropTheColumn() throws Exception {
    assertThat(read(FOLDER + "changeSet.xml"))
        .contains("<dropColumn tableName=\"consultant\" columnName=\"ui_preferences\"/>");
  }

  @Test
  void masterChangelogShouldIncludeTheChangeset() throws Exception {
    assertThat(read("db/changelog/userservice-master.xml")).contains(FOLDER + "changeSet.xml");
  }

  private String read(String path) throws Exception {
    try (InputStream input = new ClassPathResource(path).getInputStream()) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
