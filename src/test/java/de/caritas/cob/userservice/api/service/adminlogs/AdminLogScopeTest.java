package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogScope.Nothing;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogScope.Rows;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Filters only ever narrow what the caller may read; a foreign id reads nothing. */
class AdminLogScopeTest {

  private static final AdminScope.Reach PLATFORM = new AdminScope.Platform();
  private static final AdminScope.Reach TENANT_4 = new AdminScope.Tenant(4L);
  private static final AdminScope.Reach AGENCIES_7_9 = new AdminScope.Agencies(4L, Set.of(7L, 9L));

  // ─── platform ───

  @Test
  void platform_Should_ReadEverything_When_NoFilterGiven() {
    assertThat(AdminLogScope.narrow(PLATFORM, null, null)).isEqualTo(new Rows(null, null));
  }

  @Test
  void platform_Should_ReadTheRequestedTenantAndAgency() {
    assertThat(AdminLogScope.narrow(PLATFORM, 5L, 11L)).isEqualTo(new Rows(5L, Set.of(11L)));
  }

  // ─── Träger admin ───

  @Test
  void tenantAdmin_Should_ReadOwnTenant_When_NoFilterGiven() {
    assertThat(AdminLogScope.narrow(TENANT_4, null, null)).isEqualTo(new Rows(4L, null));
  }

  @Test
  void tenantAdmin_Should_ReadOwnTenant_When_OwnTenantRequested() {
    assertThat(AdminLogScope.narrow(TENANT_4, 4L, null)).isEqualTo(new Rows(4L, null));
  }

  @Test
  void tenantAdmin_Should_ReadNothing_When_ForeignTenantRequested() {
    assertThat(AdminLogScope.narrow(TENANT_4, 5L, null)).isInstanceOf(Nothing.class);
  }

  @Test
  void tenantAdmin_Should_KeepOwnTenantFilter_When_AgencyRequested() {
    // A foreign agency is then ruled out by the tenant filter on the same row.
    assertThat(AdminLogScope.narrow(TENANT_4, null, 11L)).isEqualTo(new Rows(4L, Set.of(11L)));
  }

  // ─── Beratungsstellen-Admin ───

  @Test
  void agencyAdmin_Should_ReadOwnAgencies_When_NoFilterGiven() {
    assertThat(AdminLogScope.narrow(AGENCIES_7_9, null, null))
        .isEqualTo(new Rows(4L, Set.of(7L, 9L)));
  }

  @Test
  void agencyAdmin_Should_ReadOneOwnAgency_When_ItIsRequested() {
    assertThat(AdminLogScope.narrow(AGENCIES_7_9, 4L, 9L)).isEqualTo(new Rows(4L, Set.of(9L)));
  }

  @Test
  void agencyAdmin_Should_ReadNothing_When_ForeignAgencyRequested() {
    assertThat(AdminLogScope.narrow(AGENCIES_7_9, null, 11L)).isInstanceOf(Nothing.class);
  }

  @Test
  void agencyAdmin_Should_ReadNothing_When_ForeignTenantRequested() {
    assertThat(AdminLogScope.narrow(AGENCIES_7_9, 5L, 7L)).isInstanceOf(Nothing.class);
  }

  @Test
  void agencyAdmin_Should_ReadNothing_When_AssignedToNoAgency() {
    assertThat(AdminLogScope.narrow(new AdminScope.Agencies(4L, Set.of()), null, null))
        .isInstanceOf(Nothing.class);
  }

  @Test
  void agencyAdminWithoutTenant_Should_StillBeLimitedToOwnAgencies() {
    // Single-tenant deployment: no tenant to compare, the agency list still binds.
    AdminScope.Reach singleTenant = new AdminScope.Agencies(null, Set.of(7L));

    assertThat(AdminLogScope.narrow(singleTenant, null, 8L)).isInstanceOf(Nothing.class);
    assertThat(AdminLogScope.narrow(singleTenant, null, null))
        .isEqualTo(new Rows(null, Set.of(7L)));
  }
}
