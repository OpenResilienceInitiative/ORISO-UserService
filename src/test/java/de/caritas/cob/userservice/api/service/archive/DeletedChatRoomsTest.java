package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
  @Mock ChatRoomStateRepair repair;
  @InjectMocks DeletedChatRooms rooms;

  @BeforeEach
  void inATransaction() {
    TransactionSynchronizationManager.initSynchronization();
  }

  @AfterEach
  void clear() {
    TransactionSynchronizationManager.clearSynchronization();
  }

  /** CodeRabbit on #2025: a half-closed room whose deletion never happens must open again. */
  @Test
  void aRoomThatStaysOpenStopsTheDeletion_andIsRepaired() {
    assertThatThrownBy(() -> rooms.close(ROOM))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    complete(TransactionSynchronization.STATUS_ROLLED_BACK);

    var order = inOrder(repair, matrix);
    order.verify(repair).beforeChange(ROOM);
    order.verify(matrix).closeRoomForDeletion(ROOM);
    order.verify(repair).repairAfterRollback(ROOM, null);
  }

  /** The deletion stays pending, so a half-opened room is closed again. */
  @Test
  void aRoomThatStaysClosedStopsTheUndo_andIsRepaired() {
    assertThatThrownBy(() -> rooms.reopen(ROOM))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    complete(TransactionSynchronization.STATUS_ROLLED_BACK);

    var order = inOrder(repair, matrix);
    order.verify(repair).beforeChange(ROOM);
    order.verify(matrix).reopenRoomAfterDeletionUndo(ROOM);
    order.verify(repair).repairAfterRollback(ROOM, null);
  }

  @Test
  void aRoomThatIsGoneStopsNeither() {
    when(matrix.isRoomConfirmedGone(ROOM)).thenReturn(true);

    rooms.close(ROOM);
    rooms.reopen(ROOM);
  }

  @Test
  void aChangeThatRollsBackLaterIsRepaired() {
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);

    rooms.close(ROOM);
    complete(TransactionSynchronization.STATUS_ROLLED_BACK);

    verify(repair).repairAfterRollback(ROOM, null);
  }

  @Test
  void aCommittedDeletionKeepsTheRoomClosed() {
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);

    rooms.close(ROOM);
    complete(TransactionSynchronization.STATUS_COMMITTED);

    verify(repair, never()).repairAfterRollback(ROOM, null);
  }

  private static void complete(int status) {
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(synchronization -> synchronization.afterCompletion(status));
  }
}
