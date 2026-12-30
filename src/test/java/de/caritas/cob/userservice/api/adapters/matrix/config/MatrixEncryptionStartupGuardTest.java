package de.caritas.cob.userservice.api.adapters.matrix.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Q6 (ORISO-Frontend#2337): counselling rooms must never be created unencrypted. The Helm chart
 * already refuses {@code false}; this guards a UserService started any other way. Binding goes
 * through the same {@code @ConfigurationProperties} path as the running service, so every spelling
 * Spring accepts for the property is covered, not just the one in {@code application.properties}.
 */
class MatrixEncryptionStartupGuardTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(MatrixConfigBinding.class);

  @ParameterizedTest
  @ValueSource(strings = {"matrix.encryptionEnabled=false", "matrix.encryption-enabled=false"})
  void startupShouldFailWhenRoomEncryptionIsSwitchedOff(String property) {
    runner
        .withPropertyValues(property)
        .run(
            context ->
                assertThat(context)
                    .hasFailed()
                    .getFailure()
                    .rootCause()
                    .hasMessageContaining("encryptionEnabled")
                    .hasMessageContaining("rejected value [false]")
                    .hasMessageContaining("matrix.encryptionEnabled (MATRIX_ENCRYPTION_ENABLED)")
                    .hasMessageContaining("ORISO-Frontend#2337"));
  }

  @Test
  void startupShouldSucceedWhenRoomEncryptionIsSwitchedOn() {
    runner
        .withPropertyValues("matrix.encryptionEnabled=true")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(MatrixConfig.class).isEncryptionEnabled()).isTrue();
            });
  }

  @Test
  void startupShouldSucceedWhenRoomEncryptionIsNotConfigured() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(MatrixConfig.class).isEncryptionEnabled()).isTrue();
        });
  }

  // Deliberately not a @Configuration: component scanning in the @SpringBootTest suites would pick
  // it up and register a second MatrixConfig bean.
  @EnableConfigurationProperties(MatrixConfig.class)
  static class MatrixConfigBinding {}
}
