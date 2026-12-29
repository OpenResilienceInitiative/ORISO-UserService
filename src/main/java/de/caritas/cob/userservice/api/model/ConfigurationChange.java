package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One changed value of a global setting, shown in Admin &gt; Logs &gt; Konfiguration (ADR-049,
 * product owner 11 Dec). The display name is copied at write time, so the log keeps saying who it
 * was even after the admin account is renamed or removed. Never a login or e-mail.
 */
@Entity
@Table(name = "configuration_change")
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConfigurationChange {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id")
  private Long id;

  @Column(name = "changed_at", nullable = false, columnDefinition = "datetime")
  private LocalDateTime changedAt;

  @Column(name = "setting_key", nullable = false, length = 96)
  private String settingKey;

  @Column(name = "setting_group", nullable = false, length = 32)
  private String settingGroup;

  @Column(name = "changed_by_id", length = 36)
  private String changedById;

  @Column(name = "changed_by_display_name")
  private String changedByDisplayName;

  @Column(name = "changed_by_role", nullable = false, length = 32)
  private String changedByRole;

  @Column(name = "old_value", length = 32)
  private String oldValue;

  @Column(name = "new_value", nullable = false, length = 32)
  private String newValue;

  @Column(name = "applies_to", nullable = false, length = 32)
  private String appliesTo;

  @Column(name = "preset", length = 32)
  private String preset;
}
