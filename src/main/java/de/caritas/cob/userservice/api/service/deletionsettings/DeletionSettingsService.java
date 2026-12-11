package de.caritas.cob.userservice.api.service.deletionsettings;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.ConfigurationChange;
import de.caritas.cob.userservice.api.model.DeletionSetting;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConfigurationChangeRepository;
import de.caritas.cob.userservice.api.port.out.DeletionSettingRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reads and writes the deletion values of the "Löschen" card (ADR-049 D7) and writes one row to the
 * configuration log per changed value (Admin &gt; Logs &gt; Konfiguration). A value applies from
 * the moment it is saved; for advice seekers that means to deletions that start afterwards, because
 * the date is fixed on the session when the deletion starts (D2).
 */
@Slf4j
@Service
public class DeletionSettingsService {

  /** One click on a preset in the card. Written to each log row it causes. */
  public enum Preset {
    KDG_DEFAULTS,
    DSGVO_DEFAULTS
  }

  public record Change(String key, String value) {}

  public record SettingView(
      String key,
      String value,
      String defaultValue,
      LocalDateTime validSince,
      String appliesTo,
      boolean inEffect,
      String min,
      String max) {}

  private final DeletionSettingRepository settingRepository;
  private final ConfigurationChangeRepository changeRepository;
  private final AdminRepository adminRepository;
  private final AuthenticatedUser authenticatedUser;
  private final Clock clock;

  public DeletionSettingsService(
      DeletionSettingRepository settingRepository,
      ConfigurationChangeRepository changeRepository,
      AdminRepository adminRepository,
      AuthenticatedUser authenticatedUser,
      Clock clock) {
    this.settingRepository = settingRepository;
    this.changeRepository = changeRepository;
    this.adminRepository = adminRepository;
    this.authenticatedUser = authenticatedUser;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public List<SettingView> current() {
    return toViews(storedByKey(settingRepository.findAll()));
  }

  /**
   * Saves the given values. Only values that really change get a new "valid since" and a log row.
   * Callers check that the caller is a platform admin.
   */
  @Transactional
  public List<SettingView> update(List<Change> changes, Preset preset) {
    var parsed = validate(changes);
    var locked = storedByKey(settingRepository.findAllForUpdate(parsed.keySet()));
    var now = LocalDateTime.now(clock);
    var actorId = authenticatedUser.getUserId();
    String actorName = null;
    for (var entry : parsed.entrySet()) {
      var key = DeletionSettingKey.fromKey(entry.getKey()).orElseThrow();
      var newValue = entry.getValue();
      var row = locked.get(key.getKey());
      var oldValue = row == null ? key.getDefaultValue() : parseOrDefault(key, row.getValue());
      if (row != null && oldValue.equals(newValue) && isWellFormed(row.getValue())) {
        continue;
      }
      if (row == null) {
        row = new DeletionSetting(key.getKey(), null, null, null);
      }
      row.setValue(format(newValue));
      row.setValidSince(now);
      row.setUpdatedBy(actorId);
      settingRepository.save(row);
      locked.put(key.getKey(), row);
      if (oldValue.equals(newValue)) {
        continue;
      }
      if (actorName == null) {
        actorName = displayName(actorId);
      }
      changeRepository.save(
          ConfigurationChange.builder()
              .changedAt(now)
              .settingKey(key.getKey())
              .settingGroup(DeletionSettingKey.GROUP)
              .changedById(actorId)
              .changedByDisplayName(actorName.isEmpty() ? null : actorName)
              .changedByRole("PLATFORM_ADMIN")
              .oldValue(format(oldValue))
              .newValue(format(newValue))
              .appliesTo(key.getAppliesTo().name())
              .preset(preset == null ? null : preset.name())
              .build());
    }
    return toViews(storedByKey(settingRepository.findAll()));
  }

  /**
   * ADR-049 D1: how long the counsellor can still read a chat after the advice seeker deleted it. A
   * broken row never blocks a deletion: it falls back to the default and is logged.
   */
  @Transactional(readOnly = true)
  public Duration readWindowForAdviceSeekerDeletion() {
    var key = DeletionSettingKey.MAIL_READ_WINDOW;
    return settingRepository
        .findById(key.getKey())
        .map(row -> parseOrDefault(key, row.getValue()))
        .orElse(key.getDefaultValue());
  }

  /** Whole days as days, then whole hours, then minutes, so the card and the log read the same. */
  static String format(Duration duration) {
    if (duration.toMinutes() % (24 * 60) == 0) {
      return "P" + duration.toDays() + "D";
    }
    if (duration.toMinutes() % 60 == 0) {
      return "PT" + duration.toHours() + "H";
    }
    return "PT" + duration.toMinutes() + "M";
  }

  private Map<String, Duration> validate(List<Change> changes) {
    if (changes == null || changes.isEmpty()) {
      throw new InvalidDeletionSettingsException("At least one change is required");
    }
    var seen = new HashSet<String>();
    var result = new java.util.LinkedHashMap<String, Duration>();
    for (var change : changes) {
      if (change == null || change.key() == null) {
        throw new InvalidDeletionSettingsException("Every change needs a key");
      }
      var key =
          DeletionSettingKey.fromKey(change.key())
              .orElseThrow(
                  () -> new InvalidDeletionSettingsException("Unknown setting " + change.key()));
      if (!seen.add(key.getKey())) {
        throw new InvalidDeletionSettingsException("Setting given twice: " + key.getKey());
      }
      var value = parse(change.value());
      if (value == null
          || value.toSeconds() % 60 != 0
          || value.compareTo(key.getMin()) < 0
          || value.compareTo(key.getMax()) > 0) {
        throw new InvalidDeletionSettingsException(
            String.format(
                "%s must be whole minutes between %s and %s",
                key.getKey(), format(key.getMin()), format(key.getMax())));
      }
      result.put(key.getKey(), value);
    }
    return result;
  }

  private String displayName(String actorId) {
    if (actorId == null) {
      return "";
    }
    return adminRepository
        .findById(actorId)
        .map(a -> (a.getFirstName() + " " + a.getLastName()).trim())
        .orElse("");
  }

  private static Map<String, DeletionSetting> storedByKey(List<DeletionSetting> rows) {
    return rows.stream()
        .collect(
            Collectors.toMap(
                DeletionSetting::getKey, Function.identity(), (a, b) -> a, java.util.HashMap::new));
  }

  private static List<SettingView> toViews(Map<String, DeletionSetting> stored) {
    return Arrays.stream(DeletionSettingKey.values())
        .map(
            key -> {
              var row = stored.get(key.getKey());
              var value = row == null ? key.getDefaultValue() : parseOrDefault(key, row.getValue());
              return new SettingView(
                  key.getKey(),
                  format(value),
                  format(key.getDefaultValue()),
                  row == null ? null : row.getValidSince(),
                  key.getAppliesTo().name(),
                  key.isInEffect(),
                  format(key.getMin()),
                  format(key.getMax()));
            })
        .toList();
  }

  private static Duration parseOrDefault(DeletionSettingKey key, String stored) {
    var value = parse(stored);
    if (value == null || value.compareTo(key.getMin()) < 0 || value.compareTo(key.getMax()) > 0) {
      log.error(
          "Stored deletion setting {} is invalid; using the default {}",
          key.getKey(),
          format(key.getDefaultValue()));
      return key.getDefaultValue();
    }
    return value;
  }

  private static boolean isWellFormed(String stored) {
    return parse(stored) != null;
  }

  private static Duration parse(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Duration.parse(value);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  public static class InvalidDeletionSettingsException extends RuntimeException {
    public InvalidDeletionSettingsException(String message) {
      super(message);
    }
  }
}
