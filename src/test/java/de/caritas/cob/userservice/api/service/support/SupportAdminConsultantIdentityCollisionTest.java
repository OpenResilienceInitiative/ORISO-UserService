package de.caritas.cob.userservice.api.service.support;

import static de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver.mxid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.web.dto.GrantConsultantIdentityDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.consultant.create.GrantConsultantIdentityService;
import de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation.ConsultantAgencyRelationCreatorService;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.ConsultantTopicAgencyCompatibilityValidator;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityRoleUpdater;
import de.caritas.cob.userservice.api.service.ChatRecoveryEnrollmentPolicyService;
import de.caritas.cob.userservice.api.service.ChatRecoveryEnrollmentPolicyService.RecoveryPolicySnapshot;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityService;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityWriter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ORISO-UserService#1203 finding 1, end to end against a homeserver that keeps profiles.
 *
 * <p>The Support Admin's Matrix account and a later consultant identity for that admin share one
 * localpart, the admin's username. The sequence is: a support handshake provisions the account; the
 * admin is later granted a consultant identity, whose registration collides ({@code
 * M_USER_IN_USE}); the consultant is left without a chat identity and the repair adopts the
 * account. Whatever the order, the Matrix profile that ends up in advice-seeker rooms must not
 * carry the admin's real name.
 *
 * <p>Production code throughout: {@link SupportAdminMatrixAccount}, {@link
 * GrantConsultantIdentityService}, {@link ConsultantChatIdentityService} and the real {@link
 * MatrixSynapseService} gateway, talking to {@link FakeSynapseHomeserver}. Only the database and
 * Keycloak sides are stubbed.
 */
class SupportAdminConsultantIdentityCollisionTest {

  private static final String ADMIN_ID = "admin-1";
  private static final String USERNAME = "sam.support";
  private static final String REAL_NAME = "Sam Support";

  private final FakeSynapseHomeserver synapse = new FakeSynapseHomeserver();
  private final MatrixSynapseService gateway = synapse.gateway();
  private final ConsultantDisplayNameResolver resolver = new ConsultantDisplayNameResolver();
  private final ConsultantRepository consultantRepository = mock(ConsultantRepository.class);
  private final AtomicReference<Consultant> stored = new AtomicReference<>();

  private SupportAdminMatrixAccount supportAccount;
  private GrantConsultantIdentityService grant;
  private ConsultantChatIdentityService repair;

  @BeforeEach
  void wire() {
    var matrixConfig = new MatrixConfig();
    matrixConfig.setServerName(FakeSynapseHomeserver.SERVER_NAME);
    supportAccount = new SupportAdminMatrixAccount(gateway, matrixConfig, resolver);

    var admins = mock(AdminRepository.class);
    when(admins.findById(ADMIN_ID)).thenReturn(Optional.of(admin()));
    when(consultantRepository.findByIdAndDeleteDateIsNull(ADMIN_ID)).thenReturn(Optional.empty());
    when(consultantRepository.findByUsernameAndDeleteDateIsNull(anyString()))
        .thenReturn(Optional.empty());
    when(consultantRepository.findByMatrixUserId(anyString())).thenReturn(List.of());
    var recovery = mock(ChatRecoveryEnrollmentPolicyService.class);
    when(recovery.forNewConsultant(any())).thenReturn(new RecoveryPolicySnapshot("LOGIN", 1));
    var consultants = mock(ConsultantService.class);
    when(consultants.saveConsultant(any()))
        .thenAnswer(
            invocation -> {
              stored.set(invocation.getArgument(0));
              return stored.get();
            });
    var userHelper = mock(UserHelper.class);
    when(userHelper.getRandomPassword()).thenReturn("random-password");

    grant =
        new GrantConsultantIdentityService(
            recovery,
            admins,
            consultantRepository,
            mock(IdentityClient.class),
            mock(IdentityRoleUpdater.class),
            gateway,
            consultants,
            mock(ConsultantAgencyRelationCreatorService.class),
            userHelper,
            mock(ConsultantTopicAgencyCompatibilityValidator.class),
            mock(AdminScope.class),
            resolver);

    var writer = mock(ConsultantChatIdentityWriter.class);
    when(writer.find(ADMIN_ID)).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
    when(writer.attachChatIdentity(anyString(), anyString()))
        .thenAnswer(
            invocation -> {
              stored.get().setMatrixUserId(invocation.getArgument(1));
              return stored.get();
            });
    repair =
        new ConsultantChatIdentityService(
            consultantRepository,
            writer,
            gateway,
            userHelper,
            resolver,
            mock(de.caritas.cob.userservice.api.port.out.UserRepository.class));
  }

  @Test
  void supportHandshakeFirst_thenConsultantGrant_leavesNoRealNameOnTheProfile() throws Exception {
    var supportMatrixId = supportAccount.ensure(admin());
    assertThat(supportMatrixId).isEqualTo(mxid(USERNAME));
    assertThat(synapse.displayNameOf(supportMatrixId)).isNotEqualTo(REAL_NAME);

    grant.grantConsultantIdentityToAdmin(ADMIN_ID, grantRequest());
    // The localpart is taken by the live support account: the grant neither reactivates nor
    // renames it, and leaves the consultant to the chat identity repair.
    assertThat(stored.get().getMatrixUserId()).isNull();

    var repaired = repair.provisionMissingChatIdentity(ADMIN_ID);

    assertThat(repaired.getMatrixUserId()).isEqualTo(supportMatrixId);
    assertThat(synapse.displayNameOf(supportMatrixId))
        .isEqualTo(USERNAME)
        .doesNotContain("Sam")
        .doesNotContain("Support");
  }

  @Test
  void anAccountTheOldSupportPathStampedWithTheRealName_isRenamedWhenItBecomesAConsultant() {
    // Provisioned before this fix: the profile already carries the real name.
    synapse.account(mxid(USERNAME), REAL_NAME);

    grant.grantConsultantIdentityToAdmin(ADMIN_ID, grantRequest());
    var repaired = repair.provisionMissingChatIdentity(ADMIN_ID);

    assertThat(repaired.getMatrixUserId()).isEqualTo(mxid(USERNAME));
    assertThat(synapse.displayNameOf(mxid(USERNAME))).isEqualTo(USERNAME);
  }

  @Test
  void aDeactivatedSupportAccountIsReactivatedByTheGrantUnderTheResolvedName() {
    // Deactivated without erase, so the old profile is still there.
    synapse.account(mxid(USERNAME), REAL_NAME).deactivatedKeepingProfile(mxid(USERNAME));

    grant.grantConsultantIdentityToAdmin(ADMIN_ID, grantRequest());

    assertThat(stored.get().getMatrixUserId()).isEqualTo(mxid(USERNAME));
    assertThat(synapse.isDeactivated(mxid(USERNAME))).isFalse();
    assertThat(synapse.displayNameOf(mxid(USERNAME))).isEqualTo(USERNAME);
  }

  @Test
  void anErasedSupportAccountIsNotReactivatedByTheGrant() {
    // Frank's decision (21 Dec 2026): an erased account never comes back. Its username is taken,
    // so the grant is refused instead of leaving a counsellor that can never chat.
    synapse.deactivated(mxid(USERNAME));

    assertThatThrownBy(() -> grant.grantConsultantIdentityToAdmin(ADMIN_ID, grantRequest()))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);

    assertThat(stored.get()).isNull();
    assertThat(synapse.isDeactivated(mxid(USERNAME))).isTrue();
    assertThat(synapse.isErased(mxid(USERNAME))).isTrue();
  }

  private static Admin admin() {
    return Admin.builder()
        .id(ADMIN_ID)
        .username(USERNAME)
        .firstName("Sam")
        .lastName("Support")
        .email("sam@support.example")
        .tenantId(1L)
        .type(Admin.AdminType.SUPPORT)
        .build();
  }

  private static GrantConsultantIdentityDTO grantRequest() {
    var dto = new GrantConsultantIdentityDTO();
    dto.setAgencyIds(List.of(1L));
    return dto;
  }
}
