package de.caritas.cob.userservice.api.service.appointmentcrypto;

import de.caritas.cob.userservice.api.model.AppointmentDataKey;
import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@code appointment_data_key} table as {@link DataKeyStore}. A new version is stored in its
 * own transaction: when two instances make the same version at once, the primary key lets one win
 * and the other reads the winner's key, without spoiling the caller's transaction.
 */
public class JpaDataKeyStore implements DataKeyStore {

  private final AppointmentDataKeyRepository repository;
  private final EntityManager entityManager;
  private final TransactionTemplate ownTransaction;

  public JpaDataKeyStore(
      AppointmentDataKeyRepository repository,
      EntityManager entityManager,
      PlatformTransactionManager transactionManager) {
    this.repository = repository;
    this.entityManager = entityManager;
    this.ownTransaction = new TransactionTemplate(transactionManager);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * A version missing from the caller's snapshot is read again in a transaction of its own: under
   * REPEATABLE READ a locking read can hand the caller a row that another replica resealed with a
   * version committed after the caller's snapshot began, and the caller's own read cannot see that
   * version (CodeRabbit on #1884). Versions are only ever added, each committed on its own.
   */
  @Override
  public Optional<StoredDataKey> find(long tenantId, int version) {
    return repository
        .find(tenantId, version)
        .or(() -> ownTransaction.execute(status -> repository.find(tenantId, version)))
        .map(JpaDataKeyStore::toStored);
  }

  @Override
  public Optional<StoredDataKey> newest(long tenantId) {
    return repository.newestFirst(tenantId, PageRequest.of(0, 1)).stream()
        .findFirst()
        .map(JpaDataKeyStore::toStored);
  }

  @Override
  public Optional<StoredDataKey> newestCommitted(long tenantId) {
    return ownTransaction.execute(status -> newest(tenantId));
  }

  @Override
  public boolean insert(StoredDataKey key) {
    try {
      return Boolean.TRUE.equals(
          ownTransaction.execute(
              status -> {
                if (repository.find(key.tenantId(), key.version()).isPresent()) {
                  return false;
                }
                entityManager.persist(
                    new AppointmentDataKey(
                        key.tenantId(),
                        key.version(),
                        key.wrappedKey(),
                        key.masterKeyId(),
                        key.createdAt()));
                entityManager.flush();
                return true;
              }));
    } catch (DataIntegrityViolationException | PersistenceException e) {
      // This class is no @Repository, so Hibernate's constraint violation arrives untranslated.
      // Only the primary key refusing the version means another instance won; any other failure
      // must surface, or a failed rotation would read back the old key as if it were new.
      if (isIntegrityViolation(e)) {
        return false;
      }
      throw e;
    }
  }

  static boolean isIntegrityViolation(Throwable failure) {
    for (var cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof DataIntegrityViolationException
          || cause instanceof org.hibernate.exception.ConstraintViolationException
          || cause instanceof SQLIntegrityConstraintViolationException) {
        return true;
      }
      if (cause instanceof SQLException sql
          && sql.getSQLState() != null
          && sql.getSQLState().startsWith("23")) {
        return true;
      }
    }
    return false;
  }

  @Override
  public List<Long> tenantsWithKeys() {
    return repository.tenantIds();
  }

  @Override
  public List<Integer> versions(long tenantId) {
    return repository.versions(tenantId);
  }

  @Override
  public void delete(long tenantId, int version) {
    repository.delete(tenantId, version);
  }

  @Override
  public List<StoredDataKey> all() {
    return repository.all().stream().map(JpaDataKeyStore::toStored).toList();
  }

  @Override
  public List<StoredDataKey> wrappedByOtherThan(String masterKeyId) {
    return repository.wrappedByOtherThan(masterKeyId).stream()
        .map(JpaDataKeyStore::toStored)
        .toList();
  }

  @Override
  public void replaceWrapping(StoredDataKey rewrapped) {
    ownTransaction.executeWithoutResult(
        status ->
            repository.replaceWrapping(
                rewrapped.tenantId(),
                rewrapped.version(),
                rewrapped.wrappedKey(),
                rewrapped.masterKeyId()));
  }

  private static StoredDataKey toStored(AppointmentDataKey row) {
    return new StoredDataKey(
        row.getTenantId(),
        row.getVersion(),
        row.getWrappedKey(),
        row.getMasterKeyId(),
        row.getCreatedAt());
  }
}
