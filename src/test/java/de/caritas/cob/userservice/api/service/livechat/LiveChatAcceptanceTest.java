package de.caritas.cob.userservice.api.service.livechat;

import static de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO.CENTRE_INACTIVE;
import static de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO.CENTRE_LEGAL_TEXTS_MISSING;
import static de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO.DPA_NEW_COUNSELLING_NOT_ALLOWED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionTopicDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ORISO-Frontend#3138: who could not accept a live chat on a topic, and why. */
class LiveChatAcceptanceTest {

  private static final long DEBT = 4L;
  private static final long OTHER_TOPIC = 5L;
  private static final long TRAEGER = 1L;
  private static final long OTHER_TRAEGER = 2L;

  private final ConsultantAgencyRepository relationRepository =
      mock(ConsultantAgencyRepository.class);
  private final ConsultantRepository consultantRepository = mock(ConsultantRepository.class);
  private final AgencyService agencyService = mock(AgencyService.class);
  private final NewCounsellingDpaPolicy dpaPolicy = mock(NewCounsellingDpaPolicy.class);
  private final LiveChatAcceptance acceptance =
      new LiveChatAcceptance(relationRepository, consultantRepository, agencyService, dpaPolicy);

  private final List<ConsultantAgency> relations = new ArrayList<>();
  private final List<Consultant> consultants = new ArrayList<>();
  private final List<AgencyDTO> centres = new ArrayList<>();

  @BeforeEach
  void setUp() {
    when(relationRepository.findByConsultantIdInAndDeleteDateIsNull(anySet()))
        .thenReturn(relations);
    when(consultantRepository.findAllByIdIn(any())).thenReturn(consultants);
    when(agencyService.getAgenciesWithoutCaching(anyList())).thenReturn(centres);
    when(dpaPolicy.allowsNewCounselling(any())).thenReturn(true);
  }

  @Test
  void aCentreBlockedForOneTopicBlocksOnlyThatTopic() {
    centre(10L).legallyBlockedTopicIds(List.of(DEBT));
    counsellor("anna", 10L);

    assertThat(acceptance.blocked(List.of("anna"), DEBT))
        .containsOnly(java.util.Map.entry("anna", CENTRE_LEGAL_TEXTS_MISSING));
    assertThat(acceptance.blocked(List.of("anna"), OTHER_TOPIC)).isEmpty();
  }

  @Test
  void anInactiveCentreBlocksWithItsOwnReason() {
    centre(10L).offline(true);
    counsellor("anna", 10L);

    assertThat(acceptance.blocked(List.of("anna"), DEBT)).containsEntry("anna", CENTRE_INACTIVE);
  }

  @Test
  void anInactiveCentreBlocksEvenWhenItNoLongerListsTheTopic() {
    centre(10L).offline(true).topicIds(List.of());
    counsellor("anna", 10L);

    assertThat(acceptance.blocked(List.of("anna"), DEBT)).containsEntry("anna", CENTRE_INACTIVE);
  }

  @Test
  void oneFreeCentreOfTheCounsellorIsEnough() {
    centre(10L).legalTextsMissing(true);
    centre(11L).offline(true);
    centre(12L);
    counsellor("anna", 10L, 11L, 12L);

    assertThat(acceptance.blocked(List.of("anna"), DEBT)).isEmpty();
  }

  @Test
  void aBlockConcernsOnlyTheCounsellorsOfThatCentre() {
    centre(10L).legalTextsMissing(true);
    centre(11L);
    counsellor("anna", 10L);
    counsellor("ben", 11L);

    assertThat(acceptance.withoutBlocked(List.of("ben", "anna"), DEBT)).containsExactly("ben");
  }

  @Test
  void aMissingAgreementOfTheCentresTraegerBlocks() {
    centre(10L).tenantId(OTHER_TRAEGER);
    counsellor("anna", 10L);
    when(dpaPolicy.allowsNewCounselling(OTHER_TRAEGER)).thenReturn(false);

    assertThat(acceptance.blocked(List.of("anna"), DEBT))
        .containsEntry("anna", DPA_NEW_COUNSELLING_NOT_ALLOWED);
  }

  @Test
  void withoutACentreForTheTopicTheAgreementOfTheOwnTraegerDecides() {
    centre(10L).topicIds(List.of(OTHER_TOPIC));
    counsellor("anna", 10L);

    assertThat(acceptance.blocked(List.of("anna"), DEBT)).isEmpty();

    when(dpaPolicy.allowsNewCounselling(TRAEGER)).thenReturn(false);
    assertThat(fresh().blocked(List.of("anna"), DEBT))
        .containsEntry("anna", DPA_NEW_COUNSELLING_NOT_ALLOWED);
  }

  @Test
  void whatCannotBeReadBlocksNobody() {
    centre(10L);
    counsellor("anna", 10L);
    when(dpaPolicy.allowsNewCounselling(TRAEGER)).thenReturn(null);
    assertThat(acceptance.blocked(List.of("anna"), DEBT)).isEmpty();

    when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenThrow(new IllegalStateException("agency service down"));
    assertThat(fresh().withoutBlocked(List.of("anna"), DEBT)).containsExactly("anna");
  }

  @Test
  void pollingGuestsDoNotAskAgencyServiceEveryTime() {
    centre(10L);
    counsellor("anna", 10L);

    acceptance.blocked(List.of("anna"), DEBT);
    acceptance.blocked(List.of("anna"), DEBT);

    verify(agencyService, times(1)).getAgenciesWithoutCaching(anyList());
  }

  @Test
  void aWaitingChatCarriesTheReasonForThisCounsellor() {
    centre(10L).offline(true);
    counsellor("anna", 10L);
    var waiting = enquiry(null);
    var ofACentre = enquiry(77L);

    acceptance.markBlocked(List.of(waiting, ofACentre), "anna");

    assertThat(waiting.getAcceptBlockedReason()).isEqualTo(CENTRE_INACTIVE);
    assertThat(ofACentre.getAcceptBlockedReason()).isNull();
  }

  private LiveChatAcceptance fresh() {
    return new LiveChatAcceptance(
        relationRepository, consultantRepository, agencyService, dpaPolicy);
  }

  private static ConsultantSessionResponseDTO enquiry(Long agencyId) {
    return new ConsultantSessionResponseDTO()
        .session(new SessionDTO().agencyId(agencyId).topic(new SessionTopicDTO().id(DEBT)));
  }

  private AgencyDTO centre(long id) {
    var centre = new AgencyDTO().id(id).tenantId(TRAEGER).topicIds(List.of(DEBT, OTHER_TOPIC));
    centres.add(centre);
    return centre;
  }

  private void counsellor(String id, Long... centreIds) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(TRAEGER);
    consultants.add(consultant);
    for (var centreId : centreIds) {
      relations.add(ConsultantAgency.builder().consultant(consultant).agencyId(centreId).build());
    }
  }
}
