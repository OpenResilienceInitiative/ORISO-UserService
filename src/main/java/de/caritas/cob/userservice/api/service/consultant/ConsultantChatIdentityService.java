package de.caritas.cob.userservice.api.service.consultant;

import static com.google.common.collect.Lists.newArrayList;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.admin.service.consultant.TransactionalStep;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionInfo;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Everything about the chat (Matrix) identity of an <em>existing</em> consultant: whether it is
 * there, who is missing one, and how to complete it afterwards. Creation deliberately succeeds
 * without one when the chat server is unreachable; this is the other half of that bargain.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ConsultantChatIdentityService {

  private static final String REPAIR_TRANSACTION = "repairConsultantChatIdentity";

  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ConsultantChatIdentityWriter consultantChatIdentityWriter;
  private final @NonNull MatrixUserClient matrixUserClient;
  private final @NonNull UserHelper userHelper;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final @NonNull UserRepository userRepository;

  private final UsernameTranscoder usernameTranscoder = new UsernameTranscoder();

  /**
   * Whether the given consultant can be used for counselling at all. A blank {@code matrixUserId}
   * counts as absent, because every facade that needs one rejects a blank the same way a null.
   *
   * @param consultant the consultant to check, may be null
   * @return true if the consultant owns a chat identity
   */
  public static boolean hasChatIdentity(Consultant consultant) {
    return consultant != null && !isBlank(consultant.getMatrixUserId());
  }

  /**
   * The message every caller that has to refuse a consultant without a chat identity should use.
   * Names the cause and the repair, so an administrator can act on it.
   *
   * @param who what the consultant is in this operation, e.g. "Consultant" or "Supervisor"
   * @param consultantId the id of the consultant that owns no chat identity
   * @return the message
   */
  public static String missingChatIdentityMessage(String who, String consultantId) {
    return String.format(
        "%s (id %s) has no chat identity: the account was created while the chat server was"
            + " unreachable, so chat provisioning never completed. Repair it with POST"
            + " /useradmin/consultants/%s/chat-identity.",
        who, consultantId, consultantId);
  }

  /**
   * Every active consultant that owns no chat identity.
   *
   * @return the affected consultants, empty when there are none
   */
  public List<Consultant> findConsultantsWithoutChatIdentity() {
    return consultantRepository.findWithoutChatIdentity();
  }

  /**
   * The next batch of ids of active consultants that own no chat identity, in id order.
   *
   * @param afterId exclusive lower bound, {@code ""} for the start
   * @param batchSize the maximum number of ids
   * @return the ids, empty when none follow {@code afterId}
   */
  public List<String> findIdsWithoutChatIdentityAfter(String afterId, int batchSize) {
    return consultantRepository.findIdsWithoutChatIdentityAfter(
        afterId, org.springframework.data.domain.PageRequest.of(0, batchSize));
  }

  /**
   * Completes the chat provisioning of an existing consultant.
   *
   * <p>Idempotent: a consultant that already owns a chat identity is returned unchanged and the
   * chat server is not called. A failure leaves the record exactly as it was.
   *
   * @param consultantId the id of the consultant to repair
   * @return the consultant, now owning a chat identity
   * @throws NotFoundException if no active consultant has that id
   * @throws DistributedTransactionException (424) if the chat server could not provision the
   *     account
   */
  public Consultant provisionMissingChatIdentity(String consultantId) {
    return provision(consultantId, true);
  }

  /**
   * The same repair for an unattended caller (the backfill): it mints a new chat account, but never
   * adopts one that already exists behind the username. Nobody checks such an account before it is
   * handed over, and it may belong to a deleted advice seeker, a technical account or a colleague
   * (US#1779). An existing account answers a conflict, so an administrator decides.
   *
   * @param consultantId the id of the consultant to repair
   * @return the consultant, now owning a chat identity
   * @throws ConflictException if a chat account already exists behind the username
   * @throws ChatIdentityNotStoredException if the account was minted but could not be stored
   */
  public Consultant provisionMissingChatIdentityWithoutAdopting(String consultantId) {
    return provision(consultantId, false);
  }

  private Consultant provision(String consultantId, boolean mayAdopt) {
    var consultant =
        consultantChatIdentityWriter
            .find(consultantId)
            .orElseThrow(
                () -> new NotFoundException("Consultant with id %s does not exist", consultantId));

    if (hasChatIdentity(consultant)) {
      log.info("Consultant {} already owns a chat identity, nothing to repair", consultant.getId());
      return consultant;
    }

    // Outside every database transaction, deliberately. See the class javadoc.
    var account = provisionOrAdopt(consultant, mayAdopt);
    var matrixUserId = account.matrixUserId();
    // On the id that is about to be stored, whichever path produced it.
    assertNotHeldBySomebodyElse(matrixUserId, consultant);
    if (account.adopted()) {
      // Only once the account is known to be this consultant's: renaming a colleague's is worse.
      publishDisplayNameOfAdopted(matrixUserId, consultant);
    }

    try {
      var repaired = consultantChatIdentityWriter.attachChatIdentity(consultantId, matrixUserId);
      log.info("Repaired the chat identity of consultant {}", repaired.getId());
      return repaired;
    } catch (Exception e) {
      // Not deletion: the chat account is valid, only unreferenced. The retry adopts it through
      // provisionOrAdopt rather than minting it again.
      log.error(
          "Chat identity for consultant {} was provisioned but could not be stored. The chat"
              + " account exists and is unreferenced; repeat the repair and it will be adopted"
              + " rather than provisioned again",
          consultantId,
          e);
      if (account.adopted()) {
        throw new DistributedTransactionException(e, notStored());
      }
      // Minted just now, so the account is this consultant's: the backfill may adopt this one.
      throw new ChatIdentityNotStoredException(e, notStored());
    }
  }

  private static DistributedTransactionInfo notStored() {
    return DistributedTransactionInfo.builder()
        .name(REPAIR_TRANSACTION)
        .completedTransactionalOperations(newArrayList(TransactionalStep.CREATE_ACCOUNT_IN_MATRIX))
        .failedStep(TransactionalStep.SAVE_CONSULTANT_IN_MARIADB)
        .build();
  }

  /**
   * Mints the chat account, or adopts the one a previous attempt left behind. The homeserver
   * refuses to mint the same localpart twice, so without this a failed write would leave the
   * consultant permanently unrepairable.
   *
   * <p>Minting must not reactivate: a localpart is unique only at a point in time, so an account
   * the homeserver still holds for it may belong to a soft-deleted colleague.
   */
  private ChatAccount provisionOrAdopt(Consultant consultant, boolean mayAdopt) {
    var localpart = usernameTranscoder.decodeUsername(consultant.getUsername());
    String matrixUserId;
    boolean adopted = false;
    try {
      matrixUserId =
          matrixUserClient.createUserIdWithoutReactivation(
              localpart,
              userHelper.getRandomPassword(),
              consultantDisplayNameResolver.resolveMatrixDisplayName(consultant));
    } catch (Exception e) {
      matrixUserId = adoptExisting(consultant, e, mayAdopt);
      adopted = true;
    }

    if (isBlank(matrixUserId)) {
      // Synapse answering without a user_id is the same hole as Synapse throwing.
      matrixUserId =
          adoptExisting(
              consultant,
              new MatrixCreateUserException("Matrix answered without a user_id"),
              mayAdopt);
      adopted = true;
    }
    return new ChatAccount(matrixUserId, adopted);
  }

  private record ChatAccount(String matrixUserId, boolean adopted) {}

  /**
   * An adopted account was minted by an earlier attempt, which may have registered the real name.
   * Fails the repair rather than attach an account still showing it; the repair can be repeated.
   */
  private void publishDisplayNameOfAdopted(String matrixUserId, Consultant consultant) {
    boolean published;
    Exception cause = null;
    try {
      published =
          matrixUserClient.updateUserDisplayName(
              matrixUserId, consultantDisplayNameResolver.resolveMatrixDisplayName(consultant));
    } catch (Exception e) {
      published = false;
      cause = e;
    }
    if (!published) {
      throw chatServerFailed(
          cause != null
              ? cause
              : new MatrixCreateUserException("Could not set the adopted account's display name"),
          consultant);
    }
  }

  private String adoptExisting(Consultant consultant, Exception cause, boolean mayAdopt) {
    var localpart = usernameTranscoder.decodeUsername(consultant.getUsername());
    String existing = null;
    try {
      existing = matrixUserClient.findUserId(localpart);
    } catch (Exception lookupFailure) {
      log.warn(
          "Could not establish whether a chat account already exists for consultant {}",
          consultant.getId(),
          lookupFailure);
    }
    if (isBlank(existing)) {
      // findUserId never offers a deactivated account. The repair never reactivates one either, so
      // retrying cannot help: an administrator has to decide (US#1779).
      if (isDeactivated(localpart, consultant)) {
        log.error(
            "Refusing to repair the chat identity of consultant {}: the chat account behind this"
                + " username is deactivated (a deleted colleague released the username). The"
                + " repair never reactivates an account; an administrator has to resolve it",
            consultant.getId());
        throw new ConflictException(
            String.format(
                "The chat account for consultant %s is deactivated; the repair does not reactivate"
                    + " it",
                consultant.getId()));
      }
      throw chatServerFailed(cause, consultant);
    }
    if (!mayAdopt) {
      log.error(
          "Refusing to repair the chat identity of consultant {} unattended: a chat account already"
              + " exists behind this username and the backfill never adopts an account it did not"
              + " create. An administrator has to check it and repair with POST"
              + " /useradmin/consultants/{}/chat-identity",
          consultant.getId(),
          consultant.getId());
      throw new ConflictException(
          String.format(
              "A chat account already exists for consultant %s; the unattended repair does not"
                  + " adopt it",
              consultant.getId()));
    }
    assertNotTechnical(existing, consultant, cause);
    log.warn(
        "Adopting the chat account that already exists for consultant {}; an earlier repair"
            + " provisioned it without storing it",
        consultant.getId());
    return existing;
  }

  private boolean isDeactivated(String localpart, Consultant consultant) {
    try {
      return matrixUserClient.isDeactivated(localpart);
    } catch (Exception lookupFailure) {
      log.warn(
          "Could not establish whether the chat account of consultant {} is deactivated",
          consultant.getId(),
          lookupFailure);
      return false;
    }
  }

  /**
   * The homeserver's own admin, a server admin, or a bot or support account is never a person's
   * chat account. Not knowing fails the repair transiently: unknown is not "no".
   */
  private void assertNotTechnical(String matrixUserId, Consultant consultant, Exception cause) {
    boolean technical;
    try {
      technical = matrixUserClient.isTechnicalAccount(matrixUserId);
    } catch (Exception lookupFailure) {
      log.warn(
          "Could not establish whether the chat account behind the username of consultant {} is a"
              + " technical account; not adopting it",
          consultant.getId(),
          lookupFailure);
      throw chatServerFailed(cause, consultant);
    }
    if (technical) {
      log.error(
          "Refusing to repair the chat identity of consultant {}: the chat account behind this"
              + " username is a technical account. An administrator has to resolve it",
          consultant.getId());
      throw new ConflictException(
          String.format(
              "The chat account for consultant %s is a technical account; it cannot be adopted",
              consultant.getId()));
    }
  }

  /**
   * Adoption keys on the localpart, which is not unique over time: a soft-deleted consultant frees
   * their username while still owning the chat account. An advice seeker row, soft-deleted or not,
   * may still own a live account too, because deleting an advice seeker deactivates the chat
   * account asynchronously and that can be pending or have failed. Refusing is the only safe answer
   * — an administrator has to decide which account the identity belongs to.
   */
  private void assertNotHeldBySomebodyElse(String matrixUserId, Consultant consultant) {
    // Matrix localparts are shared by every tenant: look at the rows of all of them.
    var heldByAnAdviceSeeker =
        TenantContext.supplyAcrossTenants(
            () -> !userRepository.findAllByMatrixUserId(matrixUserId).isEmpty());
    if (heldByAnAdviceSeeker) {
      log.error(
          "Refusing to repair the chat identity of consultant {}: the chat account behind this"
              + " username is held by an advice seeker account (possibly deleted, its chat account"
              + " not deactivated). Adopting it would hand this consultant that person's"
              + " conversations. Resolve the collision before repeating the repair",
          consultant.getId());
      throw new ConflictException(
          String.format(
              "The chat account for consultant %s is held by an advice seeker account; it cannot"
                  + " be adopted",
              consultant.getId()));
    }
    assertNotHeldByAnotherConsultant(matrixUserId, consultant);
  }

  private void assertNotHeldByAnotherConsultant(String matrixUserId, Consultant consultant) {
    var heldByAnother =
        TenantContext.supplyAcrossTenants(
                () -> consultantRepository.findByMatrixUserId(matrixUserId))
            .stream()
            .filter(other -> !consultant.getId().equals(other.getId()))
            // A deleted counsellor whose username was released no longer holds the account: the
            // name is only released after the account was deactivated and erased (left its rooms),
            // and that row never touches the account again (ORISO-Admin#1489).
            .anyMatch(other -> !DeleteDatabaseConsultantAction.hasReleasedUsername(other));
    if (!heldByAnother) {
      return;
    }
    log.error(
        "Refusing to repair the chat identity of consultant {}: the chat account behind this"
            + " username is already held by another consultant. Adopting it would hand this"
            + " consultant that colleague's rooms and history. Resolve the collision before"
            + " repeating the repair",
        consultant.getId());
    throw new ConflictException(
        String.format(
            "The chat account for consultant %s is already held by another consultant; it cannot"
                + " be adopted",
            consultant.getId()));
  }

  private DistributedTransactionException chatServerFailed(Exception cause, Consultant consultant) {
    log.error(
        "Could not provision the missing chat identity of consultant {}; the record is unchanged"
            + " and the repair can be repeated",
        consultant.getId(),
        cause);
    return new DistributedTransactionException(
        cause,
        DistributedTransactionInfo.builder()
            .name(REPAIR_TRANSACTION)
            .completedTransactionalOperations(newArrayList())
            .failedStep(TransactionalStep.CREATE_ACCOUNT_IN_MATRIX)
            .build());
  }
}
