package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService.Outcome;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#1605: the per-account transaction, its locks and the re-check run against the test
 * database. The deletion workflow itself is replaced, it calls Keycloak and Matrix.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("testing")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DeleteRegistrationsWithoutFirstMessageServiceDatabaseTest {

  private static final String USER_ID = "fe1605-database";
  private static final String FEATURE = DeleteRegistrationsWithoutFirstMessageService.FEATURE;

  @Autowired private UserRepository users;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;

  private final DeleteUserAccountService deletion = mock(DeleteUserAccountService.class);
  private JdbcTemplate jdbc;
  private DeleteRegistrationsWithoutFirstMessageService service;

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    service =
        new DeleteRegistrationsWithoutFirstMessageService(
            users,
            deletion,
            mock(UserHardDeleteClaimService.class),
            new AccountInactivityService(
                jdbc,
                transactionManager,
                java.time.Clock.systemUTC(),
                mock(
                    de.caritas.cob.userservice.api.workflow.accountinactivity
                        .AccountInactivityEffects.class)),
            mock(de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.class),
            mock(WorkflowErrorMailService.class),
            jdbc,
            transactionManager,
            24,
            200);
    // The rule was activated (the changeset ran) two days ago, before the account registered.
    activate(LocalDateTime.now(ZoneOffset.UTC).minusHours(48));
    users.save(new User(USER_ID, null, USER_ID, USER_ID + "@example.invalid", false));
    jdbc.update(
        "UPDATE user SET create_date=? WHERE user_id=?",
        Timestamp.valueOf(LocalDateTime.now().minusHours(25)),
        USER_ID);
    when(deletion.performUserDeletion(any()))
        .thenAnswer(
            invocation -> {
              users.delete(invocation.getArgument(0));
              return List.of();
            });
  }

  @AfterEach
  void tearDown() {
    jdbc.update("DELETE FROM account_inactivity_journal WHERE identity_id=?", USER_ID);
    jdbc.update("DELETE FROM account_inactivity_matrix_state WHERE identity_id=?", USER_ID);
    jdbc.update("DELETE FROM account_inactivity_access_state WHERE identity_id=?", USER_ID);
    jdbc.update("DELETE FROM account_inactivity WHERE identity_id=?", USER_ID);
    users.deleteById(USER_ID);
  }

  @Test
  void deletesADueAccountWhoseLifecycleIsActive() {
    enrol("ACTIVE");
    var cutoff = service.cutoff();

    assertThat(service.dueAccountIds(cutoff)).contains(USER_ID);
    assertThat(service.delete(USER_ID, cutoff).outcome()).isEqualTo(Outcome.DELETED);
    assertThat(users.findById(USER_ID)).isEmpty();
    // The inactivity lifecycle is closed, so its scan never acts on the missing identity.
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM account_inactivity WHERE identity_id=?", String.class, USER_ID))
        .isEqualTo("DELETED");
  }

  @Test
  void dropsTheRecoveryStateOfAPastSuspension_When_ItClosesTheLifecycle() {
    enrol("ACTIVE");
    jdbc.update(
        "INSERT INTO account_inactivity_access_state"
            + "(identity_id,keycloak_enabled,restored,deletion_authorized) VALUES (?,TRUE,TRUE,FALSE)",
        USER_ID);
    jdbc.update(
        "INSERT INTO account_inactivity_matrix_state(identity_id,matrix_user_id,original_locked)"
            + " VALUES (?,'@fe1605:example',FALSE)",
        USER_ID);

    assertThat(service.delete(USER_ID, service.cutoff()).outcome()).isEqualTo(Outcome.DELETED);
    assertThat(count("account_inactivity_access_state")).isZero();
    assertThat(count("account_inactivity_matrix_state")).isZero();
  }

  @Test
  void closesTheLifecycle_When_TheWorkflowFailedButTheAccountRowIsGone() {
    enrol("ACTIVE");
    org.mockito.Mockito.doAnswer(
            invocation -> {
              users.delete(invocation.getArgument(0));
              return List.of(
                  de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError
                      .builder()
                      .identifier(USER_ID)
                      .reason("keycloak")
                      .build());
            })
        .when(deletion)
        .performUserDeletion(any());

    assertThat(service.delete(USER_ID, service.cutoff()).outcome()).isEqualTo(Outcome.FAILED);
    assertThat(users.findById(USER_ID)).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM account_inactivity WHERE identity_id=?", String.class, USER_ID))
        .isEqualTo("DELETED");
  }

  @Test
  void keepsAnAccountThatOnceSentAFirstMessage() {
    enrol("ACTIVE");
    jdbc.update(
        "UPDATE user SET first_message_date=? WHERE user_id=?",
        Timestamp.valueOf(LocalDateTime.now().minusHours(20)),
        USER_ID);

    assertThat(service.dueAccountIds(service.cutoff())).doesNotContain(USER_ID);
    assertThat(service.delete(USER_ID, service.cutoff()).outcome()).isEqualTo(Outcome.KEPT);
    assertThat(users.findById(USER_ID)).isPresent();
  }

  /**
   * Frank, 19 Dec 2026: an account registered before the rule was deployed never qualifies, even
   * long after its deadline (its message-bearing session may have been deleted before the
   * deployment).
   */
  @Test
  void keepsAnAccountRegisteredBeforeTheRuleWasActivated() {
    enrol("ACTIVE");
    activate(LocalDateTime.now(ZoneOffset.UTC).minusHours(1));

    assertThat(service.dueAccountIds(service.cutoff())).doesNotContain(USER_ID);
    assertThat(service.delete(USER_ID, service.cutoff()).outcome()).isEqualTo(Outcome.KEPT);
    assertThat(users.findById(USER_ID)).isPresent();
    verify(deletion, never()).performUserDeletion(any());
  }

  @Test
  void keepsEveryAccount_When_TheActivationIsNotRecorded() {
    enrol("ACTIVE");
    jdbc.update("DELETE FROM feature_activation WHERE feature=?", FEATURE);

    assertThat(service.dueAccountIds(service.cutoff())).isEmpty();
    assertThat(service.delete(USER_ID, service.cutoff()).outcome()).isEqualTo(Outcome.KEPT);
    assertThat(users.findById(USER_ID)).isPresent();
  }

  private void activate(LocalDateTime activeSinceUtc) {
    jdbc.update("DELETE FROM feature_activation WHERE feature=?", FEATURE);
    jdbc.update(
        "INSERT INTO feature_activation(feature,active_since) VALUES (?,?)",
        FEATURE,
        Timestamp.valueOf(activeSinceUtc));
  }

  private int count(String table) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM " + table + " WHERE identity_id=?", Integer.class, USER_ID);
  }

  @Test
  void keepsAnAccountTheInactivityLifecycleIsActingOn() {
    enrol("SUSPENDED");

    assertThat(service.delete(USER_ID, service.cutoff()).outcome()).isEqualTo(Outcome.KEPT);
    assertThat(users.findById(USER_ID)).isPresent();
    verify(deletion, never()).performUserDeletion(any());
  }

  @Test
  void keepsAnAccountWhoseDeadlineHasNotPassed() {
    assertThat(service.delete(USER_ID, LocalDateTime.now().minusHours(26)).outcome())
        .isEqualTo(Outcome.KEPT);
    assertThat(users.findById(USER_ID)).isPresent();
  }

  private void enrol(String status) {
    jdbc.update(
        "INSERT INTO account_inactivity(identity_id,assigned_months,revision,last_activity,due_at,status)"
            + " VALUES (?,24,0,CURRENT_TIMESTAMP,DATEADD('MONTH',24,CURRENT_TIMESTAMP),?)",
        USER_ID,
        status);
  }
}
