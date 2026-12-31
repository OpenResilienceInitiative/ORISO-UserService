package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.AdminAgency;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService.CaseHandoverLogEntry;
import de.caritas.cob.userservice.api.service.SupervisorLogsService;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogEntry;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * An install with multitenancy off, as dev, staging and prod run: older sessions carry no tenant,
 * newer ones their agency's Träger. The real AdminScope, AdminLogReach and log SQL run together. A
 * Träger admin reads their own Träger, with Träger 1 owning the rows without tenant; a tenant-0
 * claim reads Träger 1; an agency admin reads only their own agencies; nobody reads Träger 5 from
 * another Träger.
 */
@SuppressWarnings("unchecked")
class AdminLogsSingleTenantQueryTest {

  private static final Set<String> TRAEGER_ADMIN =
      Set.of(UserRole.SINGLE_TENANT_ADMIN.getValue(), UserRole.USER_ADMIN.getValue());
  private static final Set<String> AGENCY_ADMIN =
      Set.of(UserRole.RESTRICTED_AGENCY_ADMIN.getValue(), UserRole.USER_ADMIN.getValue());

  private AdminLogsTestDatabase db;
  private AuthenticatedUser caller;
  private AdminAgencyRepository adminAgencyRepository;
  private CaseHandoverLogsService handoverLogs;
  private SupervisorLogsService supervisorLogs;

  @BeforeEach
  void seed() {
    db = new AdminLogsTestDatabase("single-tenant-logs-" + System.nanoTime());
    caller = new AuthenticatedUser();
    caller.setUserId("admin-1");
    adminAgencyRepository = mock(AdminAgencyRepository.class);

    AdminScope adminScope =
        new AdminScope(
            caller,
            mock(AdminRepository.class),
            adminAgencyRepository,
            mock(ConsultantRepository.class),
            mock(ConsultantAgencyRepository.class),
            mock(AgencyService.class),
            mock(UserRepository.class),
            mock(SessionRepository.class),
            mock(UserAgencyRepository.class),
            mock(de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository.class));
    ReflectionTestUtils.setField(adminScope, "multitenancyEnabled", false);
    TenantService tenantService = mock(TenantService.class);
    when(tenantService.isMultitenancyEnabled()).thenReturn(false);
    AgencyService agencies = mock(AgencyService.class);
    // Nothing sets the tenant during a request with multitenancy off: a session at Träger 5's
    // Beratungsstelle 11 can carry no tenant. Beratungsstelle 13 has no Träger: Träger 1's.
    when(agencies.getAgenciesWithoutCaching(any()))
        .thenAnswer(
            call ->
                ((List<Long>) call.getArgument(0))
                    .stream()
                        .map(
                            id ->
                                new AgencyDTO()
                                    .id(id)
                                    .tenantId(
                                        id == 11L
                                            ? Long.valueOf(5L)
                                            : id == 13L ? null : Long.valueOf(1L)))
                        .toList());
    AdminLogReach reach = new AdminLogReach(adminScope, caller, tenantService, db.named, agencies);

    AdminLogPlaceNames placeNames = mock(AdminLogPlaceNames.class);
    when(placeNames.resolve(any(), any()))
        .thenReturn(
            new AdminLogPlaceNames.Names(
                Map.of(),
                Map.of(
                    7L,
                    "Beratung Nord",
                    9L,
                    "Beratung Süd",
                    11L,
                    "Beratung Ost",
                    13L,
                    "Beratung Mitte")));
    handoverLogs = new CaseHandoverLogsService(db.named, reach, placeNames);
    supervisorLogs = new SupervisorLogsService(db.named, reach, placeNames);

    db.consultant("req", "req.login", "Requester Shown");
    db.session(1, null, 7L);
    db.session(2, 1L, 9L);
    db.session(3, 5L, 11L);
    db.session(4, null, 11L);
    db.session(5, null, 13L);

    db.handover(201, 1, "GRANTED", "req", LocalDateTime.of(2026, 12, 1, 10, 0));
    db.handover(202, 2, "DENIED", "req", LocalDateTime.of(2026, 12, 2, 10, 0));
    db.handover(203, 3, "GRANTED", "req", LocalDateTime.of(2026, 12, 3, 10, 0));
    db.handover(204, 4, "GRANTED", "req", LocalDateTime.of(2026, 12, 4, 10, 0));
    db.handover(205, 5, "GRANTED", "req", LocalDateTime.of(2026, 12, 5, 10, 0));
    db.supervision(101, 1, "req", "req", LocalDateTime.of(2026, 12, 1, 10, 0), null, null, null);
    db.supervision(102, 2, "req", "req", LocalDateTime.of(2026, 12, 2, 10, 0), null, null, null);
    db.supervision(103, 3, "req", "req", LocalDateTime.of(2026, 12, 3, 10, 0), null, null, null);
    db.supervision(104, 4, "req", "req", LocalDateTime.of(2026, 12, 4, 10, 0), null, null, null);
  }

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void tenantOneAdmin_Should_ReadTenantOneAndRowsWithoutTenant() {
    signIn(TRAEGER_ADMIN, 1L);

    assertThat(handoverIds()).containsExactly(205L, 202L, 201L);
    assertThat(supervisionIds()).containsExactly(102L, 101L);
  }

  @Test
  void tenantZeroClaim_Should_ReadLikeTenantOne_NotThePlatform() {
    signIn(TRAEGER_ADMIN, 0L);

    assertThat(handoverIds()).containsExactly(205L, 202L, 201L);
    assertThat(supervisionIds()).containsExactly(102L, 101L);
  }

  @Test
  void otherTraegerAdmin_Should_ReadOnlyTheirTraeger() {
    // Including the session without tenant at Träger 5's Beratungsstelle 11.
    signIn(TRAEGER_ADMIN, 5L);

    assertThat(handoverIds()).containsExactly(204L, 203L);
    assertThat(supervisionIds()).containsExactly(104L, 103L);
  }

  @Test
  void traegerAdmin_Should_ReadNothingOfAnotherTraeger_WhenFilteringForIt() {
    signIn(TRAEGER_ADMIN, 1L);

    assertThat(
            handoverLogs
                .listCaseHandoverLogs(1, 20, new AdminLogFilter(null, null, 5L, null, null))
                .getData())
        .isEmpty();
  }

  @Test
  void agencyAdmin_Should_ReadOnlyOwnAgency_WhateverTheTenantClaim() {
    when(adminAgencyRepository.findByAdminId("admin-1"))
        .thenReturn(List.of(AdminAgency.builder().agencyId(7L).build()));

    for (Long claim : new Long[] {null, 0L, 1L, 5L}) {
      signIn(AGENCY_ADMIN, claim);

      assertThat(handoverIds()).containsExactly(201L);
      assertThat(supervisionIds()).containsExactly(101L);
    }
  }

  @Test
  void agencyAdminWithoutAgencies_Should_ReadNothing() {
    when(adminAgencyRepository.findByAdminId("admin-1")).thenReturn(List.of());
    signIn(AGENCY_ADMIN, 1L);

    assertThat(handoverIds()).isEmpty();
    assertThat(supervisionIds()).isEmpty();
  }

  private void signIn(Set<String> roles, Long tenantId) {
    caller.setRoles(roles);
    caller.setTenantId(tenantId);
  }

  private List<Long> handoverIds() {
    return handoverLogs.listCaseHandoverLogs(1, 20, AdminLogFilter.none()).getData().stream()
        .map(CaseHandoverLogEntry::getRequestId)
        .toList();
  }

  private List<Long> supervisionIds() {
    return supervisorLogs.listSupervisorLogs(1, 20, AdminLogFilter.none()).getData().stream()
        .map(SupervisorLogEntry::getRelationId)
        .toList();
  }
}
