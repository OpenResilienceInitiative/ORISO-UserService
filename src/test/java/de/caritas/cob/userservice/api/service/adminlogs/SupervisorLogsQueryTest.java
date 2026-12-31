package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.service.SupervisorLogsService;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogEntry;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogsResult;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs the real supervision-log SQL: scope, filters and names together. */
class SupervisorLogsQueryTest {

  private AdminLogsTestDatabase db;
  private AdminLogReach adminScope;
  private AdminLogPlaceNames placeNames;
  private SupervisorLogsService service;

  @BeforeEach
  void seed() {
    db = new AdminLogsTestDatabase("supervisor-logs-" + System.nanoTime());
    adminScope = mock(AdminLogReach.class);
    placeNames = mock(AdminLogPlaceNames.class);
    when(placeNames.resolve(any(), any()))
        .thenReturn(
            new AdminLogPlaceNames.Names(
                Map.of(4L, "Caritas Springfield", 5L, "Diakonie Shelbyville"),
                Map.of(7L, "Beratung Nord", 9L, "Beratung Süd", 11L, "Beratung West")));
    // Multitenancy on: rows without tenant belong to Träger 1.
    when(adminScope.tenantlessRowsOf(any()))
        .thenAnswer(
            call ->
                Long.valueOf(1L).equals(call.getArgument(0))
                    ? AdminLogReach.TenantlessRows.ALL
                    : AdminLogReach.TenantlessRows.NONE);
    service = new SupervisorLogsService(db.named, adminScope, placeNames);

    db.consultant("sup", "sup.login", "Sup One");
    db.consultant("act", "act.login", "");
    db.session(1, 4L, 7L);
    db.session(2, 4L, 9L);
    db.session(3, 5L, 11L);

    db.supervision(105, 1, "sup", "act", at(11, 30, 9), at(12, 4, 9), "act", null);
    db.supervision(101, 1, "sup", "act", at(12, 1, 10), null, null, null);
    db.supervision(102, 2, "sup", "act", at(12, 2, 10), at(12, 3, 10), "act", null);
    db.supervision(103, 3, "sup", "act", at(12, 2, 12), null, null, null);
    db.supervision(104, 1, "sup", "act", at(12, 4, 10), null, null, 105L);
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void tenantAdmin_Should_ReadOnlyOwnTenant_When_NoFilter() {
    tenantAdminOf(4L);

    SupervisorLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(5);
    assertThat(result.getData())
        .extracting(SupervisorLogEntry::getAction)
        .containsExactly("REPLACED", "REMOVED", "ADDED", "ADDED", "ADDED");
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getTenantId()).isEqualTo(4L));
  }

  /**
   * ORISO-Frontend#2974: the supervisor's account is deleted and their rows stay with the cases.
   * The log keeps every event, without the name.
   */
  @Test
  void aDeletedSupervisor_Should_StayInTheLogWithoutAName() {
    tenantAdminOf(4L);
    db.jdbc.update("UPDATE session_supervisor SET supervisor_consultant_id = NULL");
    db.jdbc.update("DELETE FROM consultant WHERE consultant_id = 'sup'");

    var result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(5);
    assertThat(result.getData())
        .extracting(SupervisorLogEntry::getAction)
        .containsExactly("REPLACED", "REMOVED", "ADDED", "ADDED", "ADDED");
    assertThat(result.getData())
        .allSatisfy(
            entry -> {
              assertThat(entry.getSupervisorConsultantId()).isNull();
              assertThat(entry.getSupervisorName()).isNull();
              assertThat(entry.getActorConsultantId()).isEqualTo("act");
            });
  }

  /** The one who added it is deleted, and the case had no other owner to name. */
  @Test
  void aDeletedAdder_Should_StayInTheLogWithoutAName() {
    tenantAdminOf(4L);
    db.jdbc.update("UPDATE session_supervisor SET added_by_consultant_id = NULL WHERE id = 101");

    var result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(5);
    assertThat(result.getData())
        .filteredOn(entry -> entry.getRelationId() == 101L)
        .singleElement()
        .satisfies(
            entry -> {
              assertThat(entry.getSupervisorName()).isEqualTo("Sup One");
              assertThat(entry.getActorName()).isNull();
            });
  }

  /** CodeRabbit on #2025: the case owner who took the adder's place did not add it. */
  @Test
  void theOwnerWhoReplacedADeletedAdder_Should_NotBeNamedInTheLog() {
    tenantAdminOf(4L);
    db.jdbc.update("UPDATE session_supervisor SET added_by_replaced = TRUE WHERE id = 101");

    assertThat(list(AdminLogFilter.none()).getData())
        .filteredOn(entry -> entry.getRelationId() == 101L)
        .singleElement()
        .satisfies(
            entry -> {
              assertThat(entry.getActorConsultantId()).isNull();
              assertThat(entry.getActorUsername()).isNull();
              assertThat(entry.getActorName()).isNull();
            });
  }

  @Test
  void tenantAdmin_Should_ReadNothing_When_ForeignTenantRequested() {
    tenantAdminOf(4L);

    SupervisorLogsResult result = list(filter(5L, null));

    assertThat(result.getTotal()).isZero();
    assertThat(result.getData()).isEmpty();
    verifyNoInteractions(placeNames);
  }

  @Test
  void tenantAdmin_Should_ReadNothing_When_AgencyOfAnotherTenantRequested() {
    tenantAdminOf(4L);

    SupervisorLogsResult result = list(filter(null, 11L));

    assertThat(result.getTotal()).isZero();
    assertThat(result.getData()).isEmpty();
  }

  @Test
  void agencyAdmin_Should_ReadNothing_When_ForeignAgencyRequested() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(4L, Set.of(9L)));

    SupervisorLogsResult result = list(filter(null, 7L));

    assertThat(result.getTotal()).isZero();
    assertThat(result.getData()).isEmpty();
    verifyNoInteractions(placeNames);
  }

  @Test
  void agencyAdmin_Should_ReadOnlyTheRequestedOwnAgency() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(4L, Set.of(7L, 9L)));

    SupervisorLogsResult result = list(filter(null, 9L));

    assertThat(result.getTotal()).isEqualTo(2);
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getAgencyId()).isEqualTo(9L));
  }

  @Test
  void agencyAdmin_Should_ReadOnlyOwnAgencies_When_NoFilter() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(4L, Set.of(9L)));

    SupervisorLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(2);
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getAgencyId()).isEqualTo(9L));
  }

  @Test
  void platform_Should_ReadTheRequestedTenant() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    SupervisorLogsResult result = list(filter(5L, null));

    assertThat(result.getTotal()).isEqualTo(1);
    assertThat(result.getData().get(0).getRelationId()).isEqualTo(103L);
  }

  @Test
  void platform_Should_ReadAllTenants_When_NoFilter() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    assertThat(list(AdminLogFilter.none()).getTotal()).isEqualTo(6);
  }

  @Test
  void dateFilter_Should_KeepTheWholeBerlinDay() {
    tenantAdminOf(4L);
    // 2 Dec Berlin = 1 Dec 23:00 .. 2 Dec 23:00 UTC: only the 10:00 UTC addition of 102.
    SupervisorLogsResult result =
        list(AdminLogFilter.of("2026-12-02", "2026-12-02", null, null, null, types()));

    assertThat(result.getTotal()).isEqualTo(1);
    assertThat(result.getData().get(0).getRelationId()).isEqualTo(102L);
    assertThat(result.getData().get(0).getAction()).isEqualTo("ADDED");
  }

  @Test
  void dateFilter_Should_IncludeBothExactInstantBounds() {
    tenantAdminOf(4L);

    SupervisorLogsResult result =
        list(
            AdminLogFilter.of(
                "2026-12-03T10:00:00Z", "2026-12-04T10:00:00Z", null, null, null, types()));

    assertThat(result.getData())
        .extracting(SupervisorLogEntry::getAction)
        .containsExactly("REPLACED", "REMOVED");
    assertThat(result.getTotal()).isEqualTo(2);
  }

  @Test
  void typeFilter_Should_KeepOnlyTheRequestedActions_InDataAndTotal() {
    tenantAdminOf(4L);

    SupervisorLogsResult result =
        list(AdminLogFilter.of(null, null, null, null, List.of("REMOVED", "REPLACED"), types()));

    assertThat(result.getTotal()).isEqualTo(2);
    assertThat(result.getData())
        .extracting(SupervisorLogEntry::getAction)
        .containsExactly("REPLACED", "REMOVED");
  }

  @Test
  void rows_Should_CarryTenantAndAgencyNames_ResolvedOnceForThePage() {
    tenantAdminOf(4L);

    SupervisorLogsResult result = list(AdminLogFilter.none());

    SupervisorLogEntry replaced = result.getData().get(0);
    assertThat(replaced.getTenantId()).isEqualTo(4L);
    assertThat(replaced.getTenantName()).isEqualTo("Caritas Springfield");
    assertThat(replaced.getAgencyId()).isEqualTo(7L);
    assertThat(replaced.getAgencyName()).isEqualTo("Beratung Nord");
    assertThat(replaced.getSupervisorName()).isEqualTo("Sup One");
    // No display name: first and last name, never the login.
    assertThat(replaced.getActorName()).isEqualTo("First Last");
    assertThat(replaced.getPreviousSupervisorName()).isEqualTo("Sup One");
    verify(placeNames).resolve(Set.of(4L), Set.of(7L, 9L));
  }

  @Test
  void paging_Should_ApplyAfterFilters() {
    tenantAdminOf(4L);

    SupervisorLogsResult result = service.listSupervisorLogs(2, 2, AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(5);
    assertThat(result.getData())
        .extracting(SupervisorLogEntry::getAction)
        .containsExactly("ADDED", "ADDED");
    assertThat(result.getData())
        .extracting(SupervisorLogEntry::getRelationId)
        .containsExactly(102L, 101L);
  }

  @Test
  void ordering_Should_ListARemovalBeforeItsAddition_When_BothHaveTheSameTime() {
    tenantAdminOf(4L);
    db.supervision(106, 2, "sup", "act", at(12, 5, 10), at(12, 5, 10), "act", null);
    db.supervision(107, 2, "sup", "act", at(12, 5, 10), null, null, null);

    SupervisorLogsResult result =
        list(AdminLogFilter.of("2026-12-05", "2026-12-05", null, null, null, types()));

    assertThat(result.getData())
        .extracting(e -> e.getRelationId() + ":" + e.getAction())
        .containsExactly("107:ADDED", "106:REMOVED", "106:ADDED");
  }

  /** ORISO-Admin#1786: a display name that is only the login is no name to show. */
  @ParameterizedTest
  @ValueSource(strings = {"ling.bouvier_at_oriso.org", "ling.bouvier"})
  void names_Should_BeTheRealName_When_TheDisplayNameIsTheLogin(String login) {
    db.consultant("ling", login, login, "Ling", "Bouvier");
    db.consultant("sam", "sam.okafor", "sam.okafor", "Sam", "Okafor");
    db.consultant("noor", "noor.haddad", "noor.haddad", "Noor", "Haddad");
    db.session(90, 4L, 7L);
    db.supervision(900, 90, "sam", "ling", LocalDateTime.of(2027, 1, 5, 9, 0), null, null, null);
    db.supervision(
        901,
        90,
        "noor",
        "ling",
        LocalDateTime.of(2027, 1, 6, 9, 0),
        LocalDateTime.of(2027, 1, 7, 9, 0),
        "sam",
        900L);
    tenantAdminOf(4L);

    var data = service.listSupervisorLogs(1, 3, AdminLogFilter.none()).getData();

    assertThat(data)
        .extracting(
            e -> e.getRelationId() + ":" + e.getAction(),
            e -> e.getSupervisorName(),
            e -> e.getActorName())
        .containsExactlyInAnyOrder(
            tuple("900:ADDED", "Sam Okafor", "Ling Bouvier"),
            tuple("901:REPLACED", "Noor Haddad", "Ling Bouvier"),
            tuple("901:REMOVED", "Noor Haddad", "Sam Okafor"));
    assertThat(data)
        .filteredOn(entry -> "REPLACED".equals(entry.getAction()))
        .singleElement()
        .satisfies(entry -> assertThat(entry.getPreviousSupervisorName()).isEqualTo("Sam Okafor"));
  }

  @Test
  void paging_Should_Refuse_When_TheOffsetWouldOverflow() {
    tenantAdminOf(4L);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> service.listSupervisorLogs(Integer.MAX_VALUE, 200, AdminLogFilter.none()))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
  }

  private SupervisorLogsResult list(AdminLogFilter filter) {
    return service.listSupervisorLogs(1, 20, filter);
  }

  private void tenantAdminOf(Long tenantId) {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(tenantId));
  }

  private static AdminLogFilter filter(Long tenantId, Long agencyId) {
    return AdminLogFilter.of(null, null, tenantId, agencyId, null, types());
  }

  private static Set<String> types() {
    return SupervisorLogsService.TYPES;
  }

  private static LocalDateTime at(int month, int day, int hour) {
    return LocalDateTime.of(2026, month, day, hour, 0);
  }
}
