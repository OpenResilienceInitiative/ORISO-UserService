package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import java.util.function.BooleanSupplier;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * ADR-049: the Matrix side of a chat that waits for its deletion date. Matrix cannot take part in
 * the database transaction, so a change made here is taken back when the transaction rolls back: at
 * once, and by {@link ChatRoomStateRepair} every minute while Matrix does not take it.
 */
@Service
@RequiredArgsConstructor
class DeletedChatRooms {

  private final MatrixSynapseService matrix;
  private final ChatRoomStateRepair repair;

  /** Closes the room for writing, or answers 502 so that nothing is deleted. */
  void close(String roomId) {
    repairOnRollback(roomId);
    require(
        () -> matrix.closeRoomForDeletion(roomId),
        roomId,
        HttpStatusExceptionReason.MATRIX_ROOM_NOT_CLOSED);
  }

  /** Opens the room again after an undo, or answers 502 so that the deletion stays pending. */
  void reopen(String roomId) {
    // Half opened is open: the chat stays deleted then, so the rollback closes the room again.
    repairOnRollback(roomId);
    require(
        () -> matrix.reopenRoomAfterDeletionUndo(roomId),
        roomId,
        HttpStatusExceptionReason.MATRIX_ROOM_NOT_REOPENED);
  }

  private void require(BooleanSupplier change, String roomId, HttpStatusExceptionReason reason) {
    // Nothing is left to write into a room that is gone; the chat must still be deletable.
    if (!change.getAsBoolean() && !matrix.isRoomConfirmedGone(roomId)) {
      throw new CustomValidationHttpStatusException(reason, HttpStatus.BAD_GATEWAY);
    }
  }

  private void repairOnRollback(String roomId) {
    var startedAt = repair.beforeChange(roomId);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) {
              repair.repairAfterRollback(roomId, startedAt);
            }
          }
        });
  }
}
