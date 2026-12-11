package de.caritas.cob.userservice.api.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

@Entity
@Table(
    name = "personal_reminder",
    uniqueConstraints = @UniqueConstraint(columnNames = {"appointment_id", "person_id"}))
@Getter
@Setter
public class PersonalReminder {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "appointment_id")
  @OnDelete(action = OnDeleteAction.CASCADE)
  private SessionAppointment appointment;

  @Column(name = "person_id", nullable = false)
  private String personId;

  @Column(name = "lead_minutes", nullable = false)
  private int leadMinutes;

  private boolean push;
  private boolean email;

  @Column(name = "push_claim", length = 64)
  private String pushClaim;

  @Column(name = "mail_claim", length = 64)
  private String mailClaim;

  // Read only for the upgrade from DATETIME(6) claims. New deliveries write the opaque columns.
  @Column(name = "push_start")
  private java.time.Instant pushStart;

  @Column(name = "mail_start")
  private java.time.Instant mailStart;
}
