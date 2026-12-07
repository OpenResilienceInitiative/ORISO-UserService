package de.caritas.cob.userservice.api.model;

import de.caritas.cob.userservice.api.service.appointmentcrypto.EncryptedColumn;
import de.caritas.cob.userservice.api.service.appointmentcrypto.FieldEncrypted;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * What a 1:1 conversation keeps of its appointments once they are deleted (ADR-042 §5,
 * UserService#1880): how many took place and the Berlin date of the last one, with no time and no
 * kind. The date is sealed like the appointment times. Written by the statistics recorder when an
 * appointment is counted as realised.
 */
@Entity
@Table(name = "session_appointment_summary")
@Getter
@Setter
@NoArgsConstructor
public class SessionAppointmentSummary implements FieldEncrypted {

  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<SessionAppointmentSummary>text(
              "last_date",
              "storedLastDate",
              "lastDateEncrypted",
              SessionAppointmentSummary::getLastDate,
              (e, v) -> e.lastDate = v),
          EncryptedColumn.<SessionAppointmentSummary>text(
              "purged_last_date",
              "storedPurgedLastDate",
              "purgedLastDateEncrypted",
              SessionAppointmentSummary::getPurgedLastDate,
              (e, v) -> e.purgedLastDate = v));

  @Id
  @Column(name = "session_id")
  private Long sessionId;

  @Column(name = "appointment_count", nullable = false)
  private int appointmentCount;

  /** ISO date ({@code 2026-11-30}) of the last appointment that took place; null when none. */
  @Transient private String lastDate;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "last_date", length = 10)
  private String storedLastDate;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "last_date_enc", length = 96)
  private byte[] lastDateEncrypted;

  /**
   * ISO date of the newest counted appointment the retention job deleted: the fallback for {@link
   * #lastDate} when the latest stored one is retracted.
   */
  @Transient private String purgedLastDate;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "purged_last_date", length = 10)
  private String storedPurgedLastDate;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "purged_last_date_enc", length = 96)
  private byte[] purgedLastDateEncrypted;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_tenant_id")
  private Long keyTenantId;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_version")
  private Integer keyVersion;

  /** The conversation's tenant, kept for sealing; not stored. */
  @Transient private Long tenantId;

  public void setLastDate(String lastDate) {
    this.lastDate = lastDate;
    this.storedLastDate = lastDate;
  }

  public void setPurgedLastDate(String purgedLastDate) {
    this.purgedLastDate = purgedLastDate;
    this.storedPurgedLastDate = purgedLastDate;
  }

  @PostLoad
  void loadStoredValues() {
    lastDate = storedLastDate;
    purgedLastDate = storedPurgedLastDate;
  }

  @Override
  public String cryptoRowId() {
    return String.valueOf(sessionId);
  }

  @Override
  public Long cryptoTenantId() {
    return tenantId;
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }
}
