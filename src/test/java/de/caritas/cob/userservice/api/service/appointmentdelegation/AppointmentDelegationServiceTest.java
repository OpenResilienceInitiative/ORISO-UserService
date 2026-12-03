package de.caritas.cob.userservice.api.service.appointmentdelegation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentDelegationRuleDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentDelegationRuleDTO.ModeEnum;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantAppointmentDelegation;
import de.caritas.cob.userservice.api.model.ConsultantAppointmentDelegation.Mode;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentDelegationRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2712: who may cancel or re-propose a counsellor's appointments. */
@ExtendWith(MockitoExtension.class)
class AppointmentDelegationServiceTest {

  private static final String MARGE = "marge";
  private static final String HERB = "herb";
  private static final String NED = "ned";
  private static final String STRANGER = "stranger";
  private static final long MAINZ = 10L;
  private static final long WORMS = 20L;
  private static final long FOREIGN = 99L;

  @Mock private ConsultantAppointmentDelegationRepository delegations;
  @Mock private ConsultantAgencyRepository consultantAgencies;
  @InjectMocks private AppointmentDelegationService service;

  @BeforeEach
  void setUp() {
    lenient()
        .when(consultantAgencies.findByConsultantIdAndDeleteDateIsNull(MARGE))
        .thenReturn(List.of(membership(MAINZ), membership(WORMS)));
    lenient()
        .when(consultantAgencies.findActiveConsultantIdsByAgencyId(MAINZ))
        .thenReturn(List.of(MARGE, HERB, NED));
    lenient()
        .when(consultantAgencies.findActiveConsultantIdsByAgencyId(WORMS))
        .thenReturn(List.of(MARGE, NED));
  }

  @Test
  void rulesOf_ShouldBeEmpty_WhenNothingIsStored() {
    when(delegations.findByConsultantId(MARGE)).thenReturn(List.of());

    assertThat(service.rulesOf(MARGE)).isEmpty();
  }

  @Test
  void rulesOf_ShouldDropCentresSheLeftAndColleaguesWhoLeft() {
    when(delegations.findByConsultantId(MARGE))
        .thenReturn(
            List.of(
                stored(MAINZ, Mode.SELECTED, List.of(NED), List.of(HERB, "gone")),
                stored(FOREIGN, Mode.AGENCY, List.of(), List.of())));

    var rules = service.rulesOf(MARGE).orElseThrow();

    assertThat(rules).hasSize(1);
    var rule = rules.get(0);
    assertThat(rule.getAgencyId()).isEqualTo(MAINZ);
    assertThat(rule.getMode()).isEqualTo(ModeEnum.SELECTED);
    assertThat(rule.getExcludedConsultantIds()).containsExactly(NED);
    assertThat(rule.getSelectedConsultantIds()).containsExactly(HERB);
  }

  @Test
  void replace_ShouldStoreOneRowPerCentre_ReplacingWhatWasThere() {
    service.replace(
        MARGE,
        List.of(
            rule(MAINZ, ModeEnum.AGENCY, List.of(NED, NED), List.of(HERB)),
            rule(WORMS, ModeEnum.SELECTED, null, List.of(NED))));

    verify(delegations).deleteByConsultantId(MARGE);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<ConsultantAppointmentDelegation>> saved =
        ArgumentCaptor.forClass(List.class);
    verify(delegations).saveAll(saved.capture());
    assertThat(saved.getValue())
        .extracting(
            ConsultantAppointmentDelegation::getConsultantId,
            ConsultantAppointmentDelegation::getAgencyId,
            ConsultantAppointmentDelegation::getMode,
            ConsultantAppointmentDelegation::getExcludedConsultantIds,
            ConsultantAppointmentDelegation::getSelectedConsultantIds)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                MARGE, MAINZ, Mode.AGENCY, List.of(NED), List.of(HERB)),
            org.assertj.core.groups.Tuple.tuple(
                MARGE, WORMS, Mode.SELECTED, List.of(), List.of(NED)));
  }

  @Test
  void replace_ShouldRestoreTheDefault_WhenNoRulesAreSent() {
    service.replace(MARGE, null);

    verify(delegations).deleteByConsultantId(MARGE);
    verify(delegations).saveAll(List.of());
  }

  @Test
  void replace_ShouldRefuse_AnAgencySheDoesNotBelongTo() {
    assertRefused(List.of(rule(FOREIGN, ModeEnum.AGENCY, List.of(), List.of())));
  }

  @Test
  void replace_ShouldRefuse_AColleagueOfAnotherAgency() {
    assertRefused(List.of(rule(WORMS, ModeEnum.SELECTED, List.of(), List.of(HERB))));
  }

  @Test
  void replace_ShouldRefuse_AnExcludedIdOutsideTheAgency() {
    assertRefused(List.of(rule(MAINZ, ModeEnum.AGENCY, List.of(STRANGER), List.of())));
  }

  @Test
  void replace_ShouldRefuse_HerselfAsDelegate() {
    assertRefused(List.of(rule(MAINZ, ModeEnum.SELECTED, List.of(), List.of(MARGE))));
  }

  @Test
  void replace_ShouldRefuse_TheSameAgencyTwice() {
    assertRefused(
        List.of(
            rule(MAINZ, ModeEnum.AGENCY, List.of(), List.of()),
            rule(MAINZ, ModeEnum.SELECTED, List.of(), List.of(HERB))));
  }

  @Test
  void replace_ShouldRefuse_ARuleWithoutAgencyOrMode() {
    assertRefused(List.of(rule(null, ModeEnum.AGENCY, List.of(), List.of())));
    assertRefused(List.of(rule(MAINZ, null, List.of(), List.of())));
    var withNull = new ArrayList<AppointmentDelegationRuleDTO>();
    withNull.add(null);
    assertRefused(withNull);
  }

  @Test
  void mayManage_ShouldLetTheWholeCentreAct_WhenNoRuleIsStored() {
    when(consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(HERB, MAINZ))
        .thenReturn(true);
    when(delegations.findByConsultantIdAndAgencyId(MARGE, MAINZ)).thenReturn(Optional.empty());

    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, HERB)).isTrue();
  }

  @Test
  void mayManage_ShouldRefuse_AnExcludedColleague() {
    when(consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(HERB, MAINZ))
        .thenReturn(true);
    when(delegations.findByConsultantIdAndAgencyId(MARGE, MAINZ))
        .thenReturn(Optional.of(stored(MAINZ, Mode.AGENCY, List.of(HERB), List.of())));

    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, HERB)).isFalse();
  }

  @Test
  void mayManage_ShouldLetOnlySelectedColleaguesAct_InSelectedMode() {
    when(consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(any(), any()))
        .thenReturn(true);
    when(delegations.findByConsultantIdAndAgencyId(MARGE, MAINZ))
        .thenReturn(Optional.of(stored(MAINZ, Mode.SELECTED, List.of(), List.of(NED))));

    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, NED)).isTrue();
    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, HERB)).isFalse();
  }

  @Test
  void mayManage_ShouldRefuse_SomeoneOutsideTheCentre() {
    when(consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(STRANGER, MAINZ))
        .thenReturn(false);

    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, STRANGER)).isFalse();
    verify(delegations, never()).findByConsultantIdAndAgencyId(any(), any());
  }

  @Test
  void mayManage_ShouldRefuse_MissingIdsAndHerself() {
    assertThat(service.mayManageAppointmentsOf(null, MAINZ, HERB)).isFalse();
    assertThat(service.mayManageAppointmentsOf(MARGE, null, HERB)).isFalse();
    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, null)).isFalse();
    assertThat(service.mayManageAppointmentsOf(MARGE, MAINZ, MARGE)).isFalse();
  }

  private void assertRefused(List<AppointmentDelegationRuleDTO> rules) {
    assertThatThrownBy(() -> service.replace(MARGE, rules)).isInstanceOf(BadRequestException.class);
    verify(delegations, never()).deleteByConsultantId(any());
  }

  private static AppointmentDelegationRuleDTO rule(
      Long agencyId, ModeEnum mode, List<String> excluded, List<String> selected) {
    return new AppointmentDelegationRuleDTO()
        .agencyId(agencyId)
        .mode(mode)
        .excludedConsultantIds(excluded)
        .selectedConsultantIds(selected);
  }

  private static ConsultantAppointmentDelegation stored(
      long agencyId, Mode mode, List<String> excluded, List<String> selected) {
    var row = new ConsultantAppointmentDelegation();
    row.setConsultantId(MARGE);
    row.setAgencyId(agencyId);
    row.setMode(mode);
    row.setExcludedConsultantIds(new ArrayList<>(excluded));
    row.setSelectedConsultantIds(new ArrayList<>(selected));
    return row;
  }

  private static ConsultantAgency membership(long agencyId) {
    var membership = new ConsultantAgency();
    membership.setAgencyId(agencyId);
    return membership;
  }
}
