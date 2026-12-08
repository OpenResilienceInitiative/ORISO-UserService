package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Who may cancel or re-propose a counsellor's appointments in one of her counselling centres
 * (ORISO-Frontend#2712, ADR-023). One row per counsellor and centre; a centre without a row lets
 * the whole centre act. Both id lists are kept whatever the mode, so switching back never loses
 * what the counsellor picked.
 */
@Entity
@Table(
    name = "consultant_appointment_delegation",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uq_consultant_appointment_delegation",
            columnNames = {"consultant_id", "agency_id"}))
@Getter
@Setter
@NoArgsConstructor
public class ConsultantAppointmentDelegation {

  /** AGENCY: the whole centre except the excluded ids. SELECTED: only the selected ids. */
  public enum Mode {
    AGENCY,
    SELECTED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  @Column(name = "consultant_id", nullable = false, length = 36)
  private String consultantId;

  @Column(name = "agency_id", nullable = false)
  private Long agencyId;

  @Enumerated(EnumType.STRING)
  @Column(name = "mode", nullable = false, length = 16)
  private Mode mode;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "excluded_consultant_ids", nullable = false, columnDefinition = "json")
  private List<String> excludedConsultantIds = new ArrayList<>();

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "selected_consultant_ids", nullable = false, columnDefinition = "json")
  private List<String> selectedConsultantIds = new ArrayList<>();

  @Column(name = "update_date", nullable = false)
  private LocalDateTime updateDate;

  /** Whether this rule lets the colleague act; membership of the centre is checked elsewhere. */
  public boolean allows(String colleagueId) {
    return mode == Mode.SELECTED
        ? selectedConsultantIds.contains(colleagueId)
        : !excludedConsultantIds.contains(colleagueId);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof ConsultantAppointmentDelegation that)) {
      return false;
    }
    return id != null && Objects.equals(id, that.id);
  }

  @Override
  public int hashCode() {
    return getClass().hashCode();
  }
}
