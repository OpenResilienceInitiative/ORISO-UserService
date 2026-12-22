package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class DeletedChatRoomsTest {

  private static final String ROOM = "!room:oriso.test";

  @Mock MatrixSynapseService matrix;
  @InjectMocks DeletedChatRooms rooms;

  @AfterEach
  void clear() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void aRoomThatStaysOpenStopsTheDeletion() {
    assertThatThrownBy(() -> rooms.close(ROOM))
        .isInstanceOf(CustomValidationHttpStatusException.class);
  }

  @Test
  void aRoomThatStaysClosedStopsTheUndo() {
    assertThatThrownBy(() -> rooms.reopen(ROOM))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    // The deletion stays pending, so a half-opened room is closed again.
    verify(matrix).closeRoomForDeletion(ROOM);
  }

  @Test
  void aRoomThatIsGoneStopsNeither() {
    when(matrix.isRoomConfirmedGone(ROOM)).thenReturn(true);

    rooms.close(ROOM);
    rooms.reopen(ROOM);
  }

  @Test
  void aRolledBackDeletionOpensTheRoomAgain() {
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);
    when(matrix.reopenRoomAfterDeletionUndo(ROOM)).thenReturn(true);
    TransactionSynchronizationManager.initSynchronization();

    rooms.close(ROOM);
    complete(TransactionSynchronization.STATUS_ROLLED_BACK);

    verify(matrix).reopenRoomAfterDeletionUndo(ROOM);
  }

  @Test
  void aCommittedDeletionKeepsTheRoomClosed() {
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);
    TransactionSynchronizationManager.initSynchronization();

    rooms.close(ROOM);
    complete(TransactionSynchronization.STATUS_COMMITTED);

    verify(matrix, never()).reopenRoomAfterDeletionUndo(ROOM);
  }

  @Test
  void aRolledBackUndoClosesTheRoomAgain() {
    when(matrix.reopenRoomAfterDeletionUndo(ROOM)).thenReturn(true);
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);
    TransactionSynchronizationManager.initSynchronization();

    rooms.reopen(ROOM);
    complete(TransactionSynchronization.STATUS_ROLLED_BACK);

    verify(matrix).closeRoomForDeletion(ROOM);
  }

  private static void complete(int status) {
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(synchronization -> synchronization.afterCompletion(status));
  }
}
