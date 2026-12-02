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
 * What a person answered when registering through a process (ADR-040): the questions and answers as
 * JSON, frozen in every language at that moment, one row per session the registration opened.
 */
@Entity
@Table(name = "registration_answers")
@NoArgsConstructor
@AllArgsConstructor
@Getter
@Setter
public class RegistrationAnswers {

  @Id
  @Column(name = "session_id", nullable = false)
  private Long sessionId;

  @Column(name = "user_id", length = 36, nullable = false)
  private String userId;

  @Column(name = "journey_id", length = 64, nullable = false)
  private String journeyId;

  @Column(name = "body", columnDefinition = "longtext", nullable = false)
  private String body;

  @Column(name = "create_date", columnDefinition = "datetime", nullable = false)
  private LocalDateTime createDate;
}
