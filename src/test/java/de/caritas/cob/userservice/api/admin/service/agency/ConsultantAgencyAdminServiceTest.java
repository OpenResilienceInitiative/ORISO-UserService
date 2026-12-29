package de.caritas.cob.userservice.api.admin.service.agency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRevocations;
import de.caritas.cob.userservice.api.service.session.ConsultantLeftAgencyEvent;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConsultantAgencyAdminServiceTest {

  @InjectMocks private ConsultantAgencyAdminService consultantAgencyAdminService;

  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private SessionRepository sessionRepository;
  @Mock private RemoveConsultantFromSessionRoomsService removeFromSessionRoomsService;
  @Mock private AgencyService agencyService;
  @Mock private AgencyAdminService agencyAdminService;
  @Mock private ConsultantAgencyDeletionValidationService agencyDeletionValidationService;
  @Mock private ApplicationEventPublisher eventPublisher;
  @Mock private AgencyEnquiryRevocations enquiryRevocations;

  @Mock
  private de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository
      consultantTopicRepository;

  // findConsultantAgencies

  @Test
  void findConsultantAgencies_Should_ThrowBadRequest_When_ConsultantNotFound() {
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1")).thenReturn(Optional.empty());

    assertThrows(
        BadRequestException.class,
        () -> consultantAgencyAdminService.findConsultantAgencies("c-1"));
  }

  @Test
  void findConsultantAgencies_Should_ReturnResponseDTO_When_ConsultantFound() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(consultant));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("c-1"))
        .thenReturn(List.of());
    when(agencyAdminService.retrieveAllAgencies()).thenReturn(List.of());

    var result = consultantAgencyAdminService.findConsultantAgencies("c-1");

    assertThat(result).isNotNull();
    assertThat(result.getEmbedded()).isEmpty();
  }

  // appendAgenciesForConsultants

  @Test
  void appendAgenciesForConsultants_Should_SetEmptyAgencies_When_NoAgenciesExist() {
    var dto = new ConsultantDTO();
    dto.setId("c-1");
    when(consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(Set.of("c-1")))
        .thenReturn(List.of());
    when(agencyAdminService.retrieveAllAgencies()).thenReturn(List.of());

    consultantAgencyAdminService.appendAgenciesForConsultants(Set.of(dto));

    assertThat(dto.getAgencies()).isEmpty();
  }

  // markAllAssignedConsultantsAsTeamConsultant

  @Test
  void newTeamCaseReportsOnlyAssignedConsultantsIncludingAlreadyMarkedOnes() {
    var consultant = new Consultant();
    consultant.setId("assigned");
    var assignment = new ConsultantAgency();
    assignment.setConsultant(consultant);
    when(consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(10L))
        .thenReturn(List.of(assignment));

    assertThat(consultantAgencyAdminService.markForNewTeamCase(10L, "other")).isFalse();
    assertThat(consultant.isTeamConsultant()).isTrue();
    assertThat(consultantAgencyAdminService.markForNewTeamCase(10L, "assigned")).isTrue();
    verify(consultantRepository).save(consultant);
  }

  @Test
  void failedMarkingSaveDoesNotRollBackTheAppointment() {
    var dataSource = new DriverManagerDataSource("jdbc:h2:mem:team-marking");
    var manager = new DataSourceTransactionManager(dataSource);
    var transaction = new TransactionTemplate(manager);
    var advice = new TransactionInterceptor();
    advice.setTransactionManager(manager);
    advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
    var factory = new ProxyFactory(consultantAgencyAdminService);
    factory.addAdvice(advice);
    var service = (ConsultantAgencyAdminService) factory.getProxy();
    var consultant = new Consultant();
    consultant.setId("c-1");
    var assignment = new ConsultantAgency();
    assignment.setConsultant(consultant);
    when(consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(10L))
        .thenReturn(List.of(assignment));
    when(consultantRepository.save(consultant))
        .thenAnswer(
            invocation ->
                transaction.execute(
                    save -> {
                      throw new IllegalStateException("save failed");
                    }));

    transaction.executeWithoutResult(
        appointment -> {
          assertThrows(IllegalStateException.class, () -> service.markForNewTeamCase(10L, "c-1"));
          assertThat(appointment.isRollbackOnly()).isFalse();
        });
    verify(consultantRepository).save(consultant);
  }

  @Test
  void markAllAssignedConsultantsAsTeamConsultant_Should_MarkNonTeamConsultants() {
    var consultant = new Consultant();
    consultant.setTeamConsultant(false);
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    when(consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(10L))
        .thenReturn(List.of(relation));

    consultantAgencyAdminService.markAllAssignedConsultantsAsTeamConsultant(10L);

    assertThat(consultant.isTeamConsultant()).isTrue();
    verify(consultantRepository).save(consultant);
  }

  @Test
  void markAllAssignedConsultantsAsTeamConsultant_Should_SkipAlreadyTeamConsultants() {
    var consultant = new Consultant();
    consultant.setTeamConsultant(true);
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    when(consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(10L))
        .thenReturn(List.of(relation));

    consultantAgencyAdminService.markAllAssignedConsultantsAsTeamConsultant(10L);

    verify(consultantRepository, never()).save(any());
  }

  // endTeamCounsellingForNewCases

  @Test
  void endTeamCounsellingForNewCases_Should_CountOpenAndArchivedTeamCases() {
    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    // an archived team case can be reactivated and still needs its colleagues' team access
    verify(sessionRepository)
        .existsTeamCase(
            10L,
            List.of(
                SessionStatus.INITIAL,
                SessionStatus.NEW,
                SessionStatus.IN_PROGRESS,
                SessionStatus.IN_ARCHIVE));
  }

  @Test
  void endTeamCounsellingForNewCases_Should_LeaveRunningTeamCasesAndTeamFlagsAlone() {
    // The cases themselves are checked on persisted rows in ConsultantAgencyAdminUserServiceIT;
    // this test covers the early return.
    when(sessionRepository.existsTeamCase(any(), any())).thenReturn(true);

    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    verify(sessionRepository, never()).save(any());
    verifyNoInteractions(removeFromSessionRoomsService);
    verify(consultantRepository, never())
        .findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(any());
  }

  @Test
  void endTeamCounsellingForNewCases_Should_RemoveTeamFlag_When_NoOtherTeamAgency() {
    var consultantAgency = new ConsultantAgency();
    consultantAgency.setAgencyId(10L);

    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setTeamConsultant(true);
    // Deliberately NOT populating consultant.consultantAgencies here: production code must no
    // longer touch that lazy collection (it reproduces LazyInitializationException outside an
    // open Hibernate session — see #1069). noOtherTeamAccess() must instead go through
    // consultantAgencyRepository, which is what this test stubs below.

    when(sessionRepository.existsTeamCase(any(), any())).thenReturn(false);
    when(consultantRepository.findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(List.of(10L)))
        .thenReturn(List.of(consultant));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("c-1"))
        .thenReturn(List.of(consultantAgency));
    // The only agency is 10L (the one being removed), so no other team agency remains.
    // noOtherTeamAccess filters out agencyId == 10L, leaving nothing — noneMatch returns true.
    // agencyService.getAgency is never called because the stream filters it out.

    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    assertThat(consultant.isTeamConsultant()).isFalse();
    verify(consultantRepository).save(consultant);
  }

  @Test
  void endTeamCounsellingForNewCases_Should_KeepTeamFlag_When_ConsultantHasOtherTeamAgency() {
    var convertedAgencyRelation = new ConsultantAgency();
    convertedAgencyRelation.setAgencyId(10L);
    var otherAgencyRelation = new ConsultantAgency();
    otherAgencyRelation.setAgencyId(20L);

    var otherTeamAgency = new AgencyDTO();
    otherTeamAgency.setId(20L);
    otherTeamAgency.setTeamAgency(true);

    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setTeamConsultant(true);

    when(sessionRepository.existsTeamCase(any(), any())).thenReturn(false);
    when(consultantRepository.findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(List.of(10L)))
        .thenReturn(List.of(consultant));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("c-1"))
        .thenReturn(List.of(convertedAgencyRelation, otherAgencyRelation));
    when(agencyService.getAgency(20L)).thenReturn(otherTeamAgency);

    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    assertThat(consultant.isTeamConsultant()).isTrue();
    verify(consultantRepository, never()).save(consultant);
  }

  /**
   * FE#2494 *4 (Codex): a counsellor of centre A (switched earlier, team case still open) and
   * centre B keeps the identifier when B switches, although A is no team agency any more.
   */
  @Test
  void endTeamCounsellingForNewCases_Should_KeepTeamFlag_When_AnotherCentreStillHasATeamCase() {
    var switchedRelation = new ConsultantAgency();
    switchedRelation.setAgencyId(10L);
    var earlierSwitchedRelation = new ConsultantAgency();
    earlierSwitchedRelation.setAgencyId(20L);
    var earlierSwitched = new AgencyDTO();
    earlierSwitched.setId(20L);
    earlierSwitched.setTeamAgency(false);
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setTeamConsultant(true);

    when(sessionRepository.existsTeamCase(org.mockito.ArgumentMatchers.eq(10L), any()))
        .thenReturn(false);
    when(sessionRepository.existsTeamCase(org.mockito.ArgumentMatchers.eq(20L), any()))
        .thenReturn(true);
    when(consultantRepository.findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(List.of(10L)))
        .thenReturn(List.of(consultant));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("c-1"))
        .thenReturn(List.of(switchedRelation, earlierSwitchedRelation));
    when(agencyService.getAgency(20L)).thenReturn(earlierSwitched);

    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    assertThat(consultant.isTeamConsultant()).isTrue();
    verify(consultantRepository, never()).save(consultant);
  }

  /** CodeRabbit: another default centre without a team case does not keep the identifier. */
  @Test
  void endTeamCounsellingForNewCases_Should_RemoveTeamFlag_When_OtherCentreHasNoTeamCase() {
    var switchedRelation = new ConsultantAgency();
    switchedRelation.setAgencyId(10L);
    var otherRelation = new ConsultantAgency();
    otherRelation.setAgencyId(20L);
    var other = new AgencyDTO();
    other.setId(20L);
    other.setTeamAgency(false);
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setTeamConsultant(true);

    when(sessionRepository.existsTeamCase(any(), any())).thenReturn(false);
    when(consultantRepository.findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(List.of(10L)))
        .thenReturn(List.of(consultant));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("c-1"))
        .thenReturn(List.of(switchedRelation, otherRelation));
    when(agencyService.getAgency(20L)).thenReturn(other);

    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    assertThat(consultant.isTeamConsultant()).isFalse();
    verify(consultantRepository).save(consultant);
  }

  /** CodeRabbit: each other centre is resolved once per type change, not once per counsellor. */
  @Test
  void endTeamCounsellingForNewCases_Should_ResolveEachOtherCentreOnce() {
    var switchedRelation = new ConsultantAgency();
    switchedRelation.setAgencyId(10L);
    var otherRelation = new ConsultantAgency();
    otherRelation.setAgencyId(20L);
    var other = new AgencyDTO();
    other.setId(20L);
    other.setTeamAgency(false);
    var first = new Consultant();
    first.setId("c-1");
    first.setTeamConsultant(true);
    var second = new Consultant();
    second.setId("c-2");
    second.setTeamConsultant(true);

    when(sessionRepository.existsTeamCase(any(), any())).thenReturn(false);
    when(consultantRepository.findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(List.of(10L)))
        .thenReturn(List.of(first, second));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(any()))
        .thenReturn(List.of(switchedRelation, otherRelation));
    when(agencyService.getAgency(20L)).thenReturn(other);

    consultantAgencyAdminService.endTeamCounsellingForNewCases(10L);

    assertThat(first.isTeamConsultant()).isFalse();
    assertThat(second.isTeamConsultant()).isFalse();
    verify(consultantRepository).save(first);
    verify(consultantRepository).save(second);
    verify(agencyService, org.mockito.Mockito.times(1)).getAgency(20L);
    verify(sessionRepository, org.mockito.Mockito.times(1))
        .existsTeamCase(org.mockito.ArgumentMatchers.eq(20L), any());
  }

  // markConsultantAgencyForDeletion

  @Test
  void markConsultantAgencyForDeletion_Should_ThrowException_When_RelationNotFound() {
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 10L))
        .thenReturn(List.of());

    assertThrows(
        CustomValidationHttpStatusException.class,
        () -> consultantAgencyAdminService.markConsultantAgencyForDeletion("c-1", 10L));
  }

  @Test
  void markConsultantAgencyForDeletion_Should_MarkAsDeleted_When_RelationFound() {
    var relation = new ConsultantAgency();
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 10L))
        .thenReturn(List.of(relation));

    consultantAgencyAdminService.markConsultantAgencyForDeletion("c-1", 10L);

    verify(agencyDeletionValidationService).validateAndMarkForDeletion(relation);
    verify(consultantAgencyRepository).save(relation);
    assertThat(relation.getDeleteDate()).isNotNull();
  }

  // markConsultantAgenciesForDeletion

  @Test
  void markConsultantAgenciesForDeletion_Should_MarkAllRelationsAsDeleted() {
    var relation1 = new ConsultantAgency();
    var relation2 = new ConsultantAgency();
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 10L))
        .thenReturn(List.of(relation1));
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 20L))
        .thenReturn(List.of(relation2));

    consultantAgencyAdminService.markConsultantAgenciesForDeletion("c-1", List.of(10L, 20L));

    verify(consultantAgencyRepository, org.mockito.Mockito.times(2))
        .save(any(ConsultantAgency.class));
    assertThat(relation1.getDeleteDate()).isNotNull();
    assertThat(relation2.getDeleteDate()).isNotNull();
  }

  /**
   * US#1060, the symmetric half: because a counsellor is joined into the agency's open enquiry
   * rooms when they are assigned, detaching them has to take that membership back — otherwise they
   * keep receiving the agency's open initial requests through Matrix {@code /sync} long after the
   * relation was deleted. Announced only once the deletion is persisted.
   */
  @Test
  void markConsultantAgencyForDeletion_Should_publishTheLeftAgencyEvent_afterMarkingItDeleted() {
    var relation = detachableRelation("c-1", 10L);
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 10L))
        .thenReturn(List.of(relation));

    consultantAgencyAdminService.markConsultantAgencyForDeletion("c-1", 10L);

    var inOrder =
        inOrder(
            consultantRepository, consultantAgencyRepository, enquiryRevocations, eventPublisher);
    inOrder.verify(consultantRepository).lockConsultant("c-1");
    inOrder.verify(consultantAgencyRepository).save(relation);
    inOrder.verify(enquiryRevocations).stage(relation);
    inOrder.verify(eventPublisher).publishEvent(new ConsultantLeftAgencyEvent("c-1", 10L));
  }

  /**
   * A refused detach (last counsellor of an active agency) leaves the relation intact, so revoking
   * the counsellor's room membership would lock them out of enquiries they still own.
   */
  @Test
  void markConsultantAgencyForDeletion_Should_notPublish_When_theDeletionIsRejected() {
    var relation = detachableRelation("c-1", 10L);
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 10L))
        .thenReturn(List.of(relation));
    org.mockito.Mockito.doThrow(
            new CustomValidationHttpStatusException(
                de.caritas.cob.userservice.api.exception.httpresponses.customheader
                    .HttpStatusExceptionReason
                    .CONSULTANT_IS_THE_LAST_OF_AGENCY_AND_AGENCY_IS_STILL_ACTIVE))
        .when(agencyDeletionValidationService)
        .validateAndMarkForDeletion(relation);

    assertThrows(
        CustomValidationHttpStatusException.class,
        () -> consultantAgencyAdminService.markConsultantAgencyForDeletion("c-1", 10L));

    verifyNoInteractions(enquiryRevocations, eventPublisher);
  }

  @Test
  void markConsultantAgenciesForDeletion_Should_publishOneEventPerAgency() {
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 10L))
        .thenReturn(List.of(detachableRelation("c-1", 10L)));
    when(consultantAgencyRepository.findByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-1", 20L))
        .thenReturn(List.of(detachableRelation("c-1", 20L)));

    consultantAgencyAdminService.markConsultantAgenciesForDeletion("c-1", List.of(10L, 20L));

    verify(eventPublisher).publishEvent(new ConsultantLeftAgencyEvent("c-1", 10L));
    verify(eventPublisher).publishEvent(new ConsultantLeftAgencyEvent("c-1", 20L));
  }

  private ConsultantAgency detachableRelation(String consultantId, Long agencyId) {
    var consultant = new Consultant();
    consultant.setId(consultantId);
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    relation.setAgencyId(agencyId);
    return relation;
  }

  // findConsultantsForAgency

  @Test
  void findConsultantsForAgency_Should_ReturnResponseDTO_With_AllConsultants() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    when(consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNull(10L))
        .thenReturn(List.of(relation));

    var result = consultantAgencyAdminService.findConsultantsForAgency(10L);

    assertThat(result).isNotNull();
    assertThat(result.getEmbedded()).hasSize(1);
  }
}
