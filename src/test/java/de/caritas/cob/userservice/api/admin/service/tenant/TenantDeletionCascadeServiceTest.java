package de.caritas.cob.userservice.api.admin.service.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionFailureDTO.KindEnum;
import de.caritas.cob.userservice.api.admin.facade.AskerUserAdminFacade;
import de.caritas.cob.userservice.api.admin.facade.ConsultantAdminFacade;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.delete.DeleteAdminService;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdminService;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyDeletionIncompleteException;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyGroupChatDeleter;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.accountinvite.DeletedUnitInviteRevocation;
import de.caritas.cob.userservice.api.service.accountinvite.DeletedUnitInviteRevocation.Revoked;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestClientException;

@ExtendWith(MockitoExtension.class)
class TenantDeletionCascadeServiceTest {

  private static final long TENANT_ID = 121L;

  @Mock private DeletedUnitInviteRevocation inviteRevocation;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private ConsultantAdminFacade consultantAdminFacade;
  @Mock private UserRepository userRepository;
  @Mock private AskerUserAdminFacade askerUserAdminFacade;
  @Mock private AdviceSeekerTenantMove adviceSeekerTenantMove;
  @Mock private AdminRepository adminRepository;
  @Mock private DeleteAdminService deleteAdminService;
  @Mock private AgencyAdminService agencyAdminService;
  @Mock private AgencyGroupChatDeleter groupChatDeleter;
  @Mock private AdminScope adminScope;

  private TenantDeletionCascadeService service;

  @BeforeEach
  void setUp() {
    service =
        new TenantDeletionCascadeService(
            inviteRevocation,
            consultantRepository,
            consultantAdminFacade,
            userRepository,
            askerUserAdminFacade,
            adviceSeekerTenantMove,
            adminRepository,
            deleteAdminService,
            agencyAdminService,
            groupChatDeleter,
            adminScope);
    lenient()
        .when(groupChatDeleter.findChatsOfTenant(TENANT_ID))
        .thenReturn(new AgencyGroupChatDeleter.TenantChats(List.of(), Set.of(), Set.of()));
    lenient().when(adminScope.current()).thenReturn(new AdminScope.Platform());
  }

  @Test
  void cascade_Should_refuseAndTouchNothing_When_callerIsNotAPlatformAdmin() {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(TENANT_ID));

    assertThatThrownBy(() -> service.cascade(TENANT_ID)).isInstanceOf(ForbiddenException.class);

    verifyNoInteractions(
        inviteRevocation,
        consultantRepository,
        consultantAdminFacade,
        userRepository,
        askerUserAdminFacade,
        adminRepository,
        deleteAdminService,
        agencyAdminService);
  }

  @Test
  void cascade_Should_markEveryChildOfTheTraeger_inParentBeforeAgencyOrder() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(2, 1));
    when(consultantRepository.findByTenantIdAndDeleteDateIsNull(TENANT_ID))
        .thenReturn(List.of(consultant("c1"), consultant("c2")));
    when(userRepository.findActiveAdviceSeekersOfTenant(TENANT_ID))
        .thenReturn(List.of(asker("u1")));
    when(adminRepository.findByTenantIdAndType(TENANT_ID, AdminType.AGENCY))
        .thenReturn(List.of(admin("aa1")));
    when(adminRepository.findByTenantIdAndType(TENANT_ID, AdminType.TENANT))
        .thenReturn(List.of(admin("ta1")));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of(7L, 8L));

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isTrue();
    assertThat(result.getInvites()).isEqualTo(3L);
    assertThat(result.getConsultants()).isEqualTo(2L);
    assertThat(result.getAdviceSeekers()).isEqualTo(1L);
    assertThat(result.getAgencyAdmins()).isEqualTo(1L);
    assertThat(result.getTenantAdmins()).isEqualTo(1L);
    assertThat(result.getAgencies()).isEqualTo(2L);
    assertThat(result.getFailures()).isEmpty();

    // Invites first, so no account appears in the Träger while it is emptied; then each agency
    // through its own cascade (Admin#1524), then whatever no agency covered.
    var order =
        inOrder(
            inviteRevocation,
            consultantAdminFacade,
            askerUserAdminFacade,
            deleteAdminService,
            agencyAdminService);
    order.verify(inviteRevocation).revokeForTenant(TENANT_ID);
    order.verify(agencyAdminService).markAgencyForDeletion(7L);
    order.verify(agencyAdminService).markAgencyForDeletion(8L);
    order.verify(consultantAdminFacade).markConsultantForDeletion("c1", true);
    order.verify(consultantAdminFacade).markConsultantForDeletion("c2", true);
    order.verify(askerUserAdminFacade).markAskerForDeletion("u1");
    order.verify(deleteAdminService).deleteAgencyAdmin("aa1");
    order.verify(deleteAdminService).deleteTenantAdmin("ta1");
  }

  /** ORISO-Frontend#3066: Träger 8 still counsels u2, so only what they have here goes. */
  @Test
  void cascade_Should_keepTheAccount_When_anotherTraegerStillCounselsTheAdviceSeeker() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(userRepository.findActiveAdviceSeekersOfTenant(TENANT_ID))
        .thenReturn(List.of(asker("u1"), asker("u2")));
    lenient().when(adviceSeekerTenantMove.moveAwayFrom("u2", TENANT_ID)).thenReturn(true);

    var result = service.cascade(TENANT_ID);

    assertThat(result.getAdviceSeekers()).isEqualTo(1L);
    assertThat(result.getComplete()).isTrue();
    verify(askerUserAdminFacade).markAskerForDeletion("u1");
    verify(askerUserAdminFacade, never()).markAskerForDeletion("u2");
  }

  /** Not knowing whether somebody else counsels them must not delete their account. */
  @Test
  void cascade_Should_keepTheAccountAndReportIt_When_theMoveFails() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(userRepository.findActiveAdviceSeekersOfTenant(TENANT_ID))
        .thenReturn(List.of(asker("u1")));
    lenient()
        .when(adviceSeekerTenantMove.moveAwayFrom("u1", TENANT_ID))
        .thenThrow(new IllegalStateException("Keycloak down"));

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isFalse();
    assertThat(result.getFailures()).extracting(failure -> failure.getId()).containsExactly("u1");
    verify(askerUserAdminFacade, never()).markAskerForDeletion("u1");
  }

  @Test
  void cascade_Should_carryOnAndReportTheFailure_When_oneChildCannotBeMarked() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(consultantRepository.findByTenantIdAndDeleteDateIsNull(TENANT_ID))
        .thenReturn(List.of(consultant("c1"), consultant("c2")));
    doThrow(new IllegalStateException("Matrix down"))
        .when(consultantAdminFacade)
        .markConsultantForDeletion("c1", true);
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of(7L));
    doThrow(new RestClientException("409")).when(agencyAdminService).markAgencyForDeletion(7L);

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isFalse();
    assertThat(result.getConsultants()).isEqualTo(1L);
    assertThat(result.getAgencies()).isZero();
    assertThat(result.getFailures())
        .extracting("kind", "id", "reason")
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(KindEnum.AGENCY, "7", "RestClientException"),
            org.assertj.core.groups.Tuple.tuple(
                KindEnum.CONSULTANT, "c1", "IllegalStateException"));
    verify(consultantAdminFacade).markConsultantForDeletion("c2", true);
  }

  /** What the first call left at the centre must not be reported as done. */
  @Test
  void cascade_Should_reportTheAgency_When_itsOwnCascadeIsIncomplete() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of(7L, 8L));
    doThrow(new AgencyDeletionIncompleteException(7L))
        .when(agencyAdminService)
        .markAgencyForDeletion(7L);

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isFalse();
    assertThat(result.getAgencies()).isEqualTo(1L);
    assertThat(result.getFailures())
        .extracting("kind", "id", "reason")
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                KindEnum.AGENCY, "7", "AgencyDeletionIncompleteException"));
  }

  /** CodeRabbit on #2046: the marked centre is not listed again, but its group chat is there. */
  @Test
  void cascade_Should_retryTheGroupChatsAnEarlierCallKept_When_noAgencyIsLeft() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of());
    var kept = groupChat(31L, 7L);
    var other = groupChat(32L, 8L);
    when(groupChatDeleter.findChatsOfTenant(TENANT_ID))
        .thenReturn(
            new AgencyGroupChatDeleter.TenantChats(List.of(kept, other), Set.of(7L, 8L), Set.of()));
    when(groupChatDeleter.deleteChat(eq(kept), any()))
        .thenThrow(new IllegalStateException("Synapse down"));

    var result = service.cascade(TENANT_ID);

    verify(groupChatDeleter).deleteChat(other, Set.of(7L, 8L));
    assertThat(result.getComplete()).isFalse();
    assertThat(result.getFailures())
        .extracting("kind", "id", "reason")
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(KindEnum.AGENCY, "7", "IllegalStateException"));
  }

  /** The centre's own cascade reported it in this call: once is enough. */
  @Test
  void cascade_Should_reportTheAgencyOnce_When_itsGroupChatStillCannotBeDeleted() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of(7L));
    doThrow(new AgencyDeletionIncompleteException(7L))
        .when(agencyAdminService)
        .markAgencyForDeletion(7L);
    var kept = groupChat(31L, 7L);
    when(groupChatDeleter.findChatsOfTenant(TENANT_ID))
        .thenReturn(new AgencyGroupChatDeleter.TenantChats(List.of(kept), Set.of(7L), Set.of()));
    when(groupChatDeleter.deleteChat(eq(kept), any()))
        .thenThrow(new IllegalStateException("Synapse down"));

    assertThat(service.cascade(TENANT_ID).getFailures()).hasSize(1);
  }

  @Test
  void cascade_Should_reportAGroupChatWhoseCentreNobodyKnows() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of());
    when(groupChatDeleter.findChatsOfTenant(TENANT_ID))
        .thenReturn(new AgencyGroupChatDeleter.TenantChats(List.of(), Set.of(), Set.of(7L)));

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isFalse();
    assertThat(result.getFailures())
        .extracting("kind", "id")
        .containsExactly(org.assertj.core.groups.Tuple.tuple(KindEnum.AGENCY, "7"));
  }

  private static Chat groupChat(Long id, Long agencyId) {
    var chat = new Chat();
    chat.setId(id);
    chat.setChatAgencies(java.util.Set.of(new ChatAgency(agencyId, chat, agencyId)));
    return chat;
  }

  /** A centre marked by an earlier call is not listed again; its conversations still go. */
  @Test
  void cascade_Should_markTheConversationsOfPeopleRegisteredElsewhere_When_noAgencyIsLeft() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of());
    when(adviceSeekerTenantMove.findRegisteredElsewhereWithSessionsAt(TENANT_ID))
        .thenReturn(List.of("u8", "u9"));
    doThrow(new IllegalStateException("lock"))
        .when(adviceSeekerTenantMove)
        .markSessionsAt("u8", TENANT_ID);

    var result = service.cascade(TENANT_ID);

    verify(adviceSeekerTenantMove).markSessionsAt("u9", TENANT_ID);
    verifyNoInteractions(askerUserAdminFacade);
    assertThat(result.getAdviceSeekers()).isZero();
    assertThat(result.getComplete()).isFalse();
    assertThat(result.getFailures())
        .extracting("kind", "id")
        .containsExactly(org.assertj.core.groups.Tuple.tuple(KindEnum.ADVICE_SEEKER, "u8"));
  }

  @Test
  void cascade_Should_reportTheFailure_When_theAgenciesCannotBeListed() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID))
        .thenThrow(new RestClientException("down"));

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isFalse();
    assertThat(result.getFailures())
        .extracting("kind", "id")
        .containsExactly(org.assertj.core.groups.Tuple.tuple(KindEnum.AGENCY, null));
  }

  @Test
  void cascade_Should_doNothing_When_theTraegerIsAlreadyEmpty() {
    when(inviteRevocation.revokeForTenant(TENANT_ID)).thenReturn(new Revoked(0, 0));
    when(agencyAdminService.findActiveAgencyIdsOfTenant(TENANT_ID)).thenReturn(List.of());

    var result = service.cascade(TENANT_ID);

    assertThat(result.getComplete()).isTrue();
    assertThat(result.getConsultants()).isZero();
    verifyNoInteractions(consultantAdminFacade, askerUserAdminFacade, deleteAdminService);
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, -1L})
  void cascade_Should_refuse_When_theTenantIsThePlatformOrInvalid(long tenantId) {
    assertThatThrownBy(() -> service.cascade(tenantId)).isInstanceOf(BadRequestException.class);
    verifyNoInteractions(inviteRevocation, consultantRepository, agencyAdminService);
  }

  private static Consultant consultant(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    return consultant;
  }

  private static User asker(String id) {
    var user = new User();
    user.setUserId(id);
    return user;
  }

  private static Admin admin(String id) {
    var admin = new Admin();
    admin.setId(id);
    return admin;
  }
}
