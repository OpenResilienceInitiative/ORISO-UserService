package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Review on #1884: a booking aborted by a lock conflict starts over, a bounded number of times. */
class LockConflictRetryTest {

  private final PlatformTransactionManager transactionManager = givenTransactionManager();

  @Test
  void inReadCommitted_Should_RunTheStepAgain_When_ADeadlockAbortedIt() {
    var attempts = new AtomicInteger();

    var result =
        LockConflictRetry.inReadCommitted(
            transactionManager,
            () -> {
              if (attempts.incrementAndGet() < 3) {
                throw new DeadlockLoserDataAccessException("deadlock", null);
              }
              return "booked";
            });

    assertThat(result).isEqualTo("booked");
    assertThat(attempts).hasValue(3);
    verify(transactionManager, times(3))
        .getTransaction(
            argThat(
                definition ->
                    definition.getIsolationLevel()
                        == TransactionDefinition.ISOLATION_READ_COMMITTED));
  }

  @Test
  void inReadCommitted_Should_GiveUp_AfterThreeAttempts() {
    var attempts = new AtomicInteger();

    assertThatThrownBy(
            () ->
                LockConflictRetry.inReadCommitted(
                    transactionManager,
                    () -> {
                      attempts.incrementAndGet();
                      throw new CannotAcquireLockException("lock wait timeout");
                    }))
        .isInstanceOf(CannotAcquireLockException.class);
    assertThat(attempts).hasValue(LockConflictRetry.ATTEMPTS);
  }

  @Test
  void inReadCommitted_Should_NotRetryOtherFailures() {
    var attempts = new AtomicInteger();

    assertThatThrownBy(
            () ->
                LockConflictRetry.inReadCommitted(
                    transactionManager,
                    () -> {
                      attempts.incrementAndGet();
                      throw new IllegalStateException("conflict");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(attempts).hasValue(1);
  }

  /**
   * Inside a caller's transaction the conflict has spoiled that transaction too: running the step
   * again would continue a rolled-back unit of work, so the conflict goes to the caller unchanged.
   */
  @Test
  void inReadCommitted_Should_NotRetry_When_ACallerTransactionIsActive() {
    var attempts = new AtomicInteger();
    var conflict = new DeadlockLoserDataAccessException("deadlock", null);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(
              () ->
                  LockConflictRetry.inReadCommitted(
                      transactionManager,
                      () -> {
                        attempts.incrementAndGet();
                        throw conflict;
                      }))
          .isSameAs(conflict);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    assertThat(attempts).hasValue(1);
  }

  private static PlatformTransactionManager givenTransactionManager() {
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    return manager;
  }
}
