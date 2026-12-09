package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

/**
 * A picture the platform admin uploaded for a card of the screen after the registration (ADR-040
 * decision 20). Immutable: a new picture is a new row, and the card names the new id.
 */
@Entity
@Table(name = "journey_image")
@NoArgsConstructor
@Getter
@Setter
@EntityListeners(AuditingEntityListener.class)
public class JourneyImage {

  @Id
  @Column(name = "id", length = 36, nullable = false)
  private String id;

  @Column(name = "content_type", length = 32, nullable = false)
  private String contentType;

  @Column(name = "data", columnDefinition = "longblob", nullable = false)
  private byte[] data;

  @Column(name = "width")
  private Integer width;

  @Column(name = "height")
  private Integer height;

  @Column(name = "created_by", length = 255)
  private String createdBy;

  @CreatedDate
  @Column(name = "create_date", columnDefinition = "datetime")
  private LocalDateTime createDate;
}
