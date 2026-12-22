package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.time.LocalDateTime;
import lombok.Getter;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.Subselect;
import org.hibernate.annotations.Synchronize;

/**
 * Read-only: when an account was last used, by its login or a deliberate action (UTC). The table
 * belongs to {@code AccountInactivityService}, which alone writes it. Accounts from before its
 * rollout hold the rollout instant until they are used again.
 */
@Entity
@Immutable
@Subselect("SELECT identity_id, last_activity FROM account_inactivity")
@Synchronize("account_inactivity")
@Getter
public class AccountLastActivity {

  @Id
  @Column(name = "identity_id")
  private String identityId;

  @Column(name = "last_activity")
  private LocalDateTime lastActivity;
}
