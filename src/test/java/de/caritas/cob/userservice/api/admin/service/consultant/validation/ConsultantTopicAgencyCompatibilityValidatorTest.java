package de.caritas.cob.userservice.api.admin.service.consultant.validation;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAgencyTopicsDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ConsultantTopicAgencyCompatibilityValidatorTest {

  @InjectMocks private ConsultantTopicAgencyCompatibilityValidator validator;

  @Mock private AgencyService agencyService;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private ConsultantTopicRepository consultantTopicRepository;

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_AllowsTopicsCoveredAcrossActiveAgencies() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(20L, 1L, false, List.of(7L))));

    assertDoesNotThrow(
        () ->
            validator.validateGrantTopicsAgainstSelectedAgencies(
                List.of(3L, 7L), List.of(10L, 20L), 1L));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_ReturnsTopicsPerSelectedCentre() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(
                agency(10L, 1L, false, List.of(3L, 7L)), agency(20L, 1L, false, List.of(7L, 9L))));

    var topicsByAgency =
        validator.validateGrantTopicsAgainstSelectedAgencies(
            List.of(3L, 7L), List.of(10L, 20L), 1L);

    org.assertj.core.api.Assertions.assertThat(topicsByAgency)
        .isEqualTo(java.util.Map.of(10L, java.util.Set.of(3L, 7L), 20L, java.util.Set.of(7L)));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_AllowsTopicsCoveredByOfflineAgency() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(20L, 1L, true, List.of(7L))));

    assertDoesNotThrow(
        () ->
            validator.validateGrantTopicsAgainstSelectedAgencies(
                List.of(7L), List.of(10L, 20L), 1L));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_RejectsAgencyFromDifferentTenant() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L)))
        .thenReturn(List.of(agency(10L, 2L, false, List.of(3L))));

    var exception =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                validator.validateGrantTopicsAgainstSelectedAgencies(
                    List.of(3L), List.of(10L), 1L));

    assertTrue(exception.getMessage().contains("tenant 1"));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_RejectsAnAgencyThatDoesNotExistAsUnknown() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L))).thenReturn(List.of());

    assertThrows(
        UnknownAgencyException.class,
        () -> validator.validateGrantTopicsAgainstSelectedAgencies(List.of(), List.of(10L), 1L));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_RejectsForeignAgencyWithoutTopics() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L)))
        .thenReturn(List.of(agency(10L, 2L, false, List.of())));

    var exception =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                validator.validateGrantTopicsAgainstSelectedAgencies(List.of(), List.of(10L), 1L));

    assertTrue(exception.getMessage().contains("tenant 1"));
  }

  @Test
  void validateCurrentTopicsAgainstSelectedAgencies_UsesPersistedConsultantTopics() {
    when(consultantRepository.findByIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(Optional.of(consultant("consultant-id", 1L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of(3L, 7L));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(20L, 1L, false, List.of(7L))));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstSelectedAgencies(
                "consultant-id", List.of(10L, 20L)));
  }

  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_AllowsTopicsCoveredByCombinedGrant() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of());
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of(3L, 7L));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(20L, 1L, false, List.of(7L))));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(10L, 20L), 1L));
  }

  /** ORISO-UserService#1420: already in Träger 1, the new centre belongs to Träger 2. */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_RejectsSecondTraegerForCounsellorWithoutTraeger() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(99L, 2L, false, List.of())));

    var exception =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                    "consultant-id", List.of(99L), null));

    assertTrue(exception.getMessage().contains("more than one Träger"));
    assertTrue(exception.getMessage().contains("[1, 2]"));
  }

  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_AllowsSameTraegerForCounsellorWithoutTraeger() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(20L, 1L, false, List.of())));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(20L), null));
  }

  /** Data from before #1420: already in Träger 1 and 2, a further centre of Träger 1 is fine. */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_AllowsHeldTraegerForExistingTwoTraegerCounsellor() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(99L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L, 20L)))
        .thenReturn(
            List.of(
                agency(10L, 1L, false, List.of()),
                agency(99L, 2L, false, List.of()),
                agency(20L, 1L, false, List.of())));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(20L), null));
  }

  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_RejectsNewTraegerForExistingTwoTraegerCounsellor() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(99L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L, 30L)))
        .thenReturn(
            List.of(
                agency(10L, 1L, false, List.of()),
                agency(99L, 2L, false, List.of()),
                agency(30L, 3L, false, List.of())));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(30L), null));
  }

  /**
   * Data from before #1420, admin PUT that swaps 99 for 98 (both Träger 2): 99 is marked deleted
   * before 98 is checked, so only the centres held before the request still show Träger 2.
   */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_AllowsSwapInsideHeldTraegerForExistingTwoTraegerCounsellor() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 98L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(98L, 2L, false, List.of())));
    when(agencyService.getAgencyWithoutCaching(99L)).thenReturn(agency(99L, 2L, false, List.of()));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(10L, 98L), null, List.of(10L, 99L)));
  }

  /**
   * A relation to a centre that no longer exists must not hide the Träger of the other centres held
   * before the request: AgencyService answers a batch with one unknown id with 404.
   */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_ReadsCentresHeldBeforeTheRequestOneByOne() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 98L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(98L, 2L, false, List.of())));
    when(agencyService.getAgencyWithoutCaching(99L)).thenReturn(agency(99L, 2L, false, List.of()));
    when(agencyService.getAgencyWithoutCaching(77L)).thenReturn(null);

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(10L, 98L), null, List.of(10L, 99L, 77L)));
  }

  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_RejectsNewTraegerEvenWithCentresHeldBeforeTheRequest() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 30L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(30L, 3L, false, List.of())));
    when(agencyService.getAgencyWithoutCaching(99L)).thenReturn(agency(99L, 2L, false, List.of()));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(10L, 30L), null, List.of(10L, 99L)));
  }

  /** Repeating the centres a counsellor from before #1420 holds adds no Träger. */
  @Test
  void
      validateCurrentTopicsAgainstSelectedAgencies_AllowsHeldCentresOfExistingTwoTraegerCounsellor() {
    when(consultantRepository.findByIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(Optional.of(consultant("consultant-id", null)));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(99L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(99L, 2L, false, List.of())));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstSelectedAgencies(
                "consultant-id", List.of(10L, 99L)));
  }

  @Test
  void
      validateGrantTopicsAgainstSelectedAgencies_RejectsSelectionSpanningTwoTraegerWithoutConsultantTraeger() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of()), agency(99L, 2L, false, List.of())));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            validator.validateGrantTopicsAgainstSelectedAgencies(
                List.of(), List.of(10L, 99L), null));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_AllowsAgenciesWithoutTenantInSingleTenantMode() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(agency(10L, null, false, List.of(3L)), agency(20L, null, false, List.of(7L))));

    assertDoesNotThrow(
        () ->
            validator.validateGrantTopicsAgainstSelectedAgencies(
                List.of(3L, 7L), List.of(10L, 20L), null));
  }

  /**
   * A topic edit does not change which Träger the counsellor is in, so a counsellor who already
   * sits in two Träger (data from before #1420) can still have their topics edited.
   */
  @Test
  void validateTopicUpdateAgainstAssignedAgencies_DoesNotRefuseExistingTwoTraegerCounsellor() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(99L)));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(99L, 2L, false, List.of())));

    assertDoesNotThrow(
        () ->
            validator.validateTopicUpdateAgainstAssignedAgencies(
                "consultant-id", List.of(3L), null));
  }

  /**
   * The admin topic edit (ConsultantUpdateService) goes through resolveTopicUpdate. A counsellor
   * without Träger who already sits in two Träger (data from before #1420) keeps their topic edit.
   */
  @Test
  void resolveTopicUpdate_FlatTopics_AcceptsExistingTwoTraegerCounsellorWithoutTraeger() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(99L)));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(99L, 2L, false, List.of(3L, 7L))));

    var topicsByAgency =
        validator.resolveTopicUpdate("consultant-id", List.of(3L, 7L), List.of(), null);

    org.assertj.core.api.Assertions.assertThat(topicsByAgency)
        .isEqualTo(java.util.Map.of(10L, java.util.Set.of(3L), 99L, java.util.Set.of(3L, 7L)));
  }

  @Test
  void resolveTopicUpdate_TopicsByAgency_AcceptsExistingTwoTraegerCounsellorWithoutTraeger() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(99L)));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 99L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(99L, 2L, false, List.of(7L))));

    var topicsByAgency =
        validator.resolveTopicUpdate(
            "consultant-id",
            null,
            List.of(
                new ConsultantAgencyTopicsDTO().agencyId(10L).topicIds(List.of(3L)),
                new ConsultantAgencyTopicsDTO().agencyId(99L).topicIds(List.of(7L))),
            null);

    org.assertj.core.api.Assertions.assertThat(topicsByAgency)
        .isEqualTo(java.util.Map.of(10L, java.util.Set.of(3L), 99L, java.util.Set.of(7L)));
  }

  /** A centre without tenant is not a Träger: Träger 1 held, tenantless centre added. */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_AllowsTenantlessCentreNextToHeldTraeger() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 30L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of()), agency(30L, null, false, List.of())));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(30L), null));
  }

  /** A centre without tenant is not a Träger: tenantless centre held, first Träger added. */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_AllowsFirstTraegerNextToHeldTenantlessCentre() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(30L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(30L, 10L)))
        .thenReturn(
            List.of(agency(30L, null, false, List.of()), agency(10L, 1L, false, List.of())));

    assertDoesNotThrow(
        () ->
            validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                "consultant-id", List.of(10L), null));
  }

  @Test
  void validateGrantTopicsAgainstSelectedAgencies_ReadsAgenciesUncached() {
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 20L)))
        .thenReturn(
            List.of(agency(10L, 1L, false, List.of(3L)), agency(20L, 1L, false, List.of(7L))));

    assertDoesNotThrow(
        () ->
            validator.validateGrantTopicsAgainstSelectedAgencies(
                List.of(3L, 7L), List.of(10L, 20L), 1L));

    verify(agencyService).getAgenciesWithoutCaching(List.of(10L, 20L));
    verify(agencyService, never()).getAgencies(anyList());
  }

  @Test
  void validateTopicUpdateAgainstAssignedAgencies_AcceptsTopicAddedToAssignedAgencyAfterCreation() {
    // Issue #939: the agency was created without topics and topic 3 was added afterwards. Reading
    // the assigned agency through the three-hour agencyCache kept serving the pre-topic snapshot,
    // so assigning topic 3 to the consultant was rejected although the agency covers it.
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L)))
        .thenReturn(List.of(agency(10L, 1L, true, List.of(3L))));

    assertDoesNotThrow(
        () ->
            validator.validateTopicUpdateAgainstAssignedAgencies("consultant-id", List.of(3L), 1L));

    verify(agencyService, never()).getAgencies(anyList());
  }

  @Test
  void validateTopicUpdateAgainstAssignedAgencies_NamesTheEvaluatedAgencyCoverageOnRejection() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L)));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L)))
        .thenReturn(List.of(agency(10L, 1L, false, List.of(7L))));

    var exception =
        assertThrows(
            TopicsNotCoveredException.class,
            () ->
                validator.validateTopicUpdateAgainstAssignedAgencies(
                    "consultant-id", List.of(3L), 1L));

    assertTrue(exception.getMessage().contains("topic ids [3]"));
    assertTrue(exception.getMessage().contains("coverage: {10=[7]}"));
  }

  /**
   * #1420, decision A: the past centres are read in one batch; AgencyService answers it with 404
   * when one of them is gone, so the others are read one by one and their Träger still counts.
   */
  @Test
  void
      validateCurrentTopicsAgainstAssignedAndAdditionalAgencies_KeepsThePastTraegerWhenOnePastCentreIsGone() {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull("consultant-id"))
        .thenReturn(List.of());
    when(consultantAgencyRepository.findByConsultantId("consultant-id"))
        .thenReturn(List.of(consultantAgency(10L), consultantAgency(66L)));
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-id"))
        .thenReturn(List.of());
    when(agencyService.getAgenciesWithoutCaching(List.of(20L)))
        .thenReturn(List.of(agency(20L, 2L, false, List.of())));
    when(agencyService.getAgenciesWithoutCaching(List.of(10L, 66L))).thenReturn(List.of());
    when(agencyService.getAgencyWithoutCaching(10L)).thenReturn(agency(10L, 1L, false, List.of()));
    when(agencyService.getAgencyWithoutCaching(66L)).thenReturn(null);

    var refusal =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                validator.validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
                    "consultant-id", List.of(20L), null));

    assertTrue(refusal.getMessage().contains("Träger change"));
  }

  private ConsultantAgency consultantAgency(Long agencyId) {
    var consultantAgency = new ConsultantAgency();
    consultantAgency.setAgencyId(agencyId);
    return consultantAgency;
  }

  private AgencyDTO agency(Long agencyId, Long tenantId, boolean offline, List<Long> topicIds) {
    return new AgencyDTO().id(agencyId).tenantId(tenantId).offline(offline).topicIds(topicIds);
  }

  private Consultant consultant(String consultantId, Long tenantId) {
    var consultant = new Consultant();
    consultant.setId(consultantId);
    consultant.setTenantId(tenantId);
    return consultant;
  }
}
