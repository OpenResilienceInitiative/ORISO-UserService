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
import lombok.Setter;

/**
 * One answer kept for the statistics (ADR-040 decision 7): no session, user, account or
 * Beratungsstelle, and never free text.
 */
@Entity
@Table(name = "registration_statistics_answer")
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Getter
@Setter
public class RegistrationStatisticsAnswer {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  /** H2 in the tests reads MONTH as a keyword, so the name is quoted. */
  @Column(name = "`month`", columnDefinition = "char(7)", nullable = false)
  private String month;

  @Column(name = "topic_id")
  private Long topicId;

  @Column(name = "tenant_id")
  private Long tenantId;

  @Column(name = "question_id", length = 160, nullable = false)
  private String questionId;

  @Column(name = "question_version", nullable = false)
  private Integer questionVersion;

  @Column(name = "option_ids", length = 1024, nullable = false)
  private String optionIds;

  @Column(name = "create_date", columnDefinition = "datetime", nullable = false)
  private LocalDateTime createDate;
}
