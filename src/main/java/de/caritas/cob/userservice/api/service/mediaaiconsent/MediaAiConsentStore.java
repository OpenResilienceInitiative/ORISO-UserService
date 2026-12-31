package de.caritas.cob.userservice.api.service.mediaaiconsent;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.port.out.TransactionNamedLock;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Owns the transactional write invariants of one person's per-room consent, following {@link
 * de.caritas.cob.userservice.api.service.tutorial.TutorialProgressStore}.
 *
 * <p>Two replicas may both observe a missing row. MariaDB's native upsert and the unique (user,
 * room) constraint serialize writes to one room. A person-scoped advisory lock keeps the per-person
 * row cap atomic when replicas create rows for different rooms concurrently.
 *
 * <p>A consent is written only under a lock on the person's account row, and only while no deletion
 * of the account has started. The deletion marks or locks the same row before it removes the
 * consents, so a consent is either committed before and removed with the others, or refused; none
 * outlives the person.
 *
 * <p>A revocation waits for the same lock, and both read the clock only once they hold it. A
 * consent that had to wait can therefore not start before a revocation that was stored meanwhile;
 * otherwise it would cover pictures sent while nothing was consented.
 */
@Component
@RequiredArgsConstructor
public class MediaAiConsentStore {

  private final @NonNull MediaAiConsentRepository repository;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull TransactionNamedLock userWrites;
  private final @NonNull UserRepository users;
  private final @NonNull ConsultantRepository consultants;
  private final @NonNull Clock clock;

  public MediaAiConsent consent(String userId, String roomId, int maxRowsPerUser) {
    return inNewTransaction(
        () -> {
          if (!hasLivingAccount(userId)) {
            throw new ConflictException("the account is being deleted or does not exist");
          }
          if (repository.findByUserIdAndRoomId(userId, roomId).isEmpty()) {
            userWrites.acquire(DigestUtils.sha256Hex("media-ai-consent:" + userId));
            if (repository.findByUserIdAndRoomId(userId, roomId).isEmpty()
                && repository.countByUserId(userId) >= maxRowsPerUser) {
              throw new BadRequestException("media AI consent room limit reached for this user");
            }
          }
          repository.upsertConsent(userId, roomId, now());
          return reload(userId, roomId)
              .orElseThrow(
                  () -> new IllegalStateException("atomic media AI consent upsert lost its row"));
        });
  }

  public Optional<MediaAiConsent> revoke(String userId, String roomId) {
    return inNewTransaction(
        () -> {
          // Only for the order: withdrawing stays possible while the account is being deleted.
          hasLivingAccount(userId);
          repository.revokeActive(userId, roomId, now());
          return reload(userId, roomId);
        });
  }

  /** Holds the account row until the transaction ends. Own row only, so the tenant is no guard. */
  private boolean hasLivingAccount(String userId) {
    return TenantContext.supplyAcrossTenants(
        () -> {
          var asker = users.findByUserIdForUpdate(userId);
          if (asker.isPresent()) {
            return asker.get().getDeleteDate() == null
                && !users.isTemporaryAccountDeletionStarted(userId);
          }
          return consultants
              .findPictureOwnerForUpdate(userId)
              .filter(consultant -> consultant.getDeleteDate() == null)
              .isPresent();
        });
  }

  private Instant now() {
    // DATETIME(6) keeps microseconds; truncating keeps the answer equal to the stored value.
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private Optional<MediaAiConsent> reload(String userId, String roomId) {
    return repository.findByUserIdAndRoomId(userId, roomId);
  }

  private <T> T inNewTransaction(Supplier<T> action) {
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    // A no-op ON DUPLICATE KEY UPDATE does not make another replica's row part of this
    // transaction's REPEATABLE_READ snapshot; READ_COMMITTED lets the reload see it.
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return Objects.requireNonNull(transaction.execute(ignored -> action.get()));
  }
}
