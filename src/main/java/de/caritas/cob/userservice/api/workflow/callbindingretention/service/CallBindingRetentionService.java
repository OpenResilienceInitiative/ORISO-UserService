package de.caritas.cob.userservice.api.workflow.callbindingretention.service;

import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallGuestRepository;
import java.time.Duration;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ages call bindings out of the database (#1627), with the same rule as the call observations
 * (#1624). A binding holds the Matrix ids of the caller, the invitees, the devices in the call and
 * the guests; it is needed while the call runs and to take guests out of the call room afterwards.
 * It is deleted once the call ended longer ago than the retention period. A running call is never
 * deleted, nor a call that still has a guest seat to take back, nor a call whose share link a
 * direct-link guest account not yet deleted still points to (its cleanup needs the call room).
 * Invitees, devices, guest seats and the call's share link go with the binding.
 *
 * <p>Selects in batches of {@code batch-size} ids and deletes each call in its own transaction, so
 * one call that cannot be deleted is skipped and does not hold up the others; a run stops after
 * {@code max-batches}, the next night continues. {@code matrix.call.binding.retention.days=0}
 * switches the purge off.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CallBindingRetentionService {

  private final @NonNull MatrixCallBindingRepository bindings;
  private final @NonNull MatrixCallGuestRepository guests;
  private final @NonNull PlatformTransactionManager transactionManager;

  @Value("${matrix.call.binding.retention.days:30}")
  private long retentionDays;

  @Value("${matrix.call.binding.retention.batch-size:500}")
  private int batchSize;

  @Value("${matrix.call.binding.retention.max-batches:100}")
  private int maxBatches;

  /**
   * @return how many call bindings were removed
   */
  public int purgeExpired() {
    if (retentionDays <= 0) {
      return 0;
    }
    long cutoff = System.currentTimeMillis() - Duration.ofDays(retentionDays).toMillis();
    var transaction = new TransactionTemplate(transactionManager);
    int purged = 0;
    int failed = 0;
    long afterId = 0;
    for (int batch = 0; batch < maxBatches; batch++) {
      long from = afterId;
      List<Long> ids =
          transaction.execute(
              status -> bindings.findEndedBefore(cutoff, from, PageRequest.of(0, batchSize)));
      if (ids == null || ids.isEmpty()) {
        break;
      }
      for (Long id : ids) {
        try {
          if (Boolean.TRUE.equals(
              transaction.execute(status -> deleteIfStillExpired(id, cutoff)))) {
            purged++;
          }
        } catch (RuntimeException failure) {
          // Skipped until the next night; the other calls go on.
          failed++;
        }
      }
      afterId = ids.get(ids.size() - 1);
      if (ids.size() < batchSize) {
        break;
      }
    }
    if (failed > 0) {
      log.warn("Call binding retention could not delete {} calls; the next run retries", failed);
    }
    if (purged > 0) {
      log.info(
          "Call binding retention purged {} calls that ended more than {} days ago",
          purged,
          retentionDays);
    }
    return purged;
  }

  /**
   * Deletes the call under its row lock after checking the rule again, so a call taken over, given
   * a new seat or joined through its share link since the selection stays. Lock order of the call
   * code: the binding first, then its guest seats.
   */
  private boolean deleteIfStillExpired(Long id, long cutoff) {
    var binding = bindings.lockById(id).orElse(null);
    if (binding == null
        || binding.getEndedAt() == null
        || binding.getEndedAt() >= cutoff
        || bindings.isNeededByAGuestAccount(id)) {
      return false;
    }
    var seats = guests.lockByBindingId(id);
    if (seats.stream().anyMatch(seat -> seat.getRevokedAt() == null)) {
      return false;
    }
    guests.deleteAll(seats);
    // Invitees and devices are the binding's element collections; the share link goes by its
    // foreign key (ON DELETE CASCADE).
    bindings.delete(binding);
    return true;
  }
}
