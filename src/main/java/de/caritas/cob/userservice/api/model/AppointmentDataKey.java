package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * One version of a tenant's appointment data key, wrapped by the master key (ADR-042 §4,
 * UserService#1880). Never holds a key in plain: without the master key, which lives outside the
 * database, the rows are useless.
 */
@Entity
@Table(name = "appointment_data_key")
@IdClass(AppointmentDataKey.Key.class)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class AppointmentDataKey {

  @Id
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;

  @Id
  @Column(name = "version", nullable = false)
  private Integer version;

  @Column(name = "wrapped_key", nullable = false, length = 128)
  private byte[] wrappedKey;

  @Column(name = "master_key_id", nullable = false, length = 32)
  private String masterKeyId;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  /** Tenant and version. */
  @Getter
  @Setter
  @NoArgsConstructor
  @AllArgsConstructor
  @EqualsAndHashCode
  public static class Key implements Serializable {
    private Long tenantId;
    private Integer version;
  }
}
