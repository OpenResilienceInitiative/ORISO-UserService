package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository.KindTotals;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Runs the appointment counter statements (UserService#1880) against a real MariaDB with the
 * Liquibase-built schema: the native {@code INSERT ... ON DUPLICATE KEY UPDATE}, the clamp at zero
 * and the period sums. Same env-var pattern as {@link StatisticsRetentionMariaDbIT}.
 *
 * <pre>
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3314/userservice \
 *     ./mvnw test -Dtest=ConsultantAppointmentStatMariaDbIT -DfailIfNoTests=true
 * </pre>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
class ConsultantAppointmentStatMariaDbIT {

  private static final LocalDate DAY = LocalDate.parse("2026-07-02");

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

  @Autowired private ConsultantAppointmentStatRepository counters;
  @Autowired private ConsultantRepository consultants;
  @Autowired private jakarta.persistence.EntityManager entityManager;

  /**
   * The shared lock the statistics recorder takes on a counsellor before counting for them (#1881
   * review): the statement must run on MariaDB and return the row.
   */
  @Test
  void findForAppointmentStatisticsShouldReadTheCounsellorWithASharedLock() {
    var id = "a1880000-0000-0000-0000-000000001881";
    entityManager
        .createNativeQuery(
            "INSERT INTO consultant (consultant_id, username, first_name, last_name, email) "
                + "VALUES (:id, 'stat-lock', 'Stat', 'Lock', 'stat-lock@example.org')")
        .setParameter("id", id)
        .executeUpdate();

    assertThat(consultants.findForAppointmentStatistics(id))
        .hasValueSatisfying(consultant -> assertThat(consultant.getId()).isEqualTo(id));
    assertThat(consultants.findForAppointmentStatistics("no-such-counsellor")).isEmpty();
  }

  @Test
  void addShouldCreateThenIncrementAndNeverGoBelowZero() {
    counters.add("a", 1L, DAY, "VIDEO", 1, 0);
    counters.add("a", 1L, DAY, "VIDEO", 1, 0);
    counters.add("a", 1L, DAY, "VIDEO", 0, 1);
    counters.add("a", 1L, DAY.plusDays(40), "VIDEO", 1, 0);
    counters.add("b", 1L, DAY, "VIDEO", 1, 0);
    counters.add("a", 2L, DAY, "VIDEO", 5, 5);

    assertThat(counters.sumInPeriod("a", 1L, DAY, DAY.plusDays(1)))
        .extracting(KindTotals::getKind, KindTotals::getRealised, KindTotals::getCancelled)
        .containsExactly(tuple("VIDEO", 2L, 1L));
    // The same pseudonym in another tenant has its own totals.
    assertThat(counters.sumInPeriod("a", 2L, DAY, DAY.plusDays(1)))
        .extracting(KindTotals::getKind, KindTotals::getRealised, KindTotals::getCancelled)
        .containsExactly(tuple("VIDEO", 5L, 5L));
    assertThat(counters.deleteByConsultantHmac("a")).isEqualTo(3);
  }

  @Test
  void subtractShouldStopAtZeroAndNeverCreateACounter() {
    counters.add("a", 1L, DAY, "VIDEO", 2, 0);
    counters.add("a", 1L, DAY, "VIDEO", 0, 2);

    counters.subtract("a", 1L, DAY, "VIDEO", 2, 0); // realised reaches zero
    counters.subtract("a", 1L, DAY, "VIDEO", 1, 0); // ... and stays there
    counters.subtract("a", 1L, DAY, "VIDEO", 0, 2); // cancelled reaches zero
    counters.subtract("a", 1L, DAY, "VIDEO", 0, 1); // ... and stays there
    assertThat(counters.subtract("a", 1L, DAY, "PHONE", 1, 0)).isZero();

    assertThat(counters.findAll())
        .extracting(c -> c.getKind(), c -> c.getRealisedCount(), c -> c.getCancelledCount())
        .containsExactly(tuple("VIDEO", 0, 0));
  }
}
