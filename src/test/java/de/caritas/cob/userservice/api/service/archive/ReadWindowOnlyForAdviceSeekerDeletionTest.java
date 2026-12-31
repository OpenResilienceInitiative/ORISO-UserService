package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.classreading.MetadataReader;

/**
 * ADR-049, decided 2026-12-12: deletions driven by inactivity or retention skip the read window
 * (DSFA §6.18: no extra window starts after the due date). Only a deletion the advice seeker asks
 * for is scheduled through {@link PendingSessionDeletionService}; this pins that no other class, in
 * particular no inactivity or retention job, holds it in a field or takes it in a constructor.
 * Calls through one of the two allowed classes are not covered.
 */
class ReadWindowOnlyForAdviceSeekerDeletionTest {

  private static final String BASE_PACKAGE = "de.caritas.cob.userservice.api";

  @Test
  void onlyTheAdviceSeekersDeleteAndUndoPathsUseTheReadWindow() throws Exception {
    // Every class counts, also abstract ones and those a condition or profile leaves out here.
    var scanner =
        new ClassPathScanningCandidateComponentProvider(false) {
          @Override
          protected boolean isCandidateComponent(MetadataReader metadataReader) {
            return true;
          }

          @Override
          protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
            return true;
          }
        };

    // Production classes only: tests and their fixtures also hold the service, legitimately.
    var productionCode = SessionArchiveService.class.getProtectionDomain().getCodeSource();
    Set<String> users = new TreeSet<>();
    for (BeanDefinition candidate : scanner.findCandidateComponents(BASE_PACKAGE)) {
      var type = Class.forName(candidate.getBeanClassName(), false, getClass().getClassLoader());
      var source = type.getProtectionDomain().getCodeSource();
      if (source == null || !source.getLocation().equals(productionCode.getLocation())) {
        continue;
      }
      if (dependsOnPendingDeletion(type)) {
        users.add(type.getName());
      }
    }

    assertThat(users)
        .containsExactly(
            SessionArchiveService.class.getName(), SessionDeleteService.class.getName());
  }

  private static boolean dependsOnPendingDeletion(Class<?> type) {
    return Arrays.stream(type.getDeclaredFields())
            .anyMatch(field -> field.getType() == PendingSessionDeletionService.class)
        || Arrays.stream(type.getDeclaredConstructors())
            .flatMap(constructor -> Arrays.stream(constructor.getParameterTypes()))
            .anyMatch(parameter -> parameter == PendingSessionDeletionService.class);
  }
}
