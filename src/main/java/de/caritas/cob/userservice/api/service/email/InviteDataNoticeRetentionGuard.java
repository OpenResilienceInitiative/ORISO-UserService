package de.caritas.cob.userservice.api.service.email;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Keeps the invitation purge and the invitation's data-protection notice in agreement (US#1029).
 *
 * <p>The notice ({@code fragments/data-notice.<tone>.*}) is exported from the pinned ORISO-Frontend
 * e-mail kit and states the deletion period of unaccepted invitations as fixed text ("90 days" in
 * every language); it has no placeholder, and adding one means a new kit release and pin. The
 * period itself is the setting {@code account-invite.retention.days} of {@code
 * InviteRetentionService}. A deployment that sets another period, or {@code 0} (purge off), would
 * send invitations with a false Art. 14 GDPR / § 16 KDG notice, so the service refuses to start
 * instead (fail closed): a rolling update then keeps the previous, working replica set.
 */
@Component
public class InviteDataNoticeRetentionGuard {

  /** The deletion period, in days, that the pinned kit's notice states in every language. */
  public static final long NOTICE_RETENTION_DAYS = 90;

  public InviteDataNoticeRetentionGuard(
      @Value("${account-invite.retention.days:90}") long retentionDays) {
    if (retentionDays != NOTICE_RETENTION_DAYS) {
      throw new IllegalStateException(
          "account-invite.retention.days is "
              + retentionDays
              + ", but the invitation's data-protection notice (pinned ORISO-Frontend e-mail kit)"
              + " promises deletion after "
              + NOTICE_RETENTION_DAYS
              + " days. Set it to "
              + NOTICE_RETENTION_DAYS
              + ", or change the notice in the kit and the template pin first (US#1029).");
    }
  }
}
