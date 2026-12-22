package de.caritas.cob.userservice.api.service.deletionsettings;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.ConfigurationChange;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.DeletionSetting;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConfigurationChangeRepository;
import de.caritas.cob.userservice.api.port.out.DeletionSettingRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

  /** Width of configuration_change.changed_by_display_name. */
  private static final int DISPLAY_NAME_MAX = 255;

  /** One click on a preset in the card. Written to each log row it causes. */
  public enum Preset {
    KDG_DEFAULTS,
    DSGVO_DEFAULTS
  }

  /**
   * One value to save. {@code expectedValue} is the value the admin's card was showing. When it is
   * given and the stored value is no longer the same, the whole save is refused, so a second admin
   * cannot silently overwrite a change they never saw.
   */
  public record Change(String key, String value, String expectedValue) {
    public Change(String key, String value) {
      this(key, value, null);
    }
  }

  private record Parsed(DeletionPeriod value, DeletionPeriod expected) {}

  public record SettingView(
      String key,
      String value,
      String defaultValue,
      LocalDateTime validSince,
      String appliesTo,
      boolean inEffect,
      String min,
      String max,
      boolean offAllowed) {}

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
    // What applies now, read once per key: a broken row is reported once, and the stale check and
    // the write below compare against the same value.
    var current = new HashMap<String, DeletionPeriod>();
    for (var keyName : parsed.keySet()) {
      var key = DeletionSettingKey.fromKey(keyName).orElseThrow();
      var row = locked.get(keyName);
      current.put(keyName, row == null ? defaultOf(key) : parseOrDefault(key, row.getValue()));
    }
    // Checked under the row lock and before anything is written, so a stale save changes nothing.
    for (var entry : parsed.entrySet()) {
      var expected = entry.getValue().expected();
      if (expected != null && !current.get(entry.getKey()).equals(expected)) {
        throw new StaleDeletionSettingsException(entry.getKey());
      }
    }
    // The columns hold whole seconds; the response must show what a later read returns.
    var now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
    var actorId = authenticatedUser.getUserId();
    String actorName = null;
    for (var entry : parsed.entrySet()) {
      var key = DeletionSettingKey.fromKey(entry.getKey()).orElseThrow();
      var newValue = entry.getValue().value();
      var row = locked.get(key.getKey());
      var oldValue = current.get(key.getKey());
      var changed = !oldValue.equals(newValue);
      if (!changed && row != null && isUsable(key, row.getValue())) {
        continue;
      }
      if (row == null) {
        row = new DeletionSetting(key.getKey(), null, null, null);
      }
      row.setValue(newValue.format());
      row.setUpdatedBy(actorId);
      // A broken row that is only repaired keeps its date: what applied did not change, and every
      // "Gilt seit" date has a matching log entry.
      if (changed) {
        row.setValidSince(now);
      }
      settingRepository.save(row);
      locked.put(key.getKey(), row);
      if (!changed) {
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
              .oldValue(oldValue.format())
              .newValue(newValue.format())
              .appliesTo(key.getAppliesTo().name())
              .preset(preset == null ? null : preset.name())
              .build());
    }
    return toViews(storedByKey(settingRepository.findAll()));
  }

  /**
   * ADR-049 D1/D2: how long the counsellor can still read a chat after the advice seeker deleted
   * it, by the chat's own type. A self-help group uses the group-chat window; 1:1 counselling and
   * rooms from before ADR-006 use the mail window. (Live chat guests and internal groups never
   * reach the advice seeker's deletion.) A broken row never blocks a deletion: it falls back to the
   * default and is logged.
   */
  @Transactional(readOnly = true)
  public Duration readWindowForAdviceSeekerDeletion(ConversationType conversationType) {
    var key =
        conversationType == ConversationType.SELF_HELP
            ? DeletionSettingKey.GROUP_CHAT_READ_WINDOW
            : DeletionSettingKey.MAIL_READ_WINDOW;
    // A read window is never off (DeletionSettingKey), so there is always a duration.
    return effective(key).duration();
  }

  /**
   * The stored period of a value, for the job that applies it; empty when the platform admin
   * switched this deletion off. A broken row falls back to the default and is logged.
   */
  @Transactional(readOnly = true)
  public Optional<Duration> periodOf(DeletionSettingKey key) {
    return Optional.ofNullable(effective(key).duration());
  }

  /**
   * The value with its history from the configuration log, for a job that must keep the value that
   * applied when a period started (D2).
   */
  @Transactional(readOnly = true)
  public SettingTimeline timelineOf(DeletionSettingKey key) {
    var past =
        changeRepository.findBySettingKeyOrderByChangedAtAscIdAsc(key.getKey()).stream()
            .map(
                change ->
                    new SettingTimeline.Until(
                        change.getChangedAt(),
                        parseOrDefault(key, change.getOldValue()).duration()))
            .toList();
    return new SettingTimeline(past, effective(key).duration());
  }

  private DeletionPeriod effective(DeletionSettingKey key) {
    return settingRepository
        .findById(key.getKey())
        .map(row -> parseOrDefault(key, row.getValue()))
        .orElseGet(() -> defaultOf(key));
  }

  public static String format(Duration duration) {
    return new DeletionPeriod(duration).format();
  }

  private Map<String, Parsed> validate(List<Change> changes) {
    if (changes == null || changes.isEmpty()) {
      throw new InvalidDeletionSettingsException("At least one change is required");
    }
    var seen = new HashSet<String>();
    var result = new java.util.LinkedHashMap<String, Parsed>();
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
      var value =
          DeletionPeriod.parse(change.value())
              .filter(period -> isAllowed(key, period))
              .orElseThrow(
                  () ->
                      new InvalidDeletionSettingsException(
                          String.format(
                              "%s must be whole seconds between %s and %s%s",
                              key.getKey(),
                              format(key.getMin()),
                              format(key.getMax()),
                              key.isOffAllowed() ? ", or OFF" : "")));
      DeletionPeriod expected = null;
      if (change.expectedValue() != null) {
        expected =
            DeletionPeriod.parse(change.expectedValue())
                .orElseThrow(
                    () ->
                        new InvalidDeletionSettingsException(
                            "expectedValue of " + key.getKey() + " is not a period"));
      }
      result.put(key.getKey(), new Parsed(value, expected));
    }
    return result;
  }

  private String displayName(String actorId) {
    if (actorId == null) {
      return "";
    }
    return adminRepository
        .findById(actorId)
        .map(a -> (nullToEmpty(a.getFirstName()) + " " + nullToEmpty(a.getLastName())).trim())
        .map(name -> name.length() > DISPLAY_NAME_MAX ? name.substring(0, DISPLAY_NAME_MAX) : name)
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
              var value = row == null ? defaultOf(key) : parseOrDefault(key, row.getValue());
              return new SettingView(
                  key.getKey(),
                  value.format(),
                  format(key.getDefaultValue()),
                  row == null ? null : row.getValidSince(),
                  key.getAppliesTo().name(),
                  key.isInEffect(),
                  format(key.getMin()),
                  format(key.getMax()),
                  key.isOffAllowed());
            })
        .toList();
  }

  private static DeletionPeriod parseOrDefault(DeletionSettingKey key, String stored) {
    if (!isUsable(key, stored)) {
      log.error(
          "Stored deletion setting {} is invalid; using the default {}",
          key.getKey(),
          format(key.getDefaultValue()));
      return defaultOf(key);
    }
    return DeletionPeriod.parse(stored).orElseThrow();
  }

  /** The same rule for what is saved and for what is read back. */
  private static boolean isUsable(DeletionSettingKey key, String stored) {
    return DeletionPeriod.parse(stored).filter(period -> isAllowed(key, period)).isPresent();
  }

  private static boolean isAllowed(DeletionSettingKey key, DeletionPeriod period) {
    if (period.isOff()) {
      return key.isOffAllowed();
    }
    return period.duration().compareTo(key.getMin()) >= 0
        && period.duration().compareTo(key.getMax()) <= 0;
  }

  private static DeletionPeriod defaultOf(DeletionSettingKey key) {
    return new DeletionPeriod(key.getDefaultValue());
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  /** The stored value is no longer the one the admin's card was showing. */
  public static class StaleDeletionSettingsException extends RuntimeException {
    public StaleDeletionSettingsException(String settingKey) {
      super(settingKey + " was changed since it was read");
    }
  }

  public static class InvalidDeletionSettingsException extends RuntimeException {
    public InvalidDeletionSettingsException(String message) {
      super(message);
    }
  }
}
