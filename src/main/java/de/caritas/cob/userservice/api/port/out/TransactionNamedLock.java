package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.ConnectionReleaseMode;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Hold a MariaDB session lock on the write connection through commit or rollback. Callers supply a
 * stable, opaque name shared by every replica. The H2 fallback is limited to test processes and
 * does not model coordination between replicas.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TransactionNamedLock {

  private static final int WAIT_SECONDS = 5;
  private final EntityManager entityManager;
  private final ReentrantLock h2Lock = new ReentrantLock();

  public void acquire(String name) {
    var session = entityManager.unwrap(SessionImplementor.class);
    if (!TransactionSynchronizationManager.isSynchronizationActive()
        || !TransactionSynchronizationManager.isActualTransactionActive()
        || session
                .getJdbcCoordinator()
                .getLogicalConnection()
                .getConnectionHandlingMode()
                .getReleaseMode()
            != ConnectionReleaseMode.ON_CLOSE) {
      throw new IllegalStateException("A named lock requires a held transaction connection");
    }
    // JpaTransactionManager runs afterCompletion before closing an ON_CLOSE connection. Keeping
    // the advisory lock on the write connection avoids borrowing a second pool slot.
    session.doWork(
        connection -> {
          if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
            acquireLocalForH2();
          } else {
            acquireNamed(connection, name);
          }
        });
  }

  private void acquireLocalForH2() {
    try {
      if (!h2Lock.tryLock(WAIT_SECONDS, TimeUnit.SECONDS)) {
        throw busy();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw busy();
    }
    releaseAfterCompletion(h2Lock::unlock);
  }

  private void acquireNamed(Connection connection, String name) throws SQLException {
    try {
      if (!MariaDbNamedLock.tryAcquire(connection, name, WAIT_SECONDS)) {
        throw busy();
      }
    } catch (SQLException failedAcquire) {
      // The server may have accepted the lock before the driver reported an error.
      MariaDbNamedLock.abortQuietly(connection);
      throw failedAcquire;
    }
    releaseAfterCompletion(
        () -> {
          try {
            MariaDbNamedLock.release(connection, name);
          } catch (SQLException failedRelease) {
            MariaDbNamedLock.abortQuietly(connection);
            log.warn(
                "Could not release a transaction lock ({})",
                failedRelease.getClass().getSimpleName());
          }
        });
  }

  private static void releaseAfterCompletion(Runnable release) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            release.run();
          }
        });
  }

  private static ServiceUnavailableException busy() {
    return new ServiceUnavailableException("The requested write is busy");
  }
}
