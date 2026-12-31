package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.port.out.UserMobileTokenRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.UserContentCleanup;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionFailureSummary;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** Action to delete a {@link User} in database. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteDatabaseAskerAction implements ActionCommand<AskerDeletionWorkflowDTO> {

  private final @NonNull UserRepository userRepository;
  private final @NonNull UserChatRepository userChatRepository;
  private final @NonNull UserMobileTokenRepository userMobileTokenRepository;
  private final @NonNull IdentityTombstoneService identityTombstoneService;

  /**
   * Deletes the given {@link User} in database, together with the dependencies that hold a
   * restricting foreign key on it.
   *
   * <p>{@code user_chat} and {@code user_mobile_token} both reference {@code user} with {@code ON
   * DELETE RESTRICT} and are not cascaded by JPA, so they have to go first or the user delete
   * fails. The chat itself is deliberately left alone — a group chat outlives any single
   * participant.
   *
   * <p>The row is also kept when clearing the user's unencrypted content (drafts, notification
   * feed) failed earlier in the workflow. That content is keyed by the user, so deleting the
   * account row would orphan it beyond any retry — the row is what the next scheduler run needs to
   * try again (#983, KDG epic #1010).
   *
   * <p>The row is kept as well while the user's Matrix account is still active: it is the only
   * record of who the account belonged to, and without it a repair could give the account to a
   * counsellor (#1973). Guest clean-ups find their users by session, and those are gone by now, so
   * the kept row is marked for the nightly hard delete to retry.
   *
   * <p>The same holds while the Keycloak account could not be deleted: without the row no run would
   * try again. A retry treats an account that is already gone as deleted.
   *
   * @param actionTarget the {@link AskerDeletionWorkflowDTO} with the {@link User} to delete
   */
  @Override
  public void execute(AskerDeletionWorkflowDTO actionTarget) {
    if (UserContentCleanup.failed(actionTarget.getDeletionWorkflowErrors())) {
      log.warn("Keeping user account row: unencrypted user content could not be deleted");
      return;
    }
    if (matrixAccountStillActive(actionTarget)) {
      log.warn("Keeping user account row: the Matrix account could not be deactivated");
      markForRetry(actionTarget);
      return;
    }
    if (keycloakAccountRemains(actionTarget)) {
      log.warn("Keeping user account row: the Keycloak account could not be deleted");
      markForRetry(actionTarget);
      return;
    }
    if (!deleteChatMemberships(actionTarget) || !deleteMobileTokens(actionTarget)) {
      return;
    }

    try {
      identityTombstoneService.recordDeletedUser(actionTarget.getUser());
      this.userRepository.delete(actionTarget.getUser());
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(ASKER)
                  .deletionTargetType(DeletionTargetType.DATABASE)
                  .identifier(actionTarget.getUser().getUserId())
                  .reason(
                      DeletionFailureSummary.blockingReference(e)
                          .map(reference -> "Unable to delete user: " + reference)
                          .orElse("Unable to delete user"))
                  .timestamp(nowInUtc())
                  .build());
    }
  }

  /** Only the account itself counts: a room that could not be purged has the room id instead. */
  private static boolean matrixAccountStillActive(AskerDeletionWorkflowDTO actionTarget) {
    var matrixUserId = actionTarget.getUser().getMatrixUserId();
    return matrixUserId != null
        && actionTarget.getDeletionWorkflowErrors().stream()
            .anyMatch(
                error ->
                    error.getDeletionTargetType() == DeletionTargetType.MATRIX
                        && matrixUserId.equals(error.getIdentifier()));
  }

  private static boolean keycloakAccountRemains(AskerDeletionWorkflowDTO actionTarget) {
    return actionTarget.getDeletionWorkflowErrors().stream()
        .anyMatch(error -> error.getDeletionTargetType() == DeletionTargetType.KEYCLOAK);
  }

  private void markForRetry(AskerDeletionWorkflowDTO actionTarget) {
    try {
      userRepository.markUnfinishedHardDelete(
          actionTarget.getUser().getUserId(),
          nowInUtc(),
          DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE);
    } catch (Exception e) {
      appendError(actionTarget, e, "Could not mark the kept user for another deletion run");
    }
  }

  private boolean deleteChatMemberships(AskerDeletionWorkflowDTO actionTarget) {
    try {
      var userChats = this.userChatRepository.findByUser(actionTarget.getUser());
      this.userChatRepository.deleteAll(userChats);
      return true;
    } catch (Exception e) {
      appendError(actionTarget, e, "Could not delete user chat memberships");
      return false;
    }
  }

  private boolean deleteMobileTokens(AskerDeletionWorkflowDTO actionTarget) {
    try {
      var mobileTokens = this.userMobileTokenRepository.findByUser(actionTarget.getUser());
      this.userMobileTokenRepository.deleteAll(mobileTokens);
      return true;
    } catch (Exception e) {
      appendError(actionTarget, e, "Could not delete user mobile tokens");
      return false;
    }
  }

  private void appendError(AskerDeletionWorkflowDTO actionTarget, Exception e, String reason) {
    log.error("UserService delete workflow error: ", e);
    actionTarget
        .getDeletionWorkflowErrors()
        .add(
            DeletionWorkflowError.builder()
                .deletionSourceType(ASKER)
                .deletionTargetType(DeletionTargetType.DATABASE)
                .identifier(actionTarget.getUser().getUserId())
                .reason(reason)
                .timestamp(nowInUtc())
                .build());
  }
}
