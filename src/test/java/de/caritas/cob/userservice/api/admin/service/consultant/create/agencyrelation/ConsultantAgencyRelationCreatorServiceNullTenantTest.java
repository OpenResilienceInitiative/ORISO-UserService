package de.caritas.cob.userservice.api.admin.service.consultant.create.agencyrelation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.AgencyOutsideTenantException;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.ConsultantTopicAgencyCompatibilityValidator;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityRoleLookup;
import de.caritas.cob.userservice.api.port.out.IdentityRoleUpdater;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

/**
 * ORISO-UserService#1420: a counsellor without a Träger (tenantId null) must not end up in the
 * counselling centres of two Träger. Runs {@link ConsultantAgencyRelationCreatorService} against
 * the real {@link ConsultantTopicAgencyCompatibilityValidator}, so the guard is proven on the path
 * the admin API takes and not only on a mocked validator.
 */
@ExtendWith(MockitoExtension.class)
class ConsultantAgencyRelationCreatorServiceNullTenantTest {

  private static final String CONSULTANT_ID = "consultant-without-traeger";
  private static final long TRAEGER_A = 7L;
  private static final long TRAEGER_B = 8L;
  private static final long CENTRE_A1 = 10L;
  private static final long CENTRE_A2 = 11L;
  private static final long CENTRE_B = 99L;
  private static final long CENTRE_B2 = 98L;
  private static final long TRAEGER_C = 9L;
  private static final long CENTRE_C = 50L;
  private static final long CENTRE_WITHOUT_TENANT_1 = 30L;
  private static final long CENTRE_WITHOUT_TENANT_2 = 31L;

  private static final Map<Long, AgencyDTO> AGENCIES =
      Map.of(
          CENTRE_A1, agency(CENTRE_A1, TRAEGER_A),
          CENTRE_A2, agency(CENTRE_A2, TRAEGER_A),
          CENTRE_B, agency(CENTRE_B, TRAEGER_B),
          CENTRE_B2, agency(CENTRE_B2, TRAEGER_B),
          CENTRE_C, agency(CENTRE_C, TRAEGER_C),
          CENTRE_WITHOUT_TENANT_1, agency(CENTRE_WITHOUT_TENANT_1, null),
          CENTRE_WITHOUT_TENANT_2, agency(CENTRE_WITHOUT_TENANT_2, null));

  @Mock private ConsultantAgencyService consultantAgencyService;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private AgencyService agencyService;
  @Mock private IdentityClient identityClient;
  @Mock private IdentityRoleLookup identityRoleLookup;
  @Mock private IdentityRoleUpdater identityRoleUpdater;
  @Mock private ConsultingTypeManager consultingTypeManager;
  @Mock private ConsultantAgencyRelationFinalizer consultantAgencyRelationFinalizer;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private ConsultantTopicRepository consultantTopicRepository;
  @Mock private ApplicationEventPublisher eventPublisher;

  private ConsultantAgencyRelationCreatorService service;
  private final Consultant consultant = new Consultant();

  @BeforeEach
  void setUp() {
    var validator =
        new ConsultantTopicAgencyCompatibilityValidator(
            agencyService,
            consultantRepository,
            consultantAgencyRepository,
            consultantTopicRepository);
    service =
        new ConsultantAgencyRelationCreatorService(
            consultantAgencyService,
            consultantRepository,
            agencyService,
            identityClient,
            identityRoleLookup,
            identityRoleUpdater,
            consultingTypeManager,
            consultantAgencyRelationFinalizer,
            validator,
            eventPublisher);

    consultant.setId(CONSULTANT_ID);
    consultant.setTenantId(null);
    when(consultantRepository.findByIdAndDeleteDateIsNull(CONSULTANT_ID))
        .thenReturn(Optional.of(consultant));
    when(consultantTopicRepository.findTopicIdsByConsultantId(CONSULTANT_ID)).thenReturn(List.of());
    lenient()
        .when(agencyService.getAgency(any()))
        .thenAnswer(call -> AGENCIES.get(call.getArgument(0)));
    lenient()
        .when(agencyService.getAgencyWithoutCaching(any()))
        .thenAnswer(call -> AGENCIES.get(call.getArgument(0)));
    lenient()
        .when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenAnswer(
            call ->
                ((List<Long>) call.getArgument(0))
                    .stream().map(AGENCIES::get).filter(Objects::nonNull).toList());
    lenient()
        .when(consultingTypeManager.getConsultingTypeSettings(anyInt()))
        .thenReturn(new ExtendedConsultingTypeResponseDTO());
    lenient()
        .when(consultantAgencyService.saveConsultantAgency(any(ConsultantAgency.class)))
        .thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void refusesAssigningACounsellorWithoutTraegerInTraegerAToACentreOfTraegerB() {
    givenAssignedCentres(CENTRE_A1);

    var refusal =
        assertThrows(AgencyOutsideTenantException.class, () -> prepare(CENTRE_B, Set.of(CENTRE_B)));

    assertThat(refusal.getMessage()).contains("more than one Träger").contains("[7, 8]");
    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  @Test
  void refusesACombinedRequestThatSpansTwoTraeger() {
    givenAssignedCentres();

    assertThrows(
        AgencyOutsideTenantException.class, () -> prepare(CENTRE_A1, Set.of(CENTRE_A1, CENTRE_B)));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  @Test
  void allowsTheFirstAssignmentOfACounsellorWithoutTraeger() {
    givenAssignedCentres();

    assertDoesNotThrow(() -> prepare(CENTRE_B, Set.of(CENTRE_B)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
    assertThat(consultant.getTenantId()).isNull();
  }

  @Test
  void allowsASecondCentreOfTheSameTraeger() {
    givenAssignedCentres(CENTRE_A1);

    assertDoesNotThrow(() -> prepare(CENTRE_A2, Set.of(CENTRE_A2)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  @Test
  void keepsAssigningCentresWithoutTenantAsBeforeInASingleTenantInstallation() {
    givenAssignedCentres(CENTRE_WITHOUT_TENANT_1);

    assertDoesNotThrow(() -> prepare(CENTRE_WITHOUT_TENANT_2, Set.of(CENTRE_WITHOUT_TENANT_2)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  /**
   * Data from before #1420: the counsellor holds A1 (Träger A) and B (Träger B). The admin's PUT
   * swaps B for B2 of the same Träger; B is marked deleted before B2 is created.
   */
  @Test
  void allowsACounsellorAlreadyInTwoTraegerToSwapACentreInsideAHeldTraeger() {
    givenAssignedCentres(CENTRE_A1);

    assertDoesNotThrow(
        () -> prepare(CENTRE_B2, Set.of(CENTRE_A1, CENTRE_B2), Set.of(CENTRE_A1, CENTRE_B)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  /** The same swap through the overload the admin's PUT calls. */
  @Test
  void createNewConsultantAgencyPassesTheCentresHeldBeforeTheRequestToTheGuard() {
    givenAssignedCentres(CENTRE_A1);

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID,
                new CreateConsultantAgencyDTO().agencyId(CENTRE_B2),
                Set.of(CENTRE_A1, CENTRE_B)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  @Test
  void createNewConsultantAgencyWithoutHeldCentresStillRefusesASecondTraeger() {
    givenAssignedCentres(CENTRE_A1);

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B2), null));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  @Test
  void refusesANewTraegerForACounsellorAlreadyInTwoTraegerDuringASwap() {
    givenAssignedCentres(CENTRE_A1);

    assertThrows(
        AgencyOutsideTenantException.class,
        () -> prepare(CENTRE_C, Set.of(CENTRE_A1, CENTRE_C), Set.of(CENTRE_A1, CENTRE_B)));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /**
   * A counsellor in Träger A only (A1): the admin's PUT {B, A2} deletes A1, creates B, then A2. A1
   * held before the request must not let A2 join B: the counsellor would sit in two Träger.
   */
  @Test
  void refusesASecondTraegerForAOneTraegerCounsellorEvenIfTheRequestDeletedTheirCentreFirst() {
    givenAssignedCentres(CENTRE_B);

    assertThrows(
        AgencyOutsideTenantException.class,
        () -> prepare(CENTRE_A2, Set.of(CENTRE_A2), Set.of(CENTRE_A1)));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /**
   * Frank's decision 5b: a counsellor without Träger who holds only centres of Träger A must not be
   * moved to Träger B by the admin's PUT of the complete centre set {B}: A1 is marked deleted
   * before B is created. That bypasses the Träger change (#1419) and leaves the cases at A behind.
   */
  @Test
  void refusesMovingACounsellorWithoutTraegerToAnotherTraegerThroughTheCompleteCentreSet() {
    givenAssignedCentres();

    var refusal =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                service.createNewConsultantAgency(
                    CONSULTANT_ID,
                    new CreateConsultantAgencyDTO().agencyId(CENTRE_B),
                    Set.of(CENTRE_A1)));

    assertThat(refusal.getMessage())
        .contains("Träger change")
        .contains("/useradmin/consultants/{consultantId}/tenant")
        .contains("[8]")
        .contains("[7]");
    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /** Decision 5b keeps swaps inside the held Träger: PUT {A2} for a counsellor in A1 only. */
  @Test
  void allowsSwappingACentreForAnotherOfTheSameTraegerThroughTheCompleteCentreSet() {
    givenAssignedCentres();

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID,
                new CreateConsultantAgencyDTO().agencyId(CENTRE_A2),
                Set.of(CENTRE_A1)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  /** PUT {A1, B}: A1 stays, B is added; the existing one-Träger rule still refuses it. */
  @Test
  void stillRefusesAddingASecondTraegerThroughTheCompleteCentreSet() {
    givenAssignedCentres(CENTRE_A1);

    var refusal =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                service.createNewConsultantAgency(
                    CONSULTANT_ID,
                    new CreateConsultantAgencyDTO().agencyId(CENTRE_B),
                    Set.of(CENTRE_A1)));

    assertThat(refusal.getMessage()).contains("more than one Träger");
    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /** Data from before #1420 (A1 and B): PUT {B2} drops both and keeps a held Träger. */
  @Test
  void allowsACounsellorAlreadyInTwoTraegerToKeepOneOfThemThroughTheCompleteCentreSet() {
    givenAssignedCentres();

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID,
                new CreateConsultantAgencyDTO().agencyId(CENTRE_B2),
                Set.of(CENTRE_A1, CENTRE_B)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  /** Centres without a tenant are no Träger: PUT {B} for a counsellor in such a centre is fine. */
  @Test
  void allowsTheFirstTraegerForACounsellorWhoHeldOnlyCentresWithoutTenant() {
    givenAssignedCentres();

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID,
                new CreateConsultantAgencyDTO().agencyId(CENTRE_B),
                Set.of(CENTRE_WITHOUT_TENANT_1)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  /** A counsellor with a Träger keeps the tenant rule, without the decision 5b refusal text. */
  @Test
  void leavesACounsellorWithATraegerToTheTenantRuleThroughTheCompleteCentreSet() {
    consultant.setTenantId(TRAEGER_A);
    givenAssignedCentres();

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID,
                new CreateConsultantAgencyDTO().agencyId(CENTRE_A2),
                Set.of(CENTRE_A1)));
    var refusal =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                service.createNewConsultantAgency(
                    CONSULTANT_ID,
                    new CreateConsultantAgencyDTO().agencyId(CENTRE_B),
                    Set.of(CENTRE_A1)));

    assertThat(refusal.getMessage())
        .contains("do not belong to consultant tenant 7")
        .doesNotContain("Träger change");
  }

  // Frank's decision of 12 Dec (ORISO-UserService#1420): a counsellor without Träger who ever held
  // a centre of Träger A cannot get a centre of another Träger afterwards, in no number of steps.

  /** Step 1 removed A1 (DELETE or PUT {}); step 2 is the single add of B. */
  @Test
  void refusesAddingACentreOfAnotherTraegerInASecondRequestAfterTheHeldTraegerWasRemoved() {
    givenCentres(List.of(), List.of(CENTRE_A1));

    var refusal =
        assertThrows(
            AgencyOutsideTenantException.class,
            () ->
                service.createNewConsultantAgency(
                    CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B)));

    assertThat(refusal.getMessage())
        .contains("Träger change")
        .contains("/useradmin/consultants/{consultantId}/tenant")
        .contains("[7]")
        .contains("[8]");
    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /** PUT {} removed A1; the second PUT {B} creates B with nothing held before the request. */
  @Test
  void refusesTheSecondOfTwoCompleteCentreSetsThatMovesTheCounsellorToAnotherTraeger() {
    givenCentres(List.of(), List.of(CENTRE_A1));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B), Set.of()));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /** Holding only a centre without tenant now does not erase the past Träger A. */
  @Test
  void refusesTheSingleAddOfAnotherTraegerForACounsellorWhoOnceHeldTraegerA() {
    givenCentres(List.of(CENTRE_WITHOUT_TENANT_1), List.of(CENTRE_A1, CENTRE_A2));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B)));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /** The invite, import and create paths call prepareConsultantAgencyRelation directly. */
  @Test
  void refusesAnotherTraegerOnThePreparePathForACounsellorWhoOnceHeldTraegerA() {
    givenCentres(List.of(), List.of(CENTRE_A1));

    assertThrows(
        AgencyOutsideTenantException.class, () -> prepare(CENTRE_B, Set.of(CENTRE_B, CENTRE_B2)));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  @Test
  void allowsReAddingACentreOfThePastTraegerAfterItWasRemoved() {
    givenCentres(List.of(), List.of(CENTRE_A1));

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_A1)));
    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_A2), Set.of()));

    verify(consultantAgencyService, org.mockito.Mockito.times(2))
        .saveConsultantAgency(any(ConsultantAgency.class));
  }

  /** A past centre without tenant is no Träger, so the first Träger can still be chosen. */
  @Test
  void allowsTheFirstTraegerForACounsellorWhoOnceHeldOnlyCentresWithoutTenant() {
    givenCentres(List.of(), List.of(CENTRE_WITHOUT_TENANT_1));

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  /** Data from before #1420: A1 held, B removed earlier; B2 of the past Träger B may come back. */
  @Test
  void letsACounsellorWhoOnceSatInTwoTraegerSwapInsideThemAcrossRequests() {
    givenCentres(List.of(), List.of(CENTRE_A1, CENTRE_B));

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B2), Set.of()));
    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_C), Set.of()));
  }

  /**
   * Holding A1 before the request, PUT {B2} stays refused even if an old, removed relation points
   * at Träger B: while the counsellor holds a Träger, only that one counts.
   */
  @Test
  void refusesAMoveFromTheHeldTraegerToAnOlderPastTraegerThroughTheCompleteCentreSet() {
    givenCentres(List.of(), List.of(CENTRE_A1, CENTRE_B));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID,
                new CreateConsultantAgencyDTO().agencyId(CENTRE_B2),
                Set.of(CENTRE_A1)));

    verify(consultantAgencyService, never()).saveConsultantAgency(any());
  }

  /** Same while A1 is still held: the single add of B2 is refused. */
  @Test
  void refusesTheSingleAddOfAnOlderPastTraegerWhileAnotherTraegerIsHeld() {
    givenCentres(List.of(CENTRE_WITHOUT_TENANT_1, CENTRE_A1), List.of(CENTRE_B));

    assertThrows(
        AgencyOutsideTenantException.class,
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B2)));
  }

  /** The history guard is only for counsellors without Träger; the tenant rule covers the rest. */
  @Test
  void ignoresThePastCentresOfACounsellorWithATraeger() {
    consultant.setTenantId(TRAEGER_B);
    givenCentres(List.of(), List.of(CENTRE_A1));

    assertDoesNotThrow(
        () ->
            service.createNewConsultantAgency(
                CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(CENTRE_B)));

    verify(consultantAgencyService).saveConsultantAgency(any(ConsultantAgency.class));
  }

  private void prepare(long agencyId, Set<Long> requestedAgencyIds, Set<Long> heldBefore) {
    service.prepareConsultantAgencyRelation(
        new CreateConsultantAgencyDTOInputAdapter(
            CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(agencyId)) {
          @Override
          public Set<Long> getAdditionalAgencyIds() {
            return requestedAgencyIds;
          }

          @Override
          public Set<Long> getAgencyIdsHeldBeforeRequest() {
            return heldBefore;
          }
        });
  }

  private void prepare(long agencyId, Set<Long> requestedAgencyIds) {
    service.prepareConsultantAgencyRelation(
        new CreateConsultantAgencyDTOInputAdapter(
            CONSULTANT_ID, new CreateConsultantAgencyDTO().agencyId(agencyId)) {
          @Override
          public Set<Long> getAdditionalAgencyIds() {
            return requestedAgencyIds;
          }
        });
  }

  private void givenAssignedCentres(Long... agencyIds) {
    givenCentres(List.of(agencyIds), List.of());
  }

  /**
   * The counsellor holds {@code assigned}; {@code removed} were taken away by earlier requests.
   * Removing a centre only stamps a delete date on its relation, so all of them stay in the
   * counsellor's history.
   */
  private void givenCentres(List<Long> assigned, List<Long> removed) {
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(CONSULTANT_ID))
        .thenReturn(
            assigned.stream().map(id -> ConsultantAgency.builder().agencyId(id).build()).toList());
    var history =
        new java.util.ArrayList<>(
            assigned.stream().map(id -> ConsultantAgency.builder().agencyId(id).build()).toList());
    removed.stream()
        .map(
            id ->
                ConsultantAgency.builder()
                    .agencyId(id)
                    .deleteDate(java.time.LocalDateTime.now())
                    .build())
        .forEach(history::add);
    lenient()
        .when(consultantAgencyRepository.findByConsultantId(CONSULTANT_ID))
        .thenReturn(history);
  }

  private static AgencyDTO agency(Long agencyId, Long tenantId) {
    return new AgencyDTO().id(agencyId).tenantId(tenantId).consultingType(0).topicIds(List.of());
  }
}
