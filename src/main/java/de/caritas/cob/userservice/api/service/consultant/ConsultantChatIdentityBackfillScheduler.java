package de.caritas.cob.userservice.api.service.consultant;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Completes the chat (Matrix) account of every active consultant that was stored without one
 * (US#1779). Until the saga fix, a counsellor or a centre admin who also counsels and was created
 * through an invite or the CSV import got no chat account, because the saga read the chat username
 * before it was stored. Those accounts look complete in the admin but cannot chat.
 *
 * <p>Each run repairs one batch through {@link
 * ConsultantChatIdentityService#provisionMissingChatIdentityWithoutAdopting}, the repair behind
 * {@code POST /useradmin/consultants/{id}/chat-identity} without its adoption: a consultant that
 * meanwhile owns a chat account is left unchanged, and a chat account that already exists behind
 * the username is never adopted unattended, because it may belong to a deleted advice seeker, a
 * technical account or a colleague. The only account this job adopts is one it minted itself and
 * failed to store (this replica, this process). The repair talks to the chat server outside every
 * database transaction, so the lease is only checked before each consultant, never held open around
 * the call.
 *
 * <p>A transient failure (chat server down) is retried in a later round; the cursor moves past it
 * so it cannot block the others. A conflict (a chat account it did not create already exists behind
 * the username, or it is deactivated because a deleted colleague released the username) needs an
 * administrator and is not retried by this process again. The cursor and that skip list are per
 * replica: another replica that takes the lease starts from the beginning, which costs repeated
 * work but never a wrong result.
 *
 * <p>Off by default. It creates chat accounts on the chat server, so an operator switches it on per
 * environment with {@code consultant.chat-identity.backfill.enabled=true} and off again once the
 * missing-chat-identity report is empty.
 */
@Component
@ConditionalOnProperty(
    prefix = "consultant.chat-identity.backfill",
    name = "enabled",
    havingValue = "true")
@Slf4j
public class ConsultantChatIdentityBackfillScheduler {

  public static final String TASK = "consultant-chat-identity-backfill";
  private static final Duration LEASE = Duration.ofMinutes(10);

  private final ConsultantChatIdentityService chatIdentities;
  private final ScheduledTaskClaimService claims;
  private final int batchSize;
  private final Set<String> needsAnAdministrator = ConcurrentHashMap.newKeySet();
  private final Set<String> mintedButNotStored = ConcurrentHashMap.newKeySet();

  private String cursor = "";

  public ConsultantChatIdentityBackfillScheduler(
      ConsultantChatIdentityService chatIdentities,
      ScheduledTaskClaimService claims,
      @Value("${consultant.chat-identity.backfill.batch-size:20}") int batchSize) {
    this.chatIdentities = chatIdentities;
    this.claims = claims;
    this.batchSize = Math.max(1, batchSize);
  }

  @Scheduled(
      initialDelayString = "${consultant.chat-identity.backfill.initial-delay-ms:120000}",
      fixedDelayString = "${consultant.chat-identity.backfill.delay-ms:600000}")
  public void backfill() {
    var lease = claims.tryClaimLease(TASK, LEASE);
    if (lease.isEmpty()) {
      return;
    }
    try {
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
      var batch = chatIdentities.findIdsWithoutChatIdentityAfter(cursor, batchSize);
      if (batch.isEmpty()) {
        cursor = "";
        return;
      }
      for (String consultantId : batch) {
        // A cheap check that this replica still holds the lease. The repair itself runs outside
        // it: it must not sit inside the lock transaction while it waits for the chat server.
        if (!claims.runIfHeld(lease.get(), () -> {})) {
          break;
        }
        if (!needsAnAdministrator.contains(consultantId)) {
          repair(consultantId);
        }
        cursor = consultantId;
      }
    } finally {
      TenantContext.clear();
      try {
        claims.release(lease.get());
      } catch (RuntimeException failure) {
        // Must not replace a failure of the round itself; the lease expires on its own.
        log.warn("Could not release the chat account backfill lease", failure);
      }
    }
  }

  private void repair(String consultantId) {
    try {
      if (mintedButNotStored.contains(consultantId)) {
        // The account behind the username is the one this process minted; adopting it is safe,
        // and the repair still refuses it if anybody else holds it.
        chatIdentities.provisionMissingChatIdentity(consultantId);
      } else {
        chatIdentities.provisionMissingChatIdentityWithoutAdopting(consultantId);
      }
      mintedButNotStored.remove(consultantId);
    } catch (ChatIdentityNotStoredException notStored) {
      mintedButNotStored.add(consultantId);
      log.warn(
          "Chat account backfill for consultant {} minted an account but could not store it; it"
              + " adopts that account in a later round",
          consultantId);
    } catch (ConflictException conflict) {
      mintedButNotStored.remove(consultantId);
      needsAnAdministrator.add(consultantId);
      log.error(
          "Chat account backfill for consultant {} needs an administrator: the chat account behind"
              + " its username already exists and was not created by this job, or is deactivated."
              + " Not retried by this process",
          consultantId);
    } catch (RuntimeException failure) {
      // The repair service already logged the cause; only the id goes here (no user identifiers).
      log.warn(
          "Chat account backfill for consultant {} failed and will be retried in a later round",
          consultantId);
    }
  }
}
