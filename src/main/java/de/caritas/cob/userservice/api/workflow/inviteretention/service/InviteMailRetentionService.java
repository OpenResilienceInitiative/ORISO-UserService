package de.caritas.cob.userservice.api.workflow.inviteretention.service;

import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailDeliveryStatus;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Limits how long sent invite mails are stored (UserService#1026). Every invite mail is kept in
 * {@code invite_email_delivery} with its subject, body and recipient. In two stages, counted from
 * when the mail was written:
 *
 * <ol>
 *   <li>after {@code row-days} the whole row is deleted. Of an invite that is still open (waiting,
 *       draft or sent) two rows stay: its newest one, which the invite board shows, and its newest
 *       sent one, which decides the language of the account mails when it is accepted. Settled
 *       invites usually go with their rows earlier, see {@link InviteRetentionService};
 *   <li>after {@code body-days} subject and body are emptied. Subject and body may carry the name
 *       and address of the invited person. Nothing reads them after sending: a resend renders the
 *       template afresh. Status, template, send time and failure reason stay for support.
 * </ol>
 *
 * <p>A non-positive period switches its stage off. Works in batches, each in its own transaction,
 * as {@link InviteRetentionService} does, and reuses its batch settings.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InviteMailRetentionService {

  /** Invites that may still be accepted; see {@code TenantDeletionBlockerService}. */
  static final List<AccountInviteStatus> OPEN =
      List.of(
          AccountInviteStatus.WAITING_FOR_UNIT,
          AccountInviteStatus.DRAFT,
          AccountInviteStatus.EMAIL_SENT);

  private final InviteEmailDeliveryRepository deliveries;
  private final PlatformTransactionManager transactionManager;

  @Value("${account-invite.mail-retention.body-days:30}")
  private long bodyRetentionDays;

  @Value("${account-invite.mail-retention.row-days:365}")
  private long rowRetentionDays;

  @Value("${account-invite.retention.batch-size:500}")
  private int batchSize;

  @Value("${account-invite.retention.max-batches:100}")
  private int maxBatches;

  /** How many delivery rows were deleted and how many had their mail text emptied. */
  public record Result(int deleted, int blanked) {}

  public Result purge() {
    // Rows first: a row that is deleted anyway need not be emptied before.
    int deleted =
        rowRetentionDays <= 0
            ? 0
            : inBatches(
                "deletion",
                cutoff(rowRetentionDays),
                deliveries::deleteByIdIn,
                cutoff ->
                    deliveries.findIdsPastRowRetention(
                        cutoff,
                        OPEN,
                        InviteEmailDeliveryStatus.SENT,
                        PageRequest.of(0, batchSize)));
    int blanked =
        bodyRetentionDays <= 0
            ? 0
            : inBatches(
                "blanking",
                cutoff(bodyRetentionDays),
                deliveries::clearMailTextByIdIn,
                cutoff ->
                    deliveries.findIdsWithMailTextCreatedBefore(
                        cutoff, PageRequest.of(0, batchSize)));
    if (deleted > 0 || blanked > 0) {
      log.info(
          "Invite mail retention: deleted {} deliveries older than {} days, emptied the text of {}"
              + " deliveries older than {} days",
          deleted,
          rowRetentionDays,
          blanked,
          bodyRetentionDays);
    }
    return new Result(deleted, blanked);
  }

  private static LocalDateTime cutoff(long days) {
    return LocalDateTime.now().minusDays(days);
  }

  /**
   * Each batch leaves the matching set, so the next batch reads the first page again. Stops after
   * {@code max-batches}; the next night continues.
   */
  private int inBatches(
      String stage,
      LocalDateTime cutoff,
      Function<List<Long>, Integer> apply,
      Function<LocalDateTime, List<Long>> nextBatch) {
    var transaction = new TransactionTemplate(transactionManager);
    int done = 0;
    for (int batch = 0; batch < maxBatches; batch++) {
      List<Long> ids;
      Integer changed;
      try {
        ids = transaction.execute(status -> nextBatch.apply(cutoff));
        if (ids == null || ids.isEmpty()) {
          break;
        }
        changed = transaction.execute(status -> apply.apply(ids));
      } catch (RuntimeException failure) {
        // The next night retries; the failure must not repeat endlessly within one run.
        log.warn(
            "Invite mail {} stopped after {} deliveries: {}",
            stage,
            done,
            failure.getClass().getSimpleName());
        break;
      }
      done += changed == null ? 0 : changed;
      if (ids.size() < batchSize) {
        break;
      }
    }
    return done;
  }
}
