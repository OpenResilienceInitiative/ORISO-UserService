package de.caritas.cob.userservice.api.service.mediaaiconsent;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.port.out.TransactionNamedLock;
import java.time.Instant;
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
 */
@Component
@RequiredArgsConstructor
public class MediaAiConsentStore {

  private final @NonNull MediaAiConsentRepository repository;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull TransactionNamedLock userWrites;

  public MediaAiConsent consent(String userId, String roomId, Instant now, int maxRowsPerUser) {
    return inNewTransaction(
        () -> {
          if (repository.findByUserIdAndRoomId(userId, roomId).isEmpty()) {
            userWrites.acquire(DigestUtils.sha256Hex("media-ai-consent:" + userId));
            if (repository.findByUserIdAndRoomId(userId, roomId).isEmpty()
                && repository.countByUserId(userId) >= maxRowsPerUser) {
              throw new BadRequestException("media AI consent room limit reached for this user");
            }
          }
          repository.upsertConsent(userId, roomId, now);
          return reload(userId, roomId)
              .orElseThrow(
                  () -> new IllegalStateException("atomic media AI consent upsert lost its row"));
        });
  }

  public Optional<MediaAiConsent> revoke(String userId, String roomId, Instant now) {
    return inNewTransaction(
        () -> {
          repository.revokeActive(userId, roomId, now);
          return reload(userId, roomId);
        });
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
