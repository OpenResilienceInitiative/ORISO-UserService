package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #1627 (CodeRabbit 4891567423) on a real MariaDB: the admission's re-check of its counsellor is a
 * locking read, so under REPEATABLE READ it sees a deletion mark that another transaction committed
 * after the admission's snapshot. Same env-var pattern as {@link
 * ConsultantAppointmentStatMariaDbIT}.
 *
 * <pre>
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3314/userservice \
 *     ./mvnw test -Dtest=ConsultantCallAdmissionLockMariaDbIT -DfailIfNoTests=true
 * </pre>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ConsultantCallAdmissionLockMariaDbIT {

  private static final String ID = "a1627000-0000-0000-0000-000000004891";

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @Autowired private ConsultantRepository consultants;
  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;

  private TransactionTemplate transaction;
  private TransactionTemplate ownTransaction;

  @BeforeEach
  void insertAnActiveCounsellor() {
    transaction = new TransactionTemplate(transactionManager);
    // The snapshot case needs REPEATABLE READ: under READ COMMITTED a plain second read would see
    // the mark too, and the test would pass without the lock (CodeRabbit review, 14 Dec).
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    ownTransaction = new TransactionTemplate(transactionManager);
    ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.executeWithoutResult(
        status ->
            entityManager
                .createNativeQuery(
                    "INSERT INTO consultant (consultant_id, username, first_name, last_name,"
                        + " email) VALUES (:id, 'call-admitter', 'Call', 'Admitter',"
                        + " 'call-admitter@example.org')")
                .setParameter("id", ID)
                .executeUpdate());
  }

  @AfterEach
  void removeTheCounsellor() {
    transaction.executeWithoutResult(
        status ->
            entityManager
                .createNativeQuery("DELETE FROM consultant WHERE consultant_id = :id")
                .setParameter("id", ID)
                .executeUpdate());
  }

  @Test
  void theRecheckSeesADeletionMarkCommittedAfterTheAdmissionsSnapshot() {
    var seen =
        transaction.execute(
            status -> {
              // The admission read its counsellor as active (this opens its snapshot).
              assertThat(
                      entityManager
                          .createNativeQuery(
                              "SELECT delete_date FROM consultant WHERE consultant_id = :id")
                          .setParameter("id", ID)
                          .getSingleResult())
                  .isNull();
              // Meanwhile the account is marked for deletion and that commits.
              ownTransaction.executeWithoutResult(
                  mark ->
                      entityManager
                          .createNativeQuery(
                              "UPDATE consultant SET delete_date = NOW() WHERE consultant_id = :id")
                          .setParameter("id", ID)
                          .executeUpdate());
              return consultants.lockActiveCallAdmitter(ID);
            });

    assertThat(seen).as("the locking read is not answered from the snapshot").isEmpty();
  }

  @Test
  void anActiveCounsellorIsReturnedAndTheDeletionLockRunsOnMariaDb() {
    java.util.Optional<String> admitter =
        transaction.execute(status -> consultants.lockActiveCallAdmitter(ID));
    java.util.Optional<String> locked =
        transaction.execute(status -> consultants.lockConsultant(ID));

    assertThat(admitter).contains(ID);
    assertThat(locked).contains(ID);
  }
}
