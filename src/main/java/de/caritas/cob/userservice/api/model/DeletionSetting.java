package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * One stored deletion value (ADR-049 D7). {@code validSince} is null while the seeded default
 * applies.
 */
@Entity
@Table(name = "deletion_setting")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class DeletionSetting {

  @Id
  @Column(name = "setting_key", nullable = false, length = 96)
  private String key;

  @Column(name = "setting_value", nullable = false, length = 32)
  private String value;

  @Column(name = "valid_since", columnDefinition = "datetime")
  private LocalDateTime validSince;

  @Column(name = "updated_by", length = 36)
  private String updatedBy;
}
