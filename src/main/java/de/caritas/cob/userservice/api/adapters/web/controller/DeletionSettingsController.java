package de.caritas.cob.userservice.api.adapters.web.controller;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.service.deletionsettings.ConfigurationChangeService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.Change;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.InvalidDeletionSettingsException;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.Preset;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.SettingView;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.StaleDeletionSettingsException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Admin &gt; Global settings &gt; Löschen (ADR-049 D7/D8) and Admin &gt; Logs &gt; Konfiguration.
 * Every admin role reads both, so Träger and Beratungsstellen admins can show the rules and their
 * history to their data-protection officer (D4). Only the platform admin changes a value.
 */
@RestController
@Validated
@RequiredArgsConstructor
public class DeletionSettingsController {

  public record SettingDTO(
      String key,
      String value,
      String defaultValue,
      Instant validSince,
      String appliesTo,
      boolean inEffect,
      String min,
      String max,
      boolean offAllowed,
      @JsonInclude(JsonInclude.Include.NON_NULL) List<String> allowedValues) {}

  public record SettingsDTO(List<SettingDTO> settings) {}

  public record UpdateDTO(List<Change> changes, Preset preset) {}

  /** What the advice seeker's delete dialogs name and what the deletion then uses (D1). */
  public record DeletionWindowsDTO(
      String sessionReadWindow, String groupChatReadWindow, String accountReadWindow) {}

  /** Keeps the page offset far below what the database paging can take. */
  private static final int MAX_PAGE = 100_000;

  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull DeletionSettingsService deletionSettingsService;
  private final @NonNull ConfigurationChangeService configurationChangeService;

  @GetMapping({"/useradmin/deletion-settings", "/service/useradmin/deletion-settings"})
  public ResponseEntity<SettingsDTO> getDeletionSettings() {
    return ok(deletionSettingsService.current());
  }

  @PutMapping({"/useradmin/deletion-settings", "/service/useradmin/deletion-settings"})
  public ResponseEntity<SettingsDTO> updateDeletionSettings(
      @RequestBody(required = false) UpdateDTO update) {
    if (!authenticatedUser.isPlatformAdmin()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Platform administrator required");
    }
    if (update == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Changes are required");
    }
    try {
      return ok(deletionSettingsService.update(update.changes(), update.preset()));
    } catch (StaleDeletionSettingsException stale) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Reload the current settings before saving");
    } catch (InvalidDeletionSettingsException invalid) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
    } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
      // Two first saves of a missing row at once: one fails on the key, or the database picks one
      // as deadlock victim (CannotAcquireLockException). Either way the caller lost against a
      // concurrent save, as with a stale value. The display name is cut to its column width.
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Reload the current settings before saving");
    }
  }

  @GetMapping({"/users/deletion-windows", "/service/users/deletion-windows"})
  public ResponseEntity<DeletionWindowsDTO> getDeletionWindows() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new DeletionWindowsDTO(
                DeletionSettingsService.format(
                    deletionSettingsService.readWindowForAdviceSeekerDeletion(
                        ConversationType.AGENCY_COUNSELLING)),
                DeletionSettingsService.format(
                    deletionSettingsService.readWindowForAdviceSeekerDeletion(
                        ConversationType.SELF_HELP)),
                DeletionSettingsService.format(
                    deletionSettingsService.readWindowForAdviceSeekerAccountDeletion())));
  }

  @GetMapping({"/useradmin/configuration-changes", "/service/useradmin/configuration-changes"})
  public ResponseEntity<ConfigurationChangeService.Result> getConfigurationChanges(
      @RequestParam(name = "settingKey", required = false) String settingKey,
      @RequestParam(name = "from", required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          Instant from,
      @RequestParam(name = "to", required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          Instant to,
      @RequestParam(name = "page", defaultValue = "1") @Min(1) @Max(MAX_PAGE) int page,
      @RequestParam(name = "perPage", defaultValue = "20") @Min(1) @Max(200) int perPage) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(configurationChangeService.list(settingKey, from, to, page, perPage));
  }

  private static ResponseEntity<SettingsDTO> ok(List<SettingView> views) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new SettingsDTO(
                views.stream()
                    .map(
                        v ->
                            new SettingDTO(
                                v.key(),
                                v.value(),
                                v.defaultValue(),
                                v.validSince() == null
                                    ? null
                                    : v.validSince().toInstant(ZoneOffset.UTC),
                                v.appliesTo(),
                                v.inEffect(),
                                v.min(),
                                v.max(),
                                v.offAllowed(),
                                v.allowedValues()))
                    .toList()));
  }
}
