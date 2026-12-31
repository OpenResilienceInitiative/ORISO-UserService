package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.admin.service.IdentityReactivationRepairWriter;
import de.caritas.cob.userservice.api.admin.service.IdentityReactivationSagaStore;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.IdentityReactivator;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimRepository;
import de.caritas.cob.userservice.api.service.session.DeletionNoticeService;
import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreAttemptLimiter;
import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreOutcome;
import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = {"spring.profiles.active=testing", "multitenancy.enabled=true"})
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional
class TenantAspectTenantFilterIT {

  @Autowired private AdminRepository adminRepository;

  @Autowired private EntityManager entityManager;

  @Autowired private UserRepository users;

  @Test
  void publicRestoreFindsTheDeletedUserWithoutATenantAndClearsTechnicalContext() {
    var codec = new UsernameTranscoder();
    var name = "RestoreCase";
    var user =
        new User(
            "restore-test",
            null,
            codec.encodeUsername(name),
            "restore@synthetic.oriso.test",
            false);
    var now = LocalDateTime.now(ZoneOffset.UTC);
    user.setTenantId(83L);
    user.setDeleteDate(now.minusHours(1));
    user.setDeletionReadOnlyUntil(now.plusHours(1));
    user.setDeletionPausedBy(user.getUserId());
    user.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
    TenantContext.setCurrentTenant(83L);
    users.save(user);
    entityManager.flush();
    entityManager.clear();
    TenantContext.clear();

    // Use the test transaction for the real filtered repository and both saga steps.
    var store =
        new IdentityReactivationSagaStore(
            users,
            codec,
            mock(IdentityReactivator.class),
            mock(DeletionLifecycleService.class),
            mock(DeletionNoticeService.class));
    var limiter = mock(AccountRestoreAttemptLimiter.class);
    when(limiter.tryAcquire(name)).thenReturn(true);
    var auth = mock(IdentityAuthentication.class);
    when(auth.verifyPasswordAndSecondFactor("restorecase", "test-password", null))
        .thenReturn(IdentityAuthentication.SecondFactorCheck.VERIFIED);
    var service =
        new AccountRestoreService(
            limiter,
            store,
            mock(IdentityReactivationRepairWriter.class),
            mock(IdentityDeactivator.class),
            auth,
            mock(LiveChatAccountClaimRepository.class));
    assertThat(service.restore(name, "test-password", null))
        .isEqualTo(AccountRestoreOutcome.RESTORED);
    assertThat(TenantContext.getCurrentTenantData()).isNull();
  }

  @AfterEach
  void clearTenantContext() {
    TenantContext.clear();
  }

  @Test
  void technicalContext_ShouldSeeAllTenants_AfterTenantScopedQueryOnSamePersistenceContext() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    Admin tenantOneAdmin = admin("tenant-one-admin", 1L);
    Admin tenantEightyThreeAdmin = admin("tenant-eighty-three-admin", 83L);
    adminRepository.saveAll(Set.of(tenantOneAdmin, tenantEightyThreeAdmin));
    entityManager.flush();
    entityManager.clear();

    TenantContext.setCurrentTenant(1L);
    assertThat(
            adminRepository.findAllByIdIn(
                Set.of(tenantOneAdmin.getId(), tenantEightyThreeAdmin.getId())))
        .extracting(Admin::getTenantId)
        .containsExactly(1L);

    entityManager.clear();
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);

    assertThat(
            adminRepository.findAllByIdIn(
                Set.of(tenantOneAdmin.getId(), tenantEightyThreeAdmin.getId())))
        .extracting(Admin::getTenantId)
        .containsExactlyInAnyOrder(1L, 83L);
  }

  private Admin admin(String id, Long tenantId) {
    return Admin.builder()
        .id(id)
        .tenantId(tenantId)
        .username(id)
        .firstName("E2E")
        .lastName(id)
        .email(id + "@synthetic.oriso.test")
        .type(AdminType.TENANT)
        .build();
  }
}
