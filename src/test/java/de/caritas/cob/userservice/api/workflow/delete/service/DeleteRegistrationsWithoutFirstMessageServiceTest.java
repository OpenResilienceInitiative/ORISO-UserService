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
    when(users.isRegistrationWithoutFirstMessage(eq(USER_ID), eq(CUTOFF), any(), eq(NO_FLOOR)))
        .thenReturn(true);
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

  private static UserRepository.RegistrationKey key(String userId, LocalDateTime createDate) {
    return new UserRepository.RegistrationKey() {
      @Override
      public String getUserId() {
        return userId;
      }

      @Override
      public LocalDateTime getCreateDate() {
        return createDate;
      }
    };
  }

  @Test
  void dueAccountIds_readsTheMatchingAccountsOfOnePage() {
    when(users.findRegistrationsWithoutFirstMessage(
            eq(CUTOFF), any(), eq(NO_FLOOR), any(), any(), any()))
        .thenReturn(List.of(key("a", CUTOFF.minusDays(2)), key("b", CUTOFF.minusDays(1))));

    assertThat(service(24).dueAccountIds(CUTOFF)).containsExactly("a", "b");

    var page = ArgumentCaptor.forClass(Pageable.class);
    verify(users)
        .findRegistrationsWithoutFirstMessage(
            eq(CUTOFF), any(), eq(NO_FLOOR), eq(NO_FLOOR.minusSeconds(1)), eq(""), page.capture());
    assertThat(page.getValue().getPageSize()).isEqualTo(50);
    assertThat(page.getValue().getPageNumber()).isZero();
  }

  @Test
  void dueAccountIds_walksOnFromTheLastPosition_When_APageIsFull() {
    var full = new java.util.ArrayList<UserRepository.RegistrationKey>();
    for (int i = 0; i < 50; i++) {
      full.add(key(String.format("u%02d", i), CUTOFF.minusDays(100 - i)));
    }
    var last = full.getLast();
    when(users.findRegistrationsWithoutFirstMessage(
            eq(CUTOFF), any(), eq(NO_FLOOR), eq(NO_FLOOR.minusSeconds(1)), eq(""), any()))
        .thenReturn(full);
    when(users.findRegistrationsWithoutFirstMessage(
            eq(CUTOFF), any(), eq(NO_FLOOR), eq(last.getCreateDate()), eq(last.getUserId()), any()))
        .thenReturn(List.of(key("newer", CUTOFF.minusHours(1))));

    var due = service(24).dueAccountIds(CUTOFF);

    assertThat(due).hasSize(51).startsWith("u00").endsWith("newer");
  }

  @Test
  void dueAccountIds_measuresTheRetryBackOffOnTheUtcClockOfTheRecordedFailure() {
    var before = LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(24);

    service(24).dueAccountIds(CUTOFF);

    var retryBefore = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(users)
        .findRegistrationsWithoutFirstMessage(
            eq(CUTOFF), retryBefore.capture(), eq(NO_FLOOR), any(), any(), any());
    assertThat(retryBefore.getValue())
        .isBetween(before, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(24));
  }

  @Test
  void delete_runsEachAccountInAReadCommittedTransactionOfItsOwn() {
    givenADueAccount();

    service(24).delete(USER_ID, CUTOFF);

    var definition =
        ArgumentCaptor.forClass(org.springframework.transaction.TransactionDefinition.class);
    verify(transactions).getTransaction(definition.capture());
    assertThat(definition.getValue().getIsolationLevel())
        .isEqualTo(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    assertThat(definition.getValue().getPropagationBehavior())
        .isEqualTo(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Test
  void delete_skipsAnAccountAnotherWorkflowHoldsLocked_WithoutReportingAFailure() {
    givenLifecycleStatus("ACTIVE");
    when(users.findByUserIdForUpdate(USER_ID))
        .thenThrow(new org.springframework.dao.CannotAcquireLockException("lock wait timeout"));

    var result = service(24).delete(USER_ID, CUTOFF);

    assertThat(result.outcome()).isEqualTo(Outcome.KEPT);
    assertThat(result.errors()).isEmpty();
    verifyNoInteractions(failures, deletion);
  }

  @Test
  void delete_closesTheLifecycle_When_AStepFailedButTheAccountRowIsGone() {
    var user = givenADueAccount();
    var error = DeletionWorkflowError.builder().identifier(USER_ID).reason("keycloak").build();
    when(deletion.performUserDeletion(user)).thenReturn(List.of(error));
    when(users.existsById(USER_ID)).thenReturn(false);

    var result = service(24).delete(USER_ID, CUTOFF);

    assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
    verify(lifecycle).closeAfterExternalDeletion(USER_ID);
  }

  @Test
  void delete_namesTheBlockingReference_When_TheDeletionTransactionFails() {
    givenLifecycleStatus("ACTIVE");
    when(users.findByUserIdForUpdate(USER_ID))
        .thenThrow(
            new org.springframework.dao.DataIntegrityViolationException(
                "Cannot delete or update a parent row: a foreign key constraint fails"
                    + " (`userservice`.`session_x`, CONSTRAINT `fk_x` FOREIGN KEY (`user_id`)"
                    + " REFERENCES `user` (`user_id`))"));

    var result = service(24).delete(USER_ID, CUTOFF);

    assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
    assertThat(result.errors().getFirst().getReason())
        .isEqualTo(
            "Unable to delete registration without first message: still referenced by session_x"
                + " (fk_x)");
  }

  /**
   * The deletion itself completes, but the commit fails (a foreign key checked at commit): the
   * failure stays with this account, is recorded and names the blocking reference.
   */
  @Test
  void delete_reportsAndRecordsTheFailure_When_OnlyTheCommitFails() {
    var user = givenADueAccount();
    when(deletion.performUserDeletion(user)).thenReturn(List.of());
    org.mockito.Mockito.doThrow(
            new org.springframework.dao.DataIntegrityViolationException(
                "Cannot delete or update a parent row: a foreign key constraint fails"
                    + " (`userservice`.`session_x`, CONSTRAINT `fk_x` FOREIGN KEY (`user_id`)"
                    + " REFERENCES `user` (`user_id`))"))
        .when(transactions)
        .commit(any());

    var result = service(24).delete(USER_ID, CUTOFF);

    verify(deletion).performUserDeletion(user);
    assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
    assertThat(result.errors()).hasSize(1);
    assertThat(result.errors().getFirst().getIdentifier()).isEqualTo(USER_ID);
    assertThat(result.errors().getFirst().getReason())
        .isEqualTo(
            "Unable to delete registration without first message: still referenced by session_x"
                + " (fk_x)");
    verify(failures).recordFailure(eq(USER_ID), anyString());
  }

  @Test
  void parseFloor_acceptsADateADateTimeOrNothing() {
    assertThat(DeleteRegistrationsWithoutFirstMessageService.parseFloor("2026-12-10"))
        .isEqualTo(LocalDateTime.of(2026, 12, 10, 0, 0));
    assertThat(DeleteRegistrationsWithoutFirstMessageService.parseFloor(" 2026-12-10T06:30:00 "))
        .isEqualTo(LocalDateTime.of(2026, 12, 10, 6, 30));
    assertThat(DeleteRegistrationsWithoutFirstMessageService.parseFloor(" ")).isEqualTo(NO_FLOOR);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> DeleteRegistrationsWithoutFirstMessageService.parseFloor("10.12.2026"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ASKER_NO_FIRST_MESSAGE_DELETE_REGISTERED_SINCE");
  }

  @Test
  void delete_deletesThroughTheAccountDeletionWorkflow_When_TheRuleStillHoldsUnderTheLocks() {
    givenLifecycleStatus("ACTIVE");
    var user = givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(eq(USER_ID), eq(CUTOFF), any(), eq(NO_FLOOR)))
        .thenReturn(true);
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
    order
        .verify(users)
        .isRegistrationWithoutFirstMessage(eq(USER_ID), eq(CUTOFF), any(), eq(NO_FLOOR));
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

    verify(users)
        .findRegistrationsWithoutFirstMessage(eq(CUTOFF), any(), eq(floor), any(), any(), any());
  }

  @Test
  void delete_deletesALegacyIdentityWithoutLifecycleRow() {
    givenLifecycleStatus();
    var user = givenLockedUser();
    when(users.isRegistrationWithoutFirstMessage(eq(USER_ID), eq(CUTOFF), any(), eq(NO_FLOOR)))
        .thenReturn(true);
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
    when(users.isRegistrationWithoutFirstMessage(eq(USER_ID), eq(CUTOFF), any(), eq(NO_FLOOR)))
        .thenReturn(false);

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
    when(users.isRegistrationWithoutFirstMessage(eq(USER_ID), eq(CUTOFF), any(), eq(NO_FLOOR)))
        .thenReturn(true);
    var error = DeletionWorkflowError.builder().identifier(USER_ID).reason("matrix").build();
    when(deletion.performUserDeletion(user)).thenReturn(List.of(error));
    // The workflow kept the account row (for example user content could not be cleared).
    when(users.existsById(USER_ID)).thenReturn(true);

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
