package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.LocalDate;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * How many 1:1 appointments of one counsellor took place or were cancelled on one day, per kind
 * (ADR-042 §3, UserService#1880). The counsellor statistics read these counters, not the
 * appointment rows, so the rows can be deleted after their retention period.
 *
 * <p>The day is the start's calendar day in Europe/Berlin, as the statistics periods are. The
 * counsellor is stored only as the pseudonym of {@code ConsultantIdentityHasher}, like the message
 * counts: a backup does not say which counsellor had an appointment on which day. {@code kind} is
 * the appointment kind's name, or {@code UNKNOWN} for rows made before kinds existed.
 */
@Entity
@Table(name = "consultant_appointment_stat")
@IdClass(ConsultantAppointmentStat.Key.class)
@Getter
@Setter
@NoArgsConstructor
public class ConsultantAppointmentStat {

  public static final String UNKNOWN_KIND = "UNKNOWN";

  @Id
  @Column(name = "consultant_hmac", length = 64, nullable = false)
  private String consultantHmac;

  @Id
  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;

  @Id
  @Column(name = "stat_day", nullable = false)
  private LocalDate statDay;

  @Id
  @Column(name = "kind", length = 16, nullable = false)
  private String kind;

  @Column(name = "realised_count", nullable = false)
  private int realisedCount;

  @Column(name = "cancelled_count", nullable = false)
  private int cancelledCount;

  /** The composite key: one counter per counsellor, tenant, day and kind. */
  @Getter
  @Setter
  @NoArgsConstructor
  @AllArgsConstructor
  @EqualsAndHashCode
  public static class Key implements Serializable {
    private String consultantHmac;
    private Long tenantId;
    private LocalDate statDay;
    private String kind;
  }
}
