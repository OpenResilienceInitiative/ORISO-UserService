package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * With multitenancy switched off, AdminScope reads every non-agency admin as "platform". A log
 * still keeps a Träger admin with a Träger in their token to that Träger.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AdminLogReachTest {

  @Mock private AdminScope adminScope;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private TenantService tenantService;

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
  void nonPlatformCallerOnTenantZero_Should_BeRefused() {
    // Tenant 0 is the platform's; without the platform roles it is nobody's Träger.
    when(authenticatedUser.getTenantId()).thenReturn(0L);

    assertThatThrownBy(() -> reach.current()).isInstanceOf(ForbiddenException.class);
  }

  @Test
  void legacyRowsOfTenantOne_Should_FollowMultitenancy() {
    when(tenantService.isMultitenancyEnabled()).thenReturn(true);
    assertThat(reach.legacyRowsBelongToTenantOne()).isTrue();

    when(tenantService.isMultitenancyEnabled()).thenReturn(false);
    assertThat(reach.legacyRowsBelongToTenantOne()).isFalse();
  }
}
