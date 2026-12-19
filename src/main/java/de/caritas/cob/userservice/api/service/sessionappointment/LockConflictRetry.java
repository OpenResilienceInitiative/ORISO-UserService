package de.caritas.cob.userservice.api.service.sessionappointment;

import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a booking step in a READ COMMITTED transaction of its own and runs it again, up to {@link
 * #ATTEMPTS} times, when the database aborts it for a deadlock or a lock wait timeout (review on
 * #1884). Two bookings can lock the appointment rows they share in different orders; the database
 * then aborts one of them, which simply starts over. Inside a caller's transaction a retry cannot
 * start over, so the failure is passed on.
 */
@Slf4j
final class LockConflictRetry {

  static final int ATTEMPTS = 3;

  private LockConflictRetry() {}

  static <T> T inReadCommitted(PlatformTransactionManager transactionManager, Supplier<T> step) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    for (int attempt = 1; ; attempt++) {
      try {
        return transaction.execute(status -> step.get());
      } catch (PessimisticLockingFailureException conflict) {
        if (attempt >= ATTEMPTS || TransactionSynchronizationManager.isActualTransactionActive()) {
          throw conflict;
        }
        log.info(
            "Appointment booking aborted by a lock conflict, attempt {} of {}; retrying",
            attempt,
            ATTEMPTS);
      }
    }
  }
}
