package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

/**
 * ADR-049, decided 2026-12-12: deletions driven by inactivity or retention skip the read window
 * (DSFA §6.18: no extra window starts after the due date). Only a deletion the advice seeker asks
 * for is scheduled through {@link PendingSessionDeletionService}; this pins that no other class, in
 * particular no inactivity or retention job, can reach it.
 */
class ReadWindowOnlyForAdviceSeekerDeletionTest {

  private static final String BASE_PACKAGE = "de.caritas.cob.userservice.api";

  @Test
  void onlyTheAdviceSeekersDeleteAndUndoPathsUseTheReadWindow() throws Exception {
    var scanner = new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AssignableTypeFilter(Object.class));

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
    Field[] fields;
    try {
      fields = type.getDeclaredFields();
    } catch (LinkageError e) {
      return false;
    }
    return Arrays.stream(fields)
            .anyMatch(field -> field.getType() == PendingSessionDeletionService.class)
        || Arrays.stream(type.getDeclaredConstructors())
            .flatMap(constructor -> Arrays.stream(constructor.getParameterTypes()))
            .anyMatch(parameter -> parameter == PendingSessionDeletionService.class);
  }
}
