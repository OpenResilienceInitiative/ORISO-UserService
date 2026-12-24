package de.caritas.cob.userservice.api.service.deletionsettings;

import de.caritas.cob.userservice.api.model.ConfigurationChange;
import de.caritas.cob.userservice.api.port.out.ConfigurationChangeRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reads the configuration log for Admin &gt; Logs &gt; Konfiguration, newest first (ADR-049). */
@Service
@RequiredArgsConstructor
public class ConfigurationChangeService {

  public record ChangedBy(String displayName, String role) {}

  public record Entry(
      long id,
      Instant changedAt,
      String settingKey,
      String settingGroup,
      ChangedBy changedBy,
      String oldValue,
      String newValue,
      String appliesTo,
      String preset) {}

  public record Result(List<Entry> data, long total, int page, int perPage) {}

  private final @NonNull ConfigurationChangeRepository repository;

  /**
   * @param page 1-based, like the other log endpoints
   * @param from inclusive, or null
   * @param to exclusive, or null
   */
  @Transactional(readOnly = true)
  public Result list(String settingKey, Instant from, Instant to, int page, int perPage) {
    var result =
        repository.search(
            settingKey == null || settingKey.isBlank() ? null : settingKey,
            utc(from),
            utc(to),
            PageRequest.of(
                page - 1, perPage, Sort.by(Sort.Order.desc("changedAt"), Sort.Order.desc("id"))));
    return new Result(
        result.getContent().stream().map(ConfigurationChangeService::toEntry).toList(),
        result.getTotalElements(),
        page,
        perPage);
  }

  private static Entry toEntry(ConfigurationChange change) {
    return new Entry(
        change.getId(),
        change.getChangedAt().toInstant(ZoneOffset.UTC),
        change.getSettingKey(),
        change.getSettingGroup(),
        new ChangedBy(change.getChangedByDisplayName(), change.getChangedByRole()),
        change.getOldValue(),
        change.getNewValue(),
        change.getAppliesTo(),
        change.getPreset());
  }

  private static LocalDateTime utc(Instant instant) {
    return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
