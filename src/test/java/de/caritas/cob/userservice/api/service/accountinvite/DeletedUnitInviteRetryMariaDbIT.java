package de.caritas.cob.userservice.api.service.accountinvite;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.port.out.AccountInviteRepository;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository;
import de.caritas.cob.userservice.api.service.accountinvite.allocation.IdAllocationMode;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkStatus;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-UserService#1803: on Dev the retry of the invitation revocation failed on every run with
 * "Illegal mix of collations (utf8mb4_general_ci,IMPLICIT) and (utf8mb4_unicode_ci,IMPLICIT)". The
 * database default there is {@code utf8mb4_unicode_ci} (set by ORISO-Helm), so {@code
 * deletion_audit_log.target_id} has it, while a cast in the query takes the connection's {@code
 * utf8mb4_general_ci}. H2 and a database with the server default cannot show this, so the test
 * first checks that it runs on Dev's collation.
 *
 * <pre>
 *   docker run -d --name invite-retry-mariadb-it -p 3315:3306 -e MARIADB_ROOT_PASSWORD=root \
 *     mariadb:10.11
 *   docker exec invite-retry-mariadb-it mariadb -uroot -proot -e \
 *     "CREATE DATABASE userservice CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3315/userservice \
 *     ./mvnw test -Dtest=DeletedUnitInviteRetryMariaDbIT -DfailIfNoTests=true
 * </pre>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
class DeletedUnitInviteRetryMariaDbIT {

  private static final long TENANT = 7L;
  private static final long AGENCY = 70L;
  private static final long LIVE_TENANT = 8L;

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

  @Autowired private DeletionAuditLogRepository deletionLog;
  @Autowired private AccountInviteRepository invites;
  @Autowired private AgencyInviteLinkRepository links;
  @Autowired private EntityManager entityManager;

  @BeforeEach
  void runsOnDevsCollation() {
    assertThat(
            entityManager
                .createNativeQuery(
                    "SELECT collation_name FROM information_schema.columns"
                        + " WHERE table_schema = DATABASE() AND table_name = 'deletion_audit_log'"
                        + " AND column_name = 'target_id'")
                .getSingleResult())
        .as("create the test database with utf8mb4_unicode_ci, as on Dev")
        .isEqualTo("utf8mb4_unicode_ci");
  }

  @AfterEach
  void cleanUp() {
    invites.deleteAll();
    links.deleteAll();
    deletionLog.deleteAll();
  }

  @Test
  void aDeletedTrägerStillInviting_Should_BeFoundOnADatabaseWithDevsCollation() {
    invite(TENANT, null);
    invite(LIVE_TENANT, null);
    reported(DeletionAuditTargetType.TENANT, TENANT);

    assertThat(
            deletionLog.findDeletedTenantsStillInviting(
                DeletionAuditTargetType.TENANT,
                List.of(DeletionAuditOutcome.SCHEDULED, DeletionAuditOutcome.EXECUTED),
                List.of(AccountInviteStatus.EMAIL_SENT),
                InviteLinkStatus.ACTIVE.name()))
        .containsExactly(String.valueOf(TENANT));
  }

  @Test
  void aDeletedBeratungsstelleWithAnActiveLink_Should_BeFoundOnADatabaseWithDevsCollation() {
    link(AGENCY);
    reported(DeletionAuditTargetType.AGENCY, AGENCY);

    assertThat(
            deletionLog.findDeletedAgenciesStillInviting(
                DeletionAuditTargetType.AGENCY,
                List.of(DeletionAuditOutcome.SCHEDULED, DeletionAuditOutcome.EXECUTED),
                List.of(AccountInviteStatus.EMAIL_SENT),
                InviteLinkStatus.ACTIVE.name()))
        .containsExactly(String.valueOf(AGENCY));
  }

  private void reported(DeletionAuditTargetType type, long id) {
    deletionLog.save(
        DeletionAuditLog.builder()
            .actorRole("SYSTEM")
            .targetType(type)
            .targetId(String.valueOf(id))
            .tenantId(TENANT)
            .outcome(DeletionAuditOutcome.EXECUTED)
            .createDate(LocalDateTime.now())
            .build());
  }

  private void invite(Long tenantId, Long agencyId) {
    String email = UUID.randomUUID() + "@example.org";
    invites.save(
        AccountInvite.builder()
            .targetRole(
                agencyId == null
                    ? AccountInviteTargetRole.TENANT_ADMIN
                    : AccountInviteTargetRole.COUNSELLOR)
            .tenantId(tenantId)
            .recipientEmail(email)
            .activeRecipientKey(email)
            .agencyId(agencyId)
            .agencyIdAllocationMode(agencyId == null ? null : IdAllocationMode.EXISTING)
            .status(AccountInviteStatus.EMAIL_SENT)
            .expiresAt(LocalDateTime.now().plusDays(30))
            .provisioningStatus(AccountInviteProvisioningStatus.PENDING)
            .emailVerificationStatus(EmailVerificationStatus.PENDING)
            .twoFactorStatus(TwoFactorGateStatus.PENDING_SETUP)
            .createDate(LocalDateTime.now())
            .updateDate(LocalDateTime.now())
            .build());
  }

  private void link(long agencyId) {
    links.save(
        AgencyInviteLink.builder()
            .token(UUID.randomUUID().toString())
            .tenantId(TENANT)
            .agencyId(agencyId)
            .linkKind("COUNSELLOR")
            .chatType("CHAT")
            .anonymity("ANONYMOUS")
            .consultantId("counsellor-1")
            .createdByUserId("admin-1")
            .createDate(LocalDateTime.now())
            .status(InviteLinkStatus.ACTIVE.name())
            .build());
  }
}
