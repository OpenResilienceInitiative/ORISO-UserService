package de.caritas.cob.userservice.api.workflow.callbindingretention.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.MatrixCallGuest;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallGuestRepository;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;

class CallBindingRetentionServiceTest {
  private static final long LONG_AGO = 1L;

  private final MatrixCallBindingRepository bindings = mock(MatrixCallBindingRepository.class);
  private final MatrixCallGuestRepository guests = mock(MatrixCallGuestRepository.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final CallBindingRetentionService service =
      new CallBindingRetentionService(bindings, guests, transactions);

  @BeforeEach
  void setUp() {
    setField(service, "retentionDays", 30L);
    setField(service, "batchSize", 2);
    setField(service, "maxBatches", 10);
  }

  private static MatrixCallBinding binding(long id, Long endedAt) {
    return MatrixCallBinding.builder()
        .id(id)
        .sourceRoomId("!source:matrix.test")
        .callId("call" + id)
        .mediaRoomId("!media" + id + ":matrix.test")
        .callerMatrixId("@caller:matrix.test")
        .chatId(9L)
        .tenantId(1L)
        .invitedAt(LONG_AGO)
        .inviteExpiresAt(LONG_AGO)
        .endedAt(endedAt)
        .build();
  }

  private void ended(long... ids) {
    for (long id : ids) {
      when(bindings.lockById(id)).thenReturn(Optional.of(binding(id, LONG_AGO)));
    }
  }

  private void selects(long afterId, List<Long> ids) {
    when(bindings.findEndedBefore(anyLong(), eq(afterId), any(Pageable.class))).thenReturn(ids);
  }

  @Test
  void deletesCallsThatEndedBeforeTheConfiguredNumberOfDaysWithTheirTakenBackSeats() {
    selects(0L, List.of(7L));
    var call = binding(7L, LONG_AGO);
    when(bindings.lockById(7L)).thenReturn(Optional.of(call));
    var seat =
        MatrixCallGuest.builder()
            .bindingId(7L)
            .matrixUserId("@guest:matrix.test")
            .admittedByMatrixId("@caller:matrix.test")
            .revokedAt(LONG_AGO)
            .build();
    when(guests.lockByBindingId(7L)).thenReturn(List.of(seat));
    long before = System.currentTimeMillis();

    int purged = service.purgeExpired();

    long after = System.currentTimeMillis();
    var cutoff = ArgumentCaptor.forClass(Long.class);
    verify(bindings).findEndedBefore(cutoff.capture(), eq(0L), any(Pageable.class));
    long period = Duration.ofDays(30).toMillis();
    assertThat(purged).isEqualTo(1);
    assertThat(cutoff.getValue()).isBetween(before - period, after - period);
    verify(guests).deleteAll(List.of(seat));
    verify(bindings).delete(call);
  }

  @Test
  void aCallTakenOverOrEndedRecentlySinceTheSelectionStays() {
    selects(0L, List.of(1L, 2L));
    selects(2L, List.of());
    when(bindings.lockById(1L)).thenReturn(Optional.of(binding(1L, null)));
    when(bindings.lockById(2L)).thenReturn(Optional.of(binding(2L, System.currentTimeMillis())));

    assertThat(service.purgeExpired()).isZero();

    verify(bindings, never()).delete(any());
  }

  @Test
  void aCallWithASeatStillToTakeBackStays() {
    selects(0L, List.of(3L));
    ended(3L);
    var outstanding =
        MatrixCallGuest.builder()
            .bindingId(3L)
            .matrixUserId("@guest:matrix.test")
            .admittedByMatrixId("@caller:matrix.test")
            .build();
    when(guests.lockByBindingId(3L)).thenReturn(List.of(outstanding));

    assertThat(service.purgeExpired()).isZero();

    verify(guests, never()).deleteAll(any());
    verify(bindings, never()).delete(any());
  }

  @Test
  void aCallAGuestAccountStillReadsThroughItsShareLinkStays() {
    selects(0L, List.of(4L));
    ended(4L);
    when(bindings.isNeededByAGuestAccount(4L)).thenReturn(true);

    assertThat(service.purgeExpired()).isZero();

    verify(bindings, never()).delete(any());
  }

  @Test
  void pagesOnAfterTheLastSelectedIdUntilASmallerBatchComes() {
    selects(0L, List.of(1L, 2L));
    selects(2L, List.of(3L));
    ended(1L, 2L, 3L);

    assertThat(service.purgeExpired()).isEqualTo(3);

    verify(bindings, times(2)).findEndedBefore(anyLong(), anyLong(), any(Pageable.class));
  }

  @Test
  void stopsAfterTheConfiguredNumberOfBatches() {
    setField(service, "maxBatches", 2);
    selects(0L, List.of(1L, 2L));
    selects(2L, List.of(3L, 4L));
    ended(1L, 2L, 3L, 4L);

    assertThat(service.purgeExpired()).isEqualTo(4);

    verify(bindings, times(2)).findEndedBefore(anyLong(), anyLong(), any(Pageable.class));
  }

  @Test
  void aCallThatCannotBeDeletedIsSkippedAndTheOthersGoOn() {
    selects(0L, List.of(1L, 2L));
    selects(2L, List.of(3L));
    when(bindings.lockById(1L)).thenThrow(new IllegalStateException("db"));
    ended(2L, 3L);

    assertThat(service.purgeExpired()).isEqualTo(2);

    verify(bindings, times(2)).delete(any());
  }

  @Test
  void aCallWhoseDeleteFailsAfterItsSeatsWentIsRolledBackAndRetriedOnTheNextRun() {
    selects(0L, List.of(1L, 2L));
    selects(2L, List.of());
    var failing = binding(1L, LONG_AGO);
    when(bindings.lockById(1L)).thenReturn(Optional.of(failing));
    // CodeRabbit 4891567489: the failed call carries a taken-back seat, so its deletion must be
    // part of the rolled back transaction, not of a later call's.
    var seat =
        MatrixCallGuest.builder()
            .bindingId(1L)
            .matrixUserId("@guest:matrix.test")
            .admittedByMatrixId("@caller:matrix.test")
            .revokedAt(LONG_AGO)
            .build();
    when(guests.lockByBindingId(1L)).thenReturn(List.of(seat));
    ended(2L);
    var status1 = mock(org.springframework.transaction.TransactionStatus.class);
    var status2 = mock(org.springframework.transaction.TransactionStatus.class);
    var status3 = mock(org.springframework.transaction.TransactionStatus.class);
    when(transactions.getTransaction(any())).thenReturn(status1, status2, status3);
    org.mockito.Mockito.doThrow(new IllegalStateException("db"))
        .doNothing()
        .when(bindings)
        .delete(failing);

    assertThat(service.purgeExpired()).isEqualTo(1);

    // Selection, the failed call, the next call: each in its own transaction. The seat went in the
    // failed call's transaction before its binding delete failed, and that transaction rolled back.
    var order = org.mockito.Mockito.inOrder(transactions, guests, bindings);
    order.verify(guests).deleteAll(List.of(seat));
    order.verify(bindings).delete(failing);
    order.verify(transactions).rollback(status2);
    verify(transactions, org.mockito.Mockito.atLeastOnce()).commit(status3);
    verify(transactions, never()).commit(status2);

    selects(0L, List.of(1L));
    assertThat(service.purgeExpired()).isEqualTo(1);
    verify(bindings, times(2)).delete(failing);
    verify(guests, times(2)).deleteAll(List.of(seat));
  }

  @Test
  void aNonPositivePeriodDisablesThePurgeInsteadOfDeletingEverything() {
    setField(service, "retentionDays", 0L);
    assertThat(service.purgeExpired()).isZero();
    setField(service, "retentionDays", -5L);
    assertThat(service.purgeExpired()).isZero();
    verifyNoInteractions(bindings, guests, transactions);
  }
}
