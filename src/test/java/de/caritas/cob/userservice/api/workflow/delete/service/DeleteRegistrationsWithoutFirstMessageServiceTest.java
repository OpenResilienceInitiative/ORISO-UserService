package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService.Outcome;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

class DeleteRegistrationsWithoutFirstMessageServiceTest {

  private static final String USER_ID = "asker-1";
  private static final LocalDateTime CUTOFF = LocalDateTime.of(2026, 12, 9, 10, 0);

  private final UserRepository users = mock(UserRepository.class);
  private final DeleteUserAccountService deletion = mock(DeleteUserAccountService.class);
  private final WorkflowErrorMailService mail = mock(WorkflowErrorMailService.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final UserHardDeleteClaimService failures = mock(UserHardDeleteClaimService.class);
  private final AccountInactivityService lifecycle = mock(AccountInactivityService.class);
  private final MatrixSynapseService matrix = mock(MatrixSynapseService.class);

  private static final LocalDateTime NO_FLOOR = LocalDateTime.of(1970, 1, 1, 0, 0);

  private DeleteRegistrationsWithoutFirstMessageService service(int hours) {
    return service(hours, "");
  }

  private DeleteRegistrationsWithoutFirstMessageService service(int hours, String since) {
    return new DeleteRegistrationsWithoutFirstMessageService(
        users, deletion, failures, lifecycle, matrix, mail, jdbc, transactions, hours, 50, since);
  }

  @SuppressWarnings("unchecked")
  private void givenRooms(String... rooms) {
    when(jdbc.query(
            eq("SELECT matrix_room_id FROM session WHERE user_id=? AND matrix_room_id IS NOT NULL"),
            any(RowMapper.class),
            eq(USER_ID)))
        .thenReturn(List.of(rooms));
  }

  private User givenADueAccount() {
    givenLifecycleStatus("ACTIVE");
    var user = givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(USER_ID, CUTOFF, NO_FLOOR)).thenReturn(true);
    return user;
  }

  @SuppressWarnings("unchecked")
  private void givenLifecycleStatus(String... statuses) {
    when(jdbc.query(
            eq("SELECT status FROM account_inactivity WHERE identity_id=? FOR UPDATE"),
            any(RowMapper.class),
            eq(USER_ID)))
        .thenReturn(List.of(statuses));
  }

  private User givenLockedUser() {
    var user = new User(USER_ID, null, "asker", "asker@example.invalid", false);
    when(users.findByUserIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
    return user;
  }

  @Test
  void isDisabled_When_TheDeadlineIsZeroOrLess() {
    assertThat(service(0).isEnabled()).isFalse();
    assertThat(service(-1).isEnabled()).isFalse();
    assertThat(service(0).dueAccountIds(CUTOFF)).isEmpty();
    verifyNoInteractions(users);
  }

  @Test
  void cutoff_isTheDeadlineBeforeNow() {
    var before = LocalDateTime.now().minusHours(24);
    var cutoff = service(24).cutoff();
    assertThat(cutoff).isBetween(before, LocalDateTime.now().minusHours(24));
  }

  @Test
  void dueAccountIds_readsOneBatchOfMatchingAccounts() {
    when(users.findIdsOfRegistrationsWithoutFirstMessage(eq(CUTOFF), eq(NO_FLOOR), any()))
        .thenReturn(List.of("a", "b"));

    assertThat(service(24).dueAccountIds(CUTOFF)).containsExactly("a", "b");

    var page = ArgumentCaptor.forClass(Pageable.class);
    verify(users)
        .findIdsOfRegistrationsWithoutFirstMessage(eq(CUTOFF), eq(NO_FLOOR), page.capture());
    assertThat(page.getValue().getPageSize()).isEqualTo(50);
    assertThat(page.getValue().getPageNumber()).isZero();
  }

  @Test
  void delete_deletesThroughTheAccountDeletionWorkflow_When_TheRuleStillHoldsUnderTheLocks() {
    givenLifecycleStatus("ACTIVE");
    var user = givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(USER_ID, CUTOFF, NO_FLOOR)).thenReturn(true);
    when(deletion.performUserDeletion(user)).thenReturn(List.of());

    var result = service(24).delete(USER_ID, CUTOFF);

    assertThat(result.outcome()).isEqualTo(Outcome.DELETED);
    assertThat(result.errors()).isEmpty();
    var order = inOrder(jdbc, users, deletion, lifecycle);
    order
        .verify(jdbc)
        .query(
            eq("SELECT status FROM account_inactivity WHERE identity_id=? FOR UPDATE"),
            any(RowMapper.class),
            eq(USER_ID));
    order.verify(users).findByUserIdForUpdate(USER_ID);
    order
        .verify(jdbc)
        .query(eq("SELECT id FROM session WHERE user_id=?"), any(RowMapper.class), eq(USER_ID));
    order.verify(users).isRegistrationWithoutFirstMessage(USER_ID, CUTOFF, NO_FLOOR);
    order.verify(deletion).performUserDeletion(user);
    order.verify(lifecycle).closeAfterExternalDeletion(USER_ID);
    verifyNoInteractions(failures);
  }

  @Test
  @SuppressWarnings("unchecked")
  void delete_locksTheSessionsByPrimaryKey() {
    var user = givenADueAccount();
    when(jdbc.query(
            eq("SELECT id FROM session WHERE user_id=?"), any(RowMapper.class), eq(USER_ID)))
        .thenReturn(List.of(7L, 9L));
    when(deletion.performUserDeletion(user)).thenReturn(List.of());

    service(24).delete(USER_ID, CUTOFF);

    verify(jdbc)
        .query(
            eq("SELECT id FROM session WHERE id IN (?,?) FOR UPDATE"),
            any(RowMapper.class),
            eq(7L),
            eq(9L));
  }

  @Test
  void delete_keepsTheAccount_When_ItsRoomHoldsAMessageWithoutMessageDate() {
    givenADueAccount();
    givenRooms("!room:example");
    when(matrix.latestMessageTimestamp("!room:example")).thenReturn(1_700_000_000_000L);

    assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.KEPT);
    verifyNoInteractions(deletion);
  }

  @Test
  void delete_keepsTheAccount_When_ItsRoomCannotBeRead() {
    givenADueAccount();
    givenRooms("!room:example");
    when(matrix.latestMessageTimestamp("!room:example"))
        .thenThrow(new MatrixSynapseService.RoomEventUnavailableException(new RuntimeException()));

    assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.KEPT);
    verifyNoInteractions(deletion);
  }

  @Test
  void delete_deletesTheAccount_When_ItsRoomIsEmpty() {
    var user = givenADueAccount();
    givenRooms("!room:example");
    when(matrix.latestMessageTimestamp("!room:example")).thenReturn(0L);
    when(deletion.performUserDeletion(user)).thenReturn(List.of());

    assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.DELETED);
  }

  @Test
  void dueAccountIds_passesTheConfiguredRegistrationFloor() {
    var floor = LocalDateTime.of(2026, 12, 10, 0, 0);

    service(24, "2026-12-10T00:00:00").dueAccountIds(CUTOFF);

    verify(users).findIdsOfRegistrationsWithoutFirstMessage(eq(CUTOFF), eq(floor), any());
  }

  @Test
  void delete_deletesALegacyIdentityWithoutLifecycleRow() {
    givenLifecycleStatus();
    var user = givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(USER_ID, CUTOFF, NO_FLOOR)).thenReturn(true);
    when(deletion.performUserDeletion(user)).thenReturn(List.of());

    assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.DELETED);
  }

  @Test
  void delete_keepsTheAccount_When_TheInactivityLifecycleOwnsIt() {
    for (String status :
        List.of("SUSPENDING", "SUSPENDED", "DELETING", "DELETED", "REACTIVATING")) {
      givenLifecycleStatus(status);

      assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.KEPT);
    }
    verify(users, never()).findByUserIdForUpdate(anyString());
    verifyNoInteractions(deletion);
  }

  @Test
  void delete_keepsTheAccount_When_AFirstMessageArrivedMeanwhile() {
    givenLifecycleStatus("ACTIVE");
    givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(USER_ID, CUTOFF, NO_FLOOR)).thenReturn(false);

    assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.KEPT);
    verifyNoInteractions(deletion);
  }

  @Test
  void delete_treatsAnAlreadyDeletedAccountAsKept() {
    givenLifecycleStatus("ACTIVE");
    when(users.findByUserIdForUpdate(USER_ID)).thenReturn(Optional.empty());

    assertThat(service(24).delete(USER_ID, CUTOFF).outcome()).isEqualTo(Outcome.KEPT);
    verifyNoInteractions(deletion);
  }

  @Test
  void delete_reportsTheWorkflowErrors_When_AStepFails() {
    givenLifecycleStatus("ACTIVE");
    var user = givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(USER_ID, CUTOFF, NO_FLOOR)).thenReturn(true);
    var error = DeletionWorkflowError.builder().identifier(USER_ID).reason("matrix").build();
    when(deletion.performUserDeletion(user)).thenReturn(List.of(error));

    var result = service(24).delete(USER_ID, CUTOFF);

    assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
    assertThat(result.errors()).containsExactly(error);
    verify(failures).recordFailure(eq(USER_ID), anyString());
    verify(lifecycle, never()).closeAfterExternalDeletion(anyString());
  }

  @Test
  void delete_isolatesAnUnexpectedFailure() {
    givenLifecycleStatus("ACTIVE");
    when(users.findByUserIdForUpdate(USER_ID)).thenThrow(new IllegalStateException("db"));

    var result = service(24).delete(USER_ID, CUTOFF);

    assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
    assertThat(result.errors()).singleElement().extracting("identifier").isEqualTo(USER_ID);
    verify(failures).recordFailure(eq(USER_ID), anyString());
  }

  @Test
  void notifyAbout_sendsOneMailOnlyWhenADeletionFailed() {
    var service = service(24);
    service.notifyAbout(List.of());
    verifyNoInteractions(mail);

    var error = DeletionWorkflowError.builder().identifier(USER_ID).build();
    service.notifyAbout(List.of(error));
    verify(mail).buildAndSendErrorMail(List.of(error));
  }
}
