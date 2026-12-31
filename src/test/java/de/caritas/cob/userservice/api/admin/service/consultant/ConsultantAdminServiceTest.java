package de.caritas.cob.userservice.api.admin.service.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.AccountManager;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.create.CreateConsultantSaga;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.ConsultantPreDeletionService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.GroupsAtOtherCentres.Decision;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService;
import de.caritas.cob.userservice.api.admin.service.consultant.update.ConsultantUpdateService;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
public class ConsultantAdminServiceTest {

  @InjectMocks private ConsultantAdminService consultantAdminService;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure callIdentityErasure;

  @Mock
  private de.caritas.cob.userservice.api.admin.service.consultant.delete.GroupsAtOtherCentres
      groupsAtOtherCentres;

  @BeforeEach
  void groupsElsewhere() {
    lenient()
        .when(groupsAtOtherCentres.decide(any(), anyBoolean()))
        .thenReturn(new Decision(false, Set.of()));
  }

  @Mock private ConsultantRepository consultantRepository;
  @Mock private de.caritas.cob.userservice.api.picture.ConsultantPictureStore pictureStore;

  @Mock private CreateConsultantSaga createConsultantSaga;

  @Mock private ConsultantUpdateService consultantUpdateService;

  @Mock private ConsultantPreDeletionService consultantPreDeletionService;

  @Mock private SessionRepository sessionRepository;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyRevocation membersOnlyRevocation;

  @Mock private SessionOwnershipService sessionOwnershipService;

  @Mock private CaseHandoverRequestRepository caseHandoverRequestRepository;

  @Mock private SessionSupervisorRepository sessionSupervisorRepository;

  @Mock private StaffCircleService staffCircleService;

  @Mock
  private de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService
      roomCleanupService;

  @Mock private AuthenticatedUser authenticatedUser;

  @Mock private AccountManager accountManager;

  @Mock private DeletionLifecycleService deletionLifecycleService;

  @Mock private ConsultantTopicRepository consultantTopicRepository;

  @Mock private TopicService topicService;

  @Mock
  private de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService
      deletionAuditService;

  @Mock
  private de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher
      lifecycleEventPublisher;

  @Test
  public void createNewConsultant_Should_enrichResponseWithTopicNames() {
    var embedded = new ConsultantDTO().id("c1");
    var response = new ConsultantAdminResponseDTO().embedded(embedded);
    when(this.createConsultantSaga.createNewConsultant(any(CreateConsultantDTO.class)))
        .thenReturn(response);
    when(this.consultantTopicRepository.findTopicIdsByConsultantId("c1"))
        .thenReturn(List.of(3L, 7L));
    when(this.topicService.getAllTopicsMap())
        .thenReturn(
            Map.of(
                3L, new TopicDTO().id(3L).name("Addiction"),
                7L, new TopicDTO().id(7L).name("Family")));

    var result = this.consultantAdminService.createNewConsultant(mock(CreateConsultantDTO.class));

    assertEquals(2, result.getEmbedded().getTopics().size());
    assertEquals(
        Set.of("Addiction", "Family"),
        result.getEmbedded().getTopics().stream()
            .map(t -> t.getName())
            .collect(java.util.stream.Collectors.toSet()));
  }

  @Test
  public void createNewConsultant_Should_returnEmptyTopics_When_consultantHasNoTopics() {
    var response = new ConsultantAdminResponseDTO().embedded(new ConsultantDTO().id("c1"));
    when(this.createConsultantSaga.createNewConsultant(any(CreateConsultantDTO.class)))
        .thenReturn(response);
    when(this.consultantTopicRepository.findTopicIdsByConsultantId("c1")).thenReturn(List.of());

    var result = this.consultantAdminService.createNewConsultant(mock(CreateConsultantDTO.class));

    assertEquals(0, result.getEmbedded().getTopics().size());
  }

  @Test
  public void
      markConsultantForDeletion_Should_throwNotFoundException_When_consultantdoesNotExist() {
    assertThrows(
        NotFoundException.class,
        () -> {
          when(pictureStore.lockActiveConsultant(any()))
              .thenThrow(new NotFoundException("Missing"));

          this.consultantAdminService.markConsultantForDeletion("id", false);
        });
  }

  // Extended coverage — 2026-07-02

  @Test
  void findConsultantById_Should_ThrowNoContent_When_NotFound() {
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1")).thenReturn(Optional.empty());
    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NoContentException.class,
        () -> consultantAdminService.findConsultantById("c-1"));
  }

  @Test
  void findConsultantById_Should_ReturnDTO_When_FoundWithDisplayName() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(consultant));
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());
    when(accountManager.findConsultant("c-1"))
        .thenReturn(Optional.of(Map.of("displayName", "Test User")));

    var result = consultantAdminService.findConsultantById("c-1");

    assertThat(result.getEmbedded().getDisplayName()).isEqualTo("Test User");
    // publicName is the alias of the public display name (#996), no longer null scaffolding.
    assertThat(result.getEmbedded().getPublicName()).isEqualTo("Test User");
  }

  @Test
  void findConsultantById_Should_ReturnDTO_When_FoundWithoutDisplayName() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(consultant));
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());
    when(accountManager.findConsultant("c-1")).thenReturn(Optional.of(Map.of("id", "c-1")));

    var result = consultantAdminService.findConsultantById("c-1");

    assertThat(result.getEmbedded().getDisplayName()).isNull();
  }

  @Test
  void updateConsultant_Should_ReturnDTO_When_Updated() {
    var updated = new Consultant();
    updated.setId("c-1");
    var dto = new de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO();
    when(consultantUpdateService.updateConsultant("c-1", dto)).thenReturn(updated);
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());

    var result = consultantAdminService.updateConsultant("c-1", dto);

    assertThat(result).isNotNull();
  }

  // #996 review — every consultant admin response carries displayName + publicName

  @Test
  void createNewConsultant_Should_populateDisplayAndPublicName() {
    var embedded = new ConsultantDTO().id("c1");
    var response = new ConsultantAdminResponseDTO().embedded(embedded);
    when(this.createConsultantSaga.createNewConsultant(any(CreateConsultantDTO.class)))
        .thenReturn(response);
    when(this.consultantTopicRepository.findTopicIdsByConsultantId("c1")).thenReturn(List.of());
    when(accountManager.findConsultant("c1"))
        .thenReturn(Optional.of(Map.of("displayName", "Anna B.")));

    var result = this.consultantAdminService.createNewConsultant(mock(CreateConsultantDTO.class));

    assertThat(result.getEmbedded().getDisplayName()).isEqualTo("Anna B.");
    assertThat(result.getEmbedded().getPublicName()).isEqualTo("Anna B.");
  }

  @Test
  void updateConsultant_Should_populateDisplayAndPublicName() {
    var updated = new Consultant();
    updated.setId("c-1");
    var dto = new de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO();
    when(consultantUpdateService.updateConsultant("c-1", dto)).thenReturn(updated);
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());
    when(accountManager.findConsultant("c-1"))
        .thenReturn(Optional.of(Map.of("displayName", "Anna B.")));

    var result = consultantAdminService.updateConsultant("c-1", dto);

    assertThat(result.getEmbedded().getDisplayName()).isEqualTo("Anna B.");
    assertThat(result.getEmbedded().getPublicName()).isEqualTo("Anna B.");
  }

  // #994 — personal-info fields and the adminRemarks tenant-level-admin gate

  private Consultant consultantWithPersonalInfo() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setSalutation("counsellor_female");
    consultant.setPosition("Head of counselling centre north");
    consultant.setTitle("Dipl.-Soz.Päd.");
    consultant.setAdminRemarks("Internal note");
    return consultant;
  }

  @Test
  void findConsultantById_Should_includePersonalInfoAndAdminRemarks_When_TenantLevelAdmin() {
    when(authenticatedUser.hasTenantLevelAdminRole()).thenReturn(true);
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(consultantWithPersonalInfo()));
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());
    when(accountManager.findConsultant("c-1")).thenReturn(Optional.empty());

    var result = consultantAdminService.findConsultantById("c-1");

    assertThat(result.getEmbedded().getSalutation()).isEqualTo("counsellor_female");
    assertThat(result.getEmbedded().getPosition()).isEqualTo("Head of counselling centre north");
    assertThat(result.getEmbedded().getTitle()).isEqualTo("Dipl.-Soz.Päd.");
    assertThat(result.getEmbedded().getAdminRemarks()).isEqualTo("Internal note");
  }

  @Test
  void findConsultantById_Should_stripAdminRemarks_When_CallerLacksTenantLevelAdminRole() {
    when(authenticatedUser.hasTenantLevelAdminRole()).thenReturn(false);
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(consultantWithPersonalInfo()));
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());
    when(accountManager.findConsultant("c-1")).thenReturn(Optional.empty());

    var result = consultantAdminService.findConsultantById("c-1");

    assertThat(result.getEmbedded().getAdminRemarks()).isNull();
    assertThat(result.getEmbedded().getSalutation()).isEqualTo("counsellor_female");
  }

  @Test
  void updateConsultant_Should_ignoreAdminRemarks_When_CallerLacksTenantLevelAdminRole() {
    when(authenticatedUser.hasTenantLevelAdminRole()).thenReturn(false);
    var updated = consultantWithPersonalInfo();
    var dto =
        new de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO()
            .adminRemarks("must not be written");
    when(consultantUpdateService.updateConsultant("c-1", dto)).thenReturn(updated);
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());

    var result = consultantAdminService.updateConsultant("c-1", dto);

    assertThat(dto.getAdminRemarks()).isNull();
    assertThat(result.getEmbedded().getAdminRemarks()).isNull();
  }

  @Test
  void updateConsultant_Should_exposeAdminRemarks_When_CallerIsTenantLevelAdmin() {
    when(authenticatedUser.hasTenantLevelAdminRole()).thenReturn(true);
    var updated = consultantWithPersonalInfo();
    var dto =
        new de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO()
            .adminRemarks("Internal note");
    when(consultantUpdateService.updateConsultant("c-1", dto)).thenReturn(updated);
    when(consultantTopicRepository.findTopicIdsByConsultantId("c-1")).thenReturn(List.of());

    var result = consultantAdminService.updateConsultant("c-1", dto);

    assertThat(dto.getAdminRemarks()).isEqualTo("Internal note");
    assertThat(result.getEmbedded().getAdminRemarks()).isEqualTo("Internal note");
  }

  @Test
  void createNewConsultant_Should_stripAdminRemarks_When_CallerLacksTenantLevelAdminRole() {
    when(authenticatedUser.hasTenantLevelAdminRole()).thenReturn(false);
    var embedded = new ConsultantDTO().id("c1");
    var response = new ConsultantAdminResponseDTO().embedded(embedded);
    when(this.createConsultantSaga.createNewConsultant(any(CreateConsultantDTO.class)))
        .thenReturn(response);
    when(this.consultantTopicRepository.findTopicIdsByConsultantId("c1")).thenReturn(List.of());
    var dto = new CreateConsultantDTO().adminRemarks("must not be written");

    var result = this.consultantAdminService.createNewConsultant(dto);

    assertThat(dto.getAdminRemarks()).isNull();
    assertThat(result.getEmbedded().getAdminRemarks()).isNull();
  }

  @Test
  void createNewConsultant_Should_exposeAdminRemarks_When_CallerIsTenantLevelAdmin() {
    when(authenticatedUser.hasTenantLevelAdminRole()).thenReturn(true);
    var embedded = new ConsultantDTO().id("c1");
    var response = new ConsultantAdminResponseDTO().embedded(embedded);
    when(this.createConsultantSaga.createNewConsultant(any(CreateConsultantDTO.class)))
        .thenReturn(response);
    when(this.consultantTopicRepository.findTopicIdsByConsultantId("c1")).thenReturn(List.of());
    var dto = new CreateConsultantDTO().adminRemarks("Internal note");

    var result = this.consultantAdminService.createNewConsultant(dto);

    assertThat(result.getEmbedded().getAdminRemarks()).isEqualTo("Internal note");
  }

  @Test
  @SuppressWarnings("unchecked")
  void markConsultantForDeletion_Should_DeleteSessions_When_ForceIsTrue() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setId(77L);
    session.setTenantId(3L);
    session.setAgencyId(5L);
    var asker = new de.caritas.cob.userservice.api.model.User();
    asker.setUserId("asker-1");
    session.setUser(asker);
    when(pictureStore.lockActiveConsultant("c-1")).thenReturn(consultant);
    when(sessionRepository.findByConsultantAndStatusIn(any(Consultant.class), any(List.class)))
        .thenReturn(List.of(session))
        .thenReturn(List.of());

    consultantAdminService.markConsultantForDeletion("c-1", true);

    var deletionOrder =
        inOrder(
            caseHandoverRequestRepository,
            sessionSupervisorRepository,
            callIdentityErasure,
            sessionRepository,
            lifecycleEventPublisher);
    deletionOrder.verify(caseHandoverRequestRepository).deleteAllBySessionId(session.getId());
    deletionOrder.verify(sessionSupervisorRepository).deleteAllBySessionId(session.getId());
    deletionOrder.verify(callIdentityErasure).eraseSessionCalls(List.of(77L));
    deletionOrder.verify(sessionRepository).delete(session);
    deletionOrder
        .verify(lifecycleEventPublisher)
        .sessionDeleted(
            new de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher
                .DeletedSession(3L, 77L, "asker-1", 5L));
    verify(sessionOwnershipService).clearOwnerFromSessions(any(), any());
    verify(deletionLifecycleService).beginConsultantDeletion(any(), any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void markConsultantForDeletion_Should_KeepTheCaseOfAMembersOnlyChatInsteadOfDeletingIt() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var session = new de.caritas.cob.userservice.api.model.Session();
    when(pictureStore.lockActiveConsultant("c-1")).thenReturn(consultant);
    when(sessionRepository.findByConsultantAndStatusIn(any(Consultant.class), any(List.class)))
        .thenReturn(List.of(session))
        .thenReturn(List.of());
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    when(membersOnlyRevocation.keepCaseOnDeletionOf(session, consultant)).thenReturn(true);

    consultantAdminService.markConsultantForDeletion("c-1", true);

    verify(membersOnlyRevocation).keepCaseOnDeletionOf(session, consultant);
    verify(sessionRepository, org.mockito.Mockito.never()).delete(session);
    verify(lifecycleEventPublisher, org.mockito.Mockito.never()).sessionDeleted(any());
    verify(sessionSupervisorRepository, org.mockito.Mockito.never())
        .deleteAllBySessionId(session.getId());
  }

  @Test
  void
      markConsultantForDeletion_Should_RevokeEveryMembersOnlyParticipation_BeforeTheAccountIsMarked() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    when(pictureStore.lockActiveConsultant("c-1")).thenReturn(consultant);

    consultantAdminService.markConsultantForDeletion("c-1", false);

    var order = inOrder(membersOnlyRevocation, deletionLifecycleService);
    order.verify(membersOnlyRevocation).revokeAllAccessOf(consultant);
    order.verify(deletionLifecycleService).beginConsultantDeletion(any(), any());
  }

  @Test
  void markConsultantForDeletion_Should_LeaveAScheduledDeletionLogEntry() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setTenantId(5L);
    when(pictureStore.lockActiveConsultant("c-1")).thenReturn(consultant);

    consultantAdminService.markConsultantForDeletion("c-1", false);

    var order = inOrder(consultantRepository, deletionAuditService);
    order.verify(consultantRepository).save(consultant);
    order
        .verify(deletionAuditService)
        .recordAsCurrentActor(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType.CONSULTANT,
            "c-1",
            5L,
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome.SCHEDULED);
  }

  @Test
  void pauseConsultantDeletion_Should_ThrowNotFound_When_ConsultantNotFound() {
    when(consultantRepository.findById("c-1")).thenReturn(Optional.empty());
    assertThrows(
        NotFoundException.class,
        () -> consultantAdminService.pauseConsultantDeletion("c-1", "reason", 3, "admin"));
  }

  @Test
  void pauseConsultantDeletion_Should_ThrowNotFound_When_ConsultantNotMarkedForDeletion() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setDeleteDate(null);
    when(consultantRepository.findById("c-1")).thenReturn(Optional.of(consultant));
    assertThrows(
        NotFoundException.class,
        () -> consultantAdminService.pauseConsultantDeletion("c-1", "reason", 3, "admin"));
  }

  @Test
  void pauseConsultantDeletion_Should_Pause_When_ValidConsultantMarkedForDeletion() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setDeleteDate(java.time.LocalDateTime.now());
    when(consultantRepository.findById("c-1")).thenReturn(Optional.of(consultant));

    consultantAdminService.pauseConsultantDeletion("c-1", "reason", 3, "admin");

    verify(deletionLifecycleService).pauseConsultantDeletion(consultant, "reason", 3, "admin");
    verify(consultantRepository).save(consultant);
  }

  @Test
  public void
      markConsultantForDeletion_Should_executePreDeletionStepsAndMarkConsultantAsDeleted_When_consultantExists() {
    Consultant consultant = mock(Consultant.class);
    when(pictureStore.lockActiveConsultant(any())).thenReturn(consultant);

    this.consultantAdminService.markConsultantForDeletion("id", false);

    var deletedAt = org.mockito.ArgumentCaptor.forClass(java.time.LocalDateTime.class);
    verify(this.consultantPreDeletionService, times(1))
        .performPreDeletionSteps(eq(consultant), eq(false), deletedAt.capture());
    // The relations this deletion removes carry the counsellor's own delete date.
    verify(consultant).setDeleteDate(deletedAt.getValue());
    verify(this.deletionLifecycleService, times(1)).beginConsultantDeletion(any(), any());
    verify(pictureStore).removeForConsultantDeletion("id");
    verify(consultant, times(1)).setStatus(ConsultantStatus.IN_DELETION);
    verify(this.consultantRepository, times(1)).save(consultant);
  }

  @Test
  void markConsultantForDeletion_Should_leavePrivateRoomsBeforeTheIdentityIsDeactivated() {
    Consultant consultant = mock(Consultant.class);
    when(pictureStore.lockActiveConsultant(any())).thenReturn(consultant);

    this.consultantAdminService.markConsultantForDeletion("id", false);

    var order = inOrder(consultantPreDeletionService, membersOnlyRevocation);
    order
        .verify(consultantPreDeletionService)
        .performPreDeletionSteps(eq(consultant), any(), any());
    order.verify(membersOnlyRevocation).revokeAllAccessOf(consultant);
    order.verify(consultantPreDeletionService).deactivateIdentity(consultant);
  }

  @Test
  void markConsultantForDeletion_Should_notDeactivateTheIdentity_When_aPrivateRoomCannotBeLeft() {
    Consultant consultant = mock(Consultant.class);
    when(pictureStore.lockActiveConsultant(any())).thenReturn(consultant);
    org.mockito.Mockito.doThrow(new IllegalStateException("502"))
        .when(membersOnlyRevocation)
        .revokeAllAccessOf(consultant);

    assertThrows(
        IllegalStateException.class,
        () -> this.consultantAdminService.markConsultantForDeletion("id", false));

    // Keycloak cannot be rolled back with the transaction: it is only changed once nothing can
    // fail.
    verify(consultantPreDeletionService, never()).deactivateIdentity(any());
  }

  // cancelConsultantDeletion (OBP 2.1 #123)

  private Consultant consultantInDeletion() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setDeleteDate(java.time.LocalDateTime.of(2026, 10, 1, 12, 0));
    consultant.setStatus(ConsultantStatus.IN_DELETION);
    return consultant;
  }

  @Test
  void cancelConsultantDeletion_Should_ThrowNotFound_When_ConsultantNotFound() {
    when(consultantRepository.findPictureOwnerForUpdate("c-1")).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class, () -> consultantAdminService.cancelConsultantDeletion("c-1"));

    verify(consultantPreDeletionService, never()).activateIdentity(any());
  }

  @Test
  void cancelConsultantDeletion_Should_RestoreRelationsStatusAndLogin_InThisOrder() {
    var consultant = consultantInDeletion();
    var deletedAt = consultant.getDeleteDate();
    when(consultantRepository.findPictureOwnerForUpdate("c-1")).thenReturn(Optional.of(consultant));

    consultantAdminService.cancelConsultantDeletion("c-1");

    assertThat(consultant.getStatus()).isEqualTo(ConsultantStatus.CREATED);
    var order =
        inOrder(consultantPreDeletionService, deletionLifecycleService, consultantRepository);
    // Eligibility is decided first, so a refused cancel changes nothing.
    order.verify(deletionLifecycleService).cancelConsultantDeletion(consultant);
    order.verify(consultantPreDeletionService).restoreAgencyRelations(consultant, deletedAt);
    order.verify(consultantRepository).save(consultant);
    // Keycloak is not rolled back with the transaction, so the login comes back last.
    order.verify(consultantPreDeletionService).activateIdentity(consultant);
  }

  @Test
  void cancelConsultantDeletion_Should_LeaveACancelledDeletionLogEntry() {
    var consultant = consultantInDeletion();
    consultant.setTenantId(5L);
    when(consultantRepository.findPictureOwnerForUpdate("c-1")).thenReturn(Optional.of(consultant));

    consultantAdminService.cancelConsultantDeletion("c-1");

    verify(deletionAuditService)
        .recordAsCurrentActor(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType.CONSULTANT,
            "c-1",
            5L,
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome.CANCELLED);
  }

  @Test
  void cancelConsultantDeletion_Should_NotEnableTheLogin_When_DeletionCannotBeCancelled() {
    var consultant = consultantInDeletion();
    when(consultantRepository.findPictureOwnerForUpdate("c-1")).thenReturn(Optional.of(consultant));
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ConflictException("past"))
        .when(deletionLifecycleService)
        .cancelConsultantDeletion(consultant);

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () -> consultantAdminService.cancelConsultantDeletion("c-1"));

    verify(consultantPreDeletionService, never()).activateIdentity(any());
    verify(consultantRepository, never()).save(any());
    verify(deletionAuditService, never()).recordAsCurrentActor(any(), any(), any(), any());
  }

  // ORISO-Frontend#2974: the account goes at once, with a decision for every circle

  @Test
  void deleteConsultantNow_Should_settleTheCircles_BeforeTheAccountIsMarkedAndTheLoginGoes() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var archivedUntil = java.time.LocalDateTime.of(2027, 1, 5, 12, 0);
    var plan =
        new StaffCircleService.Plan(
            consultant, java.util.Map.of(7L, "c-2"), List.of(8L), archivedUntil);
    var deletedCircle = mock(de.caritas.cob.userservice.api.model.Chat.class);
    var rule =
        de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule.TAKEOVER_PROPOSED;
    when(staffCircleService.prepare("c-1", rule, List.of())).thenReturn(plan);
    var outcome = new StaffCircleService.Outcome(List.of(deletedCircle), List.of());
    when(staffCircleService.carryOut(plan)).thenReturn(outcome);
    when(authenticatedUser.getUserId()).thenReturn("admin-1");

    assertThat(consultantAdminService.deleteConsultantNow("c-1", false, rule, List.of()))
        .isSameAs(outcome);

    var order =
        inOrder(
            groupsAtOtherCentres,
            staffCircleService,
            consultantPreDeletionService,
            deletionLifecycleService,
            consultantRepository);
    order.verify(groupsAtOtherCentres).decide("c-1", false);
    order.verify(staffCircleService).prepare("c-1", rule, List.of());
    // The open cases are checked before anything happens in Matrix.
    order.verify(consultantPreDeletionService).performPreDeletionSteps(any(), any(), any());
    order.verify(staffCircleService).carryOut(plan);
    order
        .verify(deletionLifecycleService)
        .beginImmediateConsultantDeletion(consultant, "admin-1", archivedUntil);
    order.verify(consultantRepository).save(consultant);
    order.verify(consultantPreDeletionService).deactivateIdentity(consultant);
    verify(deletionLifecycleService, org.mockito.Mockito.never())
        .beginConsultantDeletion(any(), any());
  }

  @Test
  void markConsultantForDeletionWithoutDecision_Should_changeNothing_When_ATakeoverIsRequired() {
    when(staffCircleService.lockForDeletionWithoutDecision("c-1"))
        .thenThrow(new IllegalStateException("takeover required"));

    assertThrows(
        IllegalStateException.class,
        () -> consultantAdminService.markConsultantForDeletionWithoutDecision("c-1", true));

    org.mockito.Mockito.verifyNoInteractions(
        consultantPreDeletionService, deletionLifecycleService, consultantRepository);
  }

  @Test
  void markConsultantForDeletionWithoutDecision_Should_LeaveTheTimeToCancel() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    when(staffCircleService.lockForDeletionWithoutDecision("c-1")).thenReturn(consultant);
    when(authenticatedUser.getUserId()).thenReturn("admin-1");

    consultantAdminService.markConsultantForDeletionWithoutDecision("c-1", false);

    verify(deletionLifecycleService).beginConsultantDeletion(consultant, "admin-1");
  }

  /**
   * ORISO-Frontend#3066: a counsellor's groups at another Träger's centre survive the deletion of
   * the Träger or centre, whatever the setting says about one account's deletion. The question goes
   * to another service, so it is asked before the row is locked.
   */
  @Test
  void markConsultantForDeletion_Should_askAboutTheGroupsElsewhere_BeforeTheRowIsLocked() {
    var decision = new Decision(true, Set.of(4L));
    var session = givenACaseWithSupervisionRooms();
    when(groupsAtOtherCentres.decide("c-1", true)).thenReturn(decision);
    when(groupsAtOtherCentres.keepsTechnicalSession(any(), any(), any())).thenReturn(true);

    consultantAdminService.markConsultantForDeletion("c-1", true);

    var saved = org.mockito.ArgumentCaptor.forClass(Consultant.class);
    var order = inOrder(groupsAtOtherCentres, pictureStore, consultantRepository);
    order.verify(groupsAtOtherCentres).decide("c-1", true);
    order.verify(pictureStore).lockActiveConsultant("c-1");
    order.verify(groupsAtOtherCentres).keepsTechnicalSession(eq(session), any(), same(decision));
    order.verify(consultantRepository).save(saved.capture());
    order.verifyNoMoreInteractions();
    assertThat(saved.getValue().getHandOverGroupsElsewhere()).isTrue();
    verify(sessionRepository, never()).delete(session);
  }

  @Test
  void markConsultantForDeletionWithoutDecision_Should_recordThatTheAccountGoesOnItsOwn() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    when(staffCircleService.lockForDeletionWithoutDecision("c-1")).thenReturn(consultant);

    consultantAdminService.markConsultantForDeletionWithoutDecision("c-1", false);

    var order = inOrder(groupsAtOtherCentres, staffCircleService);
    order.verify(groupsAtOtherCentres).decide("c-1", false);
    order.verify(staffCircleService).lockForDeletionWithoutDecision("c-1");
    assertThat(consultant.getHandOverGroupsElsewhere()).isFalse();
  }

  /** The purge cannot be undone: it is only written down here and runs once this has committed. */
  @Test
  void markConsultantForDeletion_Should_leaveThePurgeOfTheCasesRoomsUntilTheCommit() {
    givenACaseWithSupervisionRooms("!side:matrix", "!side:matrix", "!client:matrix", null);

    consultantAdminService.markConsultantForDeletion("c-1", true);

    var order = inOrder(roomCleanupService, consultantPreDeletionService);
    order.verify(roomCleanupService).purgeAfterCommit(77L, "!client:matrix");
    order.verify(roomCleanupService).purgeAfterCommit(77L, "!side:matrix");
    order.verify(consultantPreDeletionService).deactivateIdentity(any());
    verifyNoMoreInteractions(roomCleanupService);
  }

  /** The room of a group chat goes with that chat, not with its technical session. */
  @Test
  void markConsultantForDeletion_Should_notPurgeTheRoomOfAGroupChatWithItsTechnicalSession() {
    givenACaseWithSupervisionRooms().getUser().setUserId("group-chat-system-5");

    consultantAdminService.markConsultantForDeletion("c-1", true);

    org.mockito.Mockito.verifyNoInteractions(roomCleanupService);
  }

  private de.caritas.cob.userservice.api.model.Session givenACaseWithSupervisionRooms(
      String... rooms) {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setId(77L);
    session.setMatrixRoomId("!client:matrix");
    session.setUser(new de.caritas.cob.userservice.api.model.User());
    when(pictureStore.lockActiveConsultant("c-1")).thenReturn(consultant);
    when(sessionRepository.findByConsultantAndStatusIn(any(Consultant.class), any()))
        .thenReturn(List.of(session));
    when(sessionSupervisorRepository.findBySessionIdIn(List.of(77L)))
        .thenReturn(
            java.util.Arrays.stream(rooms)
                .map(
                    room -> {
                      var row = new de.caritas.cob.userservice.api.model.SessionSupervisor();
                      row.setMatrixRoomId(room);
                      row.setSession(session);
                      return row;
                    })
                .toList());
    return session;
  }
}
