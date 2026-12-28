package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import java.util.function.BooleanSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * ADR-049: the Matrix side of a chat that waits for its deletion date. Matrix cannot take part in
 * the database transaction, so a change made here is taken back when the transaction rolls back.
 */
@Slf4j
@Service
@RequiredArgsConstructor
class DeletedChatRooms {

  private final MatrixSynapseService matrix;

  /** Closes the room for writing, or answers 502 so that nothing is deleted. */
  void close(String roomId) {
    require(
        () -> matrix.closeRoomForDeletion(roomId),
        roomId,
        HttpStatusExceptionReason.MATRIX_ROOM_NOT_CLOSED);
    onRollback(() -> matrix.reopenRoomAfterDeletionUndo(roomId));
  }

  /** Opens the room again after an undo, or answers 502 so that the deletion stays pending. */
  void reopen(String roomId) {
    try {
      require(
          () -> matrix.reopenRoomAfterDeletionUndo(roomId),
          roomId,
          HttpStatusExceptionReason.MATRIX_ROOM_NOT_REOPENED);
    } catch (CustomValidationHttpStatusException stillPending) {
      // Half opened is open: the chat stays deleted, so nobody may write meanwhile.
      if (!matrix.closeRoomForDeletion(roomId)) {
        log.error("A failed undo left the Matrix room of a deleted chat open");
      }
      throw stillPending;
    }
    onRollback(() -> matrix.closeRoomForDeletion(roomId));
  }

  private void require(BooleanSupplier change, String roomId, HttpStatusExceptionReason reason) {
    // Nothing is left to write into a room that is gone; the chat must still be deletable.
    if (!change.getAsBoolean() && !matrix.isRoomConfirmedGone(roomId)) {
      throw new CustomValidationHttpStatusException(reason, HttpStatus.BAD_GATEWAY);
    }
  }

  private static void onRollback(BooleanSupplier takeBack) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status == STATUS_ROLLED_BACK && !takeBack.getAsBoolean()) {
              log.error("A rolled-back chat deletion left its Matrix room in the wrong state");
            }
          }
        });
  }
}
