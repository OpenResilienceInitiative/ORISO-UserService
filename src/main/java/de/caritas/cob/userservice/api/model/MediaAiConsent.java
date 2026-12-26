package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;

/**
 * One person's consent to the automatic AI check of pictures before they are shown in one Matrix
 * room (ORISO-Frontend #2976). Only the identifiers and the two timestamps are stored — never any
 * picture data.
 */
@Entity
@Table(
    name = "media_ai_consent",
    uniqueConstraints = @UniqueConstraint(columnNames = {"user_id", "room_id"}))
@Getter
@Setter
public class MediaAiConsent {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  @Column(name = "user_id", nullable = false, length = 64)
  private String userId;

  @Column(name = "room_id", nullable = false, length = 255)
  private String roomId;

  @Column(name = "consented_at", nullable = false)
  private Instant consentedAt;

  @Column(name = "revoked_at")
  private Instant revokedAt;
}
