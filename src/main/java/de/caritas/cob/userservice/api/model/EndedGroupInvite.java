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

/**
 * What stays of a self-help group's invite link once the group has ended (#1484), so the link can
 * say "ended" instead of "does not work": the group number, its Beratungsstelle and a hash of the
 * link's secret. No topic, no date of the group, no member. Deleted after the retention period.
 */
@Entity
@Table(name = "ended_group_invite")
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Builder
public class EndedGroupInvite {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "chat_id", nullable = false)
  private Long chatId;

  @Column(name = "agency_id", nullable = false)
  private Long agencyId;

  @Column(name = "token_hash", nullable = false, length = 64)
  private String tokenHash;

  @Column(name = "ended_at", nullable = false)
  private LocalDateTime endedAt;
}
