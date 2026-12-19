package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * A platform operator's planned notice: {@code DRAFT} until its creator confirms it, then {@code
 * CONFIRMED}. Recipients are recorded only at confirmation, in {@link ServiceNoticeRecipient}.
 */
@Entity
@Table(
    name = "service_notice_campaign",
    uniqueConstraints =
        @UniqueConstraint(name = "uq_service_notice_campaign_key", columnNames = "campaign_key"))
@Getter
@Setter
@NoArgsConstructor
public class ServiceNoticeCampaign {

  /** The maintenance window is entered as wall-clock time of the operating organisation. */
  public static final ZoneId OPERATOR_ZONE = ZoneId.of("Europe/Berlin");

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "campaign_key", nullable = false, length = 80)
  private String campaignKey;

  @Column(name = "status", nullable = false, length = 16)
  private String status = "DRAFT";

  @Column(name = "maintenance_date", nullable = false)
  private LocalDate maintenanceDate;

  @Column(name = "maintenance_start", nullable = false)
  private LocalTime maintenanceStart;

  @Column(name = "maintenance_end", nullable = false)
  private LocalTime maintenanceEnd;

  @Column(name = "status_url", nullable = false, length = 2048)
  private String statusUrl;

  @Column(name = "created_by_user_id", nullable = false, length = 100)
  private String createdByUserId;

  @Column(name = "created_at", nullable = false)
  private LocalDateTime createdAt;

  @Column(name = "confirmed_by_user_id", length = 100)
  private String confirmedByUserId;

  @Column(name = "confirmed_at")
  private LocalDateTime confirmedAt;

  /** True once the maintenance window is over: then neither confirming nor mailing makes sense. */
  public boolean windowHasEnded() {
    return !LocalDateTime.of(maintenanceDate, maintenanceEnd)
        .isAfter(LocalDateTime.now(OPERATOR_ZONE));
  }
}
