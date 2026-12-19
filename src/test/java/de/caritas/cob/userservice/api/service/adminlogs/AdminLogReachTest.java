package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * With multitenancy switched off, AdminScope reads every non-agency admin as "platform". A log
 * still keeps a Träger admin with a Träger in their token to that Träger; a tenant-0 claim reads
 * Träger 1 there, and is refused with multitenancy on.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AdminLogReachTest {

  @Mock private AdminScope adminScope;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private TenantService tenantService;
  @Mock private NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  @Mock private AgencyService agencyService;

  @InjectMocks private AdminLogReach reach;

  @BeforeEach
  void multitenancyOff() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());
    when(authenticatedUser.getRoles()).thenReturn(Set.of("user-admin", "tenant-admin"));
  }

  @Test
  void traegerAdmin_Should_KeepOwnTenant_When_AdminScopeSaysPlatform() {
    when(authenticatedUser.getTenantId()).thenReturn(4L);

    assertThat(reach.current()).isEqualTo(new AdminScope.Tenant(4L));
  }

  @Test
  void platformAdmin_Should_StayPlatform() {
    when(authenticatedUser.getTenantId()).thenReturn(0L);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);

    assertThat(reach.current()).isEqualTo(new AdminScope.Platform());
  }

  @Test
  void technicalUser_Should_StayPlatform() {
    when(authenticatedUser.getTenantId()).thenReturn(4L);
    when(authenticatedUser.getRoles()).thenReturn(Set.of("technical"));

    assertThat(reach.current()).isEqualTo(new AdminScope.Platform());
  }

  @Test
  void adminWithoutTenant_Should_StayPlatform_OnATrulySingleTenantDeployment() {
    when(authenticatedUser.getTenantId()).thenReturn(null);

    assertThat(reach.current()).isEqualTo(new AdminScope.Platform());
  }

  @Test
  void narrowerReach_Should_PassThrough() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(null, Set.of(7L)));
    when(authenticatedUser.getTenantId()).thenReturn(4L);

    assertThat(reach.current()).isEqualTo(new AdminScope.Agencies(null, Set.of(7L)));
  }

  @Test
  void nonPlatformCallerOnTenantZero_Should_BeRefused_When_MultitenancyIsOn() {
    // Tenant 0 is the platform's: without the platform roles it is nobody's Träger.
    when(tenantService.isMultitenancyEnabled()).thenReturn(true);
    when(authenticatedUser.getTenantId()).thenReturn(0L);

    assertThatThrownBy(() -> reach.current()).isInstanceOf(ForbiddenException.class);
  }

  @Test
  void nonPlatformCallerOnTenantZero_Should_ReadTenantOne_When_MultitenancyIsOff() {
    // A single-tenant install may issue tenant 0 to its admins: Träger 1, never the platform.
    when(tenantService.isMultitenancyEnabled()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(0L);

    assertThat(reach.current()).isEqualTo(new AdminScope.Tenant(1L));
  }

  @Test
  void negativeTenant_Should_NeverReadAsPlatform() {
    when(authenticatedUser.getTenantId()).thenReturn(-3L);

    when(tenantService.isMultitenancyEnabled()).thenReturn(false);
    assertThat(reach.current()).isEqualTo(new AdminScope.Tenant(1L));

    when(tenantService.isMultitenancyEnabled()).thenReturn(true);
    assertThatThrownBy(() -> reach.current()).isInstanceOf(ForbiddenException.class);
  }

  @Test
  void agencyAdminOnTenantZero_Should_KeepAgencies() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(null, Set.of(7L)));
    when(authenticatedUser.getTenantId()).thenReturn(0L);

    assertThat(reach.current()).isEqualTo(new AdminScope.Agencies(null, Set.of(7L)));
  }

  @Test
  void rowsWithoutTenant_Should_BelongToTenantOne_When_MultitenancyIsOn() {
    when(tenantService.isMultitenancyEnabled()).thenReturn(true);

    assertThat(reach.tenantlessRowsOf(1L)).isEqualTo(AdminLogReach.TenantlessRows.ALL);
    assertThat(reach.tenantlessRowsOf(4L)).isEqualTo(AdminLogReach.TenantlessRows.NONE);
    assertThat(reach.tenantlessRowsOf(null)).isEqualTo(AdminLogReach.TenantlessRows.NONE);
  }

  @Test
  void rowsWithoutTenant_Should_BeHidden_When_BeratungsstellenAreUnreadable() {
    when(tenantService.isMultitenancyEnabled()).thenReturn(false);
    when(namedParameterJdbcTemplate.queryForList(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.<java.util.Map<String, ?>>any(),
            org.mockito.ArgumentMatchers.eq(Long.class)))
        .thenReturn(List.of(7L));
    when(agencyService.getAgenciesWithoutCaching(List.of(7L)))
        .thenThrow(new IllegalStateException("agency service down"));

    assertThat(reach.tenantlessRowsOf(1L)).isEqualTo(AdminLogReach.TenantlessRows.NONE);
  }
}
