package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * FE#1315: the wording of the "a supervisor reads along" notice for one chat language. Overrides
 * the built-in draft in {@code SupervisionActiveNotice}, so the wording the data protection officer
 * approves can be put in place without a release. The only placeholder is {@code {{agencyName}}}.
 */
@Entity
@Table(name = "supervision_notice_template")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class SupervisionNoticeTemplate {

  /** ISO 639-1 code of the session language, lower case ({@code de}, {@code en}, ...). */
  @Id
  @Column(name = "language_code", length = 8, nullable = false)
  private String languageCode;

  @Column(name = "template", nullable = false, columnDefinition = "text")
  private String template;
}
