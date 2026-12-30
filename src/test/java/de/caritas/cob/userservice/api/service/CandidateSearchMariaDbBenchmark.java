package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.web.controller.CaseHandoverController;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.agency.CaseSharingGate;
import de.caritas.cob.userservice.api.service.chat.CrossTraegerNames;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.CaseHandoverEmailNotification;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantFilterParameterResolver;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.MariaDBContainer;

/** #1993. Explicit opt-in only, always on a fresh disposable database. */
@EnabledIfSystemProperty(named = "candidate.benchmark", matches = "true")
@DataJpaTest(
    showSql = false,
    properties = {
      "multitenancy.enabled=true",
      "spring.liquibase.enabled=true",
      "spring.liquibase.contexts=dev,seed",
      "spring.jpa.hibernate.ddl-auto=validate",
      "spring.datasource.hikari.minimum-idle=1",
      "spring.datasource.hikari.maximum-pool-size=1"
    })
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
  CaseHandoverController.class,
  CaseHandoverService.class,
  MembersOnlyChatAccess.class,
  CrossTraegerNames.class,
  TenantFilterParameterResolver.class,
  ConsultantDisplayNameResolver.class
})
@MockitoBean(
    types = {
      CaseHandoverLogsService.class,
      SessionSupervisorFacade.class,
      CaseHandoverPolicyCacheService.class,
      SessionOwnershipService.class,
      EventNotificationService.class,
      CaseHandoverEmailNotification.class,
      CaseHandoverMatrixRepairService.class,
      MatrixSessionSystemMessageService.class,
      ConsultantService.class,
      AuthenticatedUser.class,
      ScheduledTaskClaimService.class,
      AdminScope.class,
      CaseSharingGate.class,
      TeamSessionReadOnlyService.class
    })
class CandidateSearchMariaDbBenchmark {
  private static final boolean LARGE_POOL = Boolean.getBoolean("candidate.largePool");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    var db =
        new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"))
            .withDatabaseName("userservice");
    if (LARGE_POOL) {
      db.withCommand("--innodb-buffer-pool-size=256M");
    }
    db.start();
    registry.add("spring.datasource.url", db::getJdbcUrl);
    registry.add("spring.datasource.username", db::getUsername);
    registry.add("spring.datasource.password", db::getPassword);
  }

  @Autowired CaseHandoverController endpoint;
  @Autowired JdbcTemplate db;
  @Autowired HikariDataSource pool;
  @Autowired SessionRepository sessions;
  @Autowired ConsultantRepository consultants;
  @MockitoBean UserAccountService accounts;
  @MockitoBean AgencyService agencies;
  @MockitoBean MatrixSynapseService matrix;
  @MockitoBean Clock clock;

  private String caller;
  private boolean outage;
  private int directoryCalls, matrixCalls, projected;
  private long selection, projection;

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  private void wire() {
    var fixed =
        Clock.fixed(java.time.Instant.parse("2026-12-22T00:00:00Z"), java.time.ZoneOffset.UTC);
    when(clock.instant()).thenAnswer(i -> fixed.instant());
    when(clock.getZone()).thenReturn(fixed.getZone());
    when(accounts.retrieveValidatedConsultant())
        .thenAnswer(
            i -> {
              var reader = consultants.findById(caller).orElseThrow();
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                      selection = System.nanoTime() - selection;
                    }
                  });
              selection = System.nanoTime();
              return reader;
            });
    when(matrix.findJoinedRoomsForMatrixUser(anyString()))
        .thenAnswer(
            i -> {
              matrixCalls++;
              return outage ? Optional.empty() : Optional.of(List.of("!room100095:test"));
            });
    when(agencies.getAgencies(anyList()))
        .thenAnswer(
            i -> {
              directoryCalls++;
              if (outage) throw new IllegalStateException("synthetic outage");
              return List.of(new AgencyDTO().id(1993L).name("Test"));
            });
    ((Advised) sessions)
        .addAdvice(
            0,
            (MethodInterceptor)
                invocation -> {
                  if (!invocation.getMethod().getName().startsWith("findHandoverCandidates"))
                    return invocation.proceed();
                  long start = System.nanoTime();
                  var rows = (List<?>) invocation.proceed();
                  projection += System.nanoTime() - start;
                  projected += rows.size();
                  return rows;
                });
  }

  @Test
  void benchmark() {
    TenantContext.setCurrentTenant(7L);
    assertThat(db.queryForObject("select @@innodb_buffer_pool_size", Long.class))
        .isEqualTo((LARGE_POOL ? 256L : 16L) * 1024 * 1024);
    wire();
    var fixture = new CandidateSearchDataset(db);
    for (int n : List.of(100, 1000, 10000)) {
      fixture.growTo(n);
      measure(n);
    }
    fixture.addOwnCase();
    run(10000, new Scenario("own", "300002", 0, false, List.of()), "check", 1);
  }

  private record Scenario(
      String name, String query, int offset, boolean archived, List<Long> ids) {}

  private void measure(int n) {
    var active = new ArrayList<Long>();
    for (long block = n - 10; block >= 0; block -= 10) {
      for (int digit = 3; digit <= 9; digit++)
        active.add(CandidateSearchDataset.ACTIVE + block + digit);
    }
    var archived =
        active.stream()
            .map(id -> id + CandidateSearchDataset.ARCHIVE - CandidateSearchDataset.ACTIVE)
            .toList();
    var narrow = active.stream().filter(id -> id % 100 == 9).toList();
    var local = active.stream().filter(id -> id % 10 != 4).toList();
    var cases =
        List.of(
            new Scenario("first", "", 0, false, active),
            new Scenario("deep", "", active.size() - 15, false, active),
            new Scenario("empty", "", active.size(), false, active),
            new Scenario("archive", "", 0, true, archived),
            new Scenario("text", "  LOCAL visible  ", 0, false, local),
            new Scenario("restricted", "restricted", 0, false, List.of()),
            new Scenario("none", "", 0, false, List.of()),
            new Scenario("narrowText", "asker", 0, false, narrow),
            new Scenario("narrow", "", 0, false, narrow));
    for (var scenario : cases) {
      caller =
          switch (scenario.name) {
            case "narrow", "narrowText" -> "narrow";
            case "none" -> "none";
            default -> "reader";
          };
      run(n, scenario, "first", 1);
      run(n, scenario, "cold", Integer.getInteger("candidate.cold", 20));
      run(n, scenario, "warmup", Integer.getInteger("candidate.warmup", 5));
      run(n, scenario, "warm", Integer.getInteger("candidate.runs", 40));
    }
    caller = "reader";
    // Traverse all results, including the tail, outside the timed samples.
    for (var scenario : cases) {
      if (scenario.offset != 0 || scenario.name.startsWith("narrow")) continue;
      for (int start = 0; start < scenario.ids.size(); start += 200) {
        var page =
            endpoint.searchCandidates(scenario.query, start, 200, scenario.archived).getBody();
        assertThat(page.getTotal()).isEqualTo(scenario.ids.size());
        assertThat(page.getSessions())
            .extracting(row -> row.getSession().getId())
            .isEqualTo(scenario.ids.subList(start, Math.min(start + 200, scenario.ids.size())));
      }
    }
    for (var query : List.of("hidden", "secret", "hiddenuser")) {
      run(n, new Scenario("privacy", query, 0, false, List.of()), "check", 1);
    }
    outage = true;
    run(n, cases.get(0), "check", 1);
    outage = false;
  }

  private long[] counters() {
    return db
        .query(
            "show session status where Variable_name in ('Com_select','Rows_read')",
            (rs, row) -> rs.getLong(2))
        .stream()
        .mapToLong(Long::longValue)
        .toArray();
  }

  private void run(int n, Scenario scenario, String phase, int repetitions) {
    for (int i = 0; i < repetitions; i++) {
      projection = 0;
      projected = directoryCalls = matrixCalls = 0;
      if (phase.equals("cold")) pool.getHikariPoolMXBean().softEvictConnections();
      long[] before = counters();
      long start = System.nanoTime();
      var page =
          endpoint
              .searchCandidates(scenario.query, scenario.offset, 15, scenario.archived)
              .getBody();
      long elapsed = System.nanoTime() - start;
      long[] after = counters();
      verifyBudget(n, scenario.name, page.getCount(), after[0] - before[0], after[1] - before[1]);
      assertThat(selection).isBetween(1L, elapsed);
      verifyPage(scenario, page);
      if (!phase.equals("warmup")) {
        System.out.printf(
            "CANDIDATE,%d,%s,%s,%d,%d,%d,%d,%d,%d,%d,%d%n",
            n,
            scenario.name,
            phase,
            elapsed,
            selection,
            projection,
            projected,
            after[0] - before[0],
            after[1] - before[1],
            matrixCalls,
            directoryCalls);
      }
    }
  }

  static void verifyBudget(int n, String scenario, int count, long selects, long reads) {
    // Allow the original scan on both sides of the comparison. Two rooms per ten cases
    // need a members-only check, one of those also needs the orphan check.
    int roomBatches = Math.ceilDiv(n / 5, 200) + Math.ceilDiv(n / 10, 200);
    int secondaryCandidates =
        switch (scenario) {
          case "none" -> 0;
          case "narrow", "narrowText" -> n * 79 / 100; // 80% ordinary minus 1% main matches
          default -> n / 5;
        };
    int batches = roomBatches + Math.ceilDiv(secondaryCandidates, 500);
    // Four reader queries, the projection, then details and status for a nonempty page.
    long selectLimit = 5L + batches + (count == 0 ? 0 : 2);
    // Leave room for different join plans and a full chat or session_topic scan per batch.
    long readLimit = 8L * n + (long) batches * (n / 5);
    assertThat(selects).as("SELECTs for %s at %s", scenario, n).isBetween(1L, selectLimit);
    assertThat(reads).as("Rows_read for %s at %s", scenario, n).isBetween(1L, readLimit);
  }

  private void verifyPage(Scenario scenario, ConsultantSessionListResponseDTO page) {
    var ids = scenario.ids.stream().skip(scenario.offset).limit(15).toList();
    assertThat(page.getTotal()).isEqualTo(scenario.ids.size());
    assertThat(page.getOffset()).isEqualTo(scenario.offset);
    assertThat(page.getCount()).isEqualTo(ids.size());
    assertThat(page.getSessions()).extracting(row -> row.getSession().getId()).isEqualTo(ids);
    assertThat(directoryCalls).isEqualTo(ids.isEmpty() ? 0 : 1);
    assertThat(matrixCalls)
        .isEqualTo(!scenario.archived && ids.stream().anyMatch(id -> id % 10 == 5) ? 1 : 0);
    for (var row : page.getSessions()) {
      long id = row.getSession().getId();
      var owner = row.getConsultant();
      boolean hidden = id % 10 == 4;
      assertThat(owner.getId()).isEqualTo(hidden ? "other" : "local");
      assertThat(owner.getFirstName()).isEqualTo(hidden ? null : "Local");
      assertThat(owner.getLastName()).isEqualTo(hidden ? null : "Visible");
      assertThat(owner.getUsername()).isEqualTo(hidden ? null : "localuser");
      assertThat(owner.getInternalName()).isEqualTo(hidden ? null : "Local Visible");
      assertThat(row.getAgency().getId()).isEqualTo(1993L);
      assertThat(row.getAgency().getName()).isEqualTo(outage ? null : "Test");
      assertThat(row.getCaseHandoverStatus().getCanViewContent())
          .isEqualTo(!outage && id == 100095);
    }
  }
}
