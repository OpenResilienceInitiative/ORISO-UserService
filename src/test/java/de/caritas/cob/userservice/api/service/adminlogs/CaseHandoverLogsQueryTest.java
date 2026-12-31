package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService.CaseHandoverLogEntry;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService.CaseHandoverLogsResult;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs the real case-handover-log SQL: scope, filters and names together. */
class CaseHandoverLogsQueryTest {

  private AdminLogsTestDatabase db;
  private AdminLogReach adminScope;
  private AdminLogPlaceNames placeNames;
  private CaseHandoverLogsService service;

  @BeforeEach
  void seed() {
    db = new AdminLogsTestDatabase("handover-logs-" + System.nanoTime());
    adminScope = mock(AdminLogReach.class);
    placeNames = mock(AdminLogPlaceNames.class);
    when(placeNames.resolve(any(), any()))
        .thenReturn(
            new AdminLogPlaceNames.Names(
                Map.of(1L, "Caritas Eins", 4L, "Caritas Springfield", 5L, "Diakonie Shelbyville"),
                Map.of(7L, "Beratung Nord", 9L, "Beratung Süd", 11L, "Beratung West"),
                1L));
    // Multitenancy on: rows without tenant belong to Träger 1.
    when(adminScope.tenantlessRowsOf(any()))
        .thenAnswer(
            call ->
                Long.valueOf(1L).equals(call.getArgument(0))
                    ? AdminLogReach.TenantlessRows.ALL
                    : AdminLogReach.TenantlessRows.NONE);
    service = new CaseHandoverLogsService(db.named, adminScope, placeNames);

    db.consultant("req", "req.login", "Requester Shown");
    db.session(1, 4L, 7L);
    db.session(2, 4L, 9L);
    db.session(3, 5L, 11L);
    db.session(4, null, 12L);

    db.handover(201, 1, "GRANTED", "req", LocalDateTime.of(2026, 12, 1, 10, 0));
    db.handover(202, 2, "DENIED", "req", LocalDateTime.of(2026, 12, 2, 10, 0));
    db.handover(203, 3, "GRANTED", "req", LocalDateTime.of(2026, 12, 2, 11, 0));
    db.handover(204, 2, "WITHDRAWN", "req", LocalDateTime.of(2026, 12, 3, 22, 59, 59));
    db.handover(205, 4, "GRANTED", "req", LocalDateTime.of(2026, 12, 4, 9, 0));
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void tenantAdmin_Should_ReadOnlyOwnTenant() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));

    CaseHandoverLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(3);
    assertThat(result.getData())
        .extracting(CaseHandoverLogEntry::getRequestId)
        .containsExactly(204L, 202L, 201L);
  }

  @Test
  void tenantOneAdmin_Should_StillReadLegacyRowsWithoutTenant() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(1L));

    CaseHandoverLogsResult result = list(filter(1L, null));

    assertThat(result.getData())
        .extracting(CaseHandoverLogEntry::getRequestId)
        .containsExactly(205L);
    // The row carries the Träger it was filtered by, not an empty one.
    assertThat(result.getData().get(0).getTenantId()).isEqualTo(1L);
    assertThat(result.getData().get(0).getTenantName()).isEqualTo("Caritas Eins");
  }

  @Test
  void tenantOneAdmin_Should_NotReadRowsWithoutTenant_When_NoneAreTheirs() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(1L));
    when(adminScope.tenantlessRowsOf(1L)).thenReturn(AdminLogReach.TenantlessRows.NONE);

    assertThat(list(filter(1L, null)).getTotal()).isZero();
  }

  /** ORISO-Admin#1786: a display name that is only the login is no name to show. */
  @ParameterizedTest
  @ValueSource(strings = {"ling.bouvier_at_oriso.org", "ling.bouvier"})
  void names_Should_BeTheRealName_When_TheDisplayNameIsTheLogin(String login) {
    db.consultant("ling", login, login, "Ling", "Bouvier");
    db.session(5, 4L, 7L);
    db.handover(206, 5, "GRANTED", "ling", LocalDateTime.of(2026, 12, 5, 9, 0));
    db.jdbc.update(
        "UPDATE case_handover_request SET previous_consultant_id = 'ling' WHERE id = 206");
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));

    CaseHandoverLogEntry entry = list(AdminLogFilter.none()).getData().get(0);

    assertThat(entry.getRequesterName()).isEqualTo("Ling Bouvier");
    assertThat(entry.getPreviousName()).isEqualTo("Ling Bouvier");
  }

  @Test
  void names_Should_StayEmpty_When_OnlyTheLoginIsStored() {
    String login = new UsernameTranscoder().encodeUsername("ling.bouvier@oriso.org");
    db.consultant("anon", login, null, "ling.bouvier@oriso.org", "Admin");
    db.session(5, 4L, 7L);
    db.handover(206, 5, "GRANTED", "anon", LocalDateTime.of(2026, 12, 5, 9, 0));
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));

    assertThat(list(AdminLogFilter.none()).getData().get(0).getRequesterName()).isNull();
  }

  @Test
  void paging_Should_Refuse_When_TheOffsetWouldOverflow() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> service.listCaseHandoverLogs(Integer.MAX_VALUE, 200, AdminLogFilter.none()))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
  }

  @Test
  void tenantAdmin_Should_ReadNothing_When_ForeignTenantRequested() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));

    CaseHandoverLogsResult result = list(filter(5L, null));

    assertThat(result.getTotal()).isZero();
    assertThat(result.getData()).isEmpty();
    verifyNoInteractions(placeNames);
  }

  @Test
  void tenantAdmin_Should_ReadNothing_When_AgencyOfAnotherTenantRequested() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));

    CaseHandoverLogsResult result = list(filter(null, 11L));

    assertThat(result.getTotal()).isZero();
  }

  @Test
  void agencyAdmin_Should_ReadNothing_When_ForeignAgencyRequested() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(4L, Set.of(7L)));

    CaseHandoverLogsResult result = list(filter(null, 9L));

    assertThat(result.getTotal()).isZero();
    assertThat(result.getData()).isEmpty();
  }

  @Test
  void agencyAdmin_Should_ReadOnlyOwnAgency() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(4L, Set.of(7L)));

    CaseHandoverLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getData())
        .extracting(CaseHandoverLogEntry::getRequestId)
        .containsExactly(201L);
  }

  @Test
  void platform_Should_NarrowToTenantAndAgency() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    assertThat(list(AdminLogFilter.none()).getTotal()).isEqualTo(5);
    assertThat(list(filter(4L, 9L)).getData())
        .extracting(CaseHandoverLogEntry::getRequestId)
        .containsExactly(204L, 202L);
  }

  @Test
  void dateFilter_Should_KeepWholeBerlinDays_InclusiveOfTheLastSecond() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));
    // 2..3 Dec Berlin = 1 Dec 23:00 .. 3 Dec 23:00 UTC (exclusive): 202 and 204 (22:59:59).
    CaseHandoverLogsResult result =
        list(
            AdminLogFilter.of(
                "2026-12-02", "2026-12-03", null, null, null, CaseHandoverLogsService.TYPES));

    assertThat(result.getData())
        .extracting(CaseHandoverLogEntry::getRequestId)
        .containsExactly(204L, 202L);
    assertThat(result.getTotal()).isEqualTo(2);
  }

  @Test
  void typeFilter_Should_KeepOnlyTheRequestedStatuses() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    CaseHandoverLogsResult result =
        list(
            AdminLogFilter.of(
                null, null, null, null, List.of("granted"), CaseHandoverLogsService.TYPES));

    assertThat(result.getTotal()).isEqualTo(3);
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getStatus()).isEqualTo("GRANTED"));
  }

  @Test
  void rows_Should_CarryTenantAndAgencyNames() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));

    CaseHandoverLogsResult result = list(AdminLogFilter.none());

    CaseHandoverLogEntry first = result.getData().get(0);
    assertThat(first.getTenantId()).isEqualTo(4L);
    assertThat(first.getTenantName()).isEqualTo("Caritas Springfield");
    assertThat(first.getAgencyId()).isEqualTo(9L);
    assertThat(first.getAgencyName()).isEqualTo("Beratung Süd");
    assertThat(first.getRequesterName()).isEqualTo("Requester Shown");
    verify(placeNames).resolve(Set.of(4L), Set.of(7L, 9L));
  }

  /** ORISO-Frontend#2974: the log outlives the account, without the name. */
  @Test
  void rows_Should_StayReadable_When_TheCounsellorsAreDeleted() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(4L));
    db.deletedCounsellors(204, "12345678-aaaa", "87654321-bbbb");

    CaseHandoverLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(3);
    CaseHandoverLogEntry deleted = result.getData().get(0);
    assertThat(deleted.getRequestId()).isEqualTo(204L);
    assertThat(deleted.getRequesterConsultantId()).isEqualTo("12345678-aaaa");
    assertThat(deleted.getRequesterName()).isEqualTo("Deleted counselor #12345678");
    assertThat(deleted.getPreviousConsultantId()).isEqualTo("87654321-bbbb");
    assertThat(deleted.getPreviousName()).isEqualTo("Deleted counselor #87654321");
  }

  private CaseHandoverLogsResult list(AdminLogFilter filter) {
    return service.listCaseHandoverLogs(1, 20, filter);
  }

  private static AdminLogFilter filter(Long tenantId, Long agencyId) {
    return AdminLogFilter.of(null, null, tenantId, agencyId, null, CaseHandoverLogsService.TYPES);
  }
}
