package de.caritas.cob.userservice.api.conversation.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.conversation.model.ConversationListType;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.session.SessionSupervisionMarkerService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionEnricher;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DefaultConversationListProviderTest {

  @Mock private ConsultantSessionEnricher consultantSessionEnricher;
  @Mock private SessionSupervisionMarkerService supervisionMarkerService;

  private DefaultConversationListProvider provider;

  @BeforeEach
  void setUp() {
    when(consultantSessionEnricher.updateRequiredConsultantSessionValues(anyList()))
        .thenAnswer(inv -> inv.getArgument(0));

    provider =
        new DefaultConversationListProvider(consultantSessionEnricher, supervisionMarkerService) {
          @Override
          public ConsultantSessionListResponseDTO buildConversations(
              PageableListRequest pageableListRequest) {
            return null;
          }

          @Override
          public ConversationListType providedType() {
            return ConversationListType.REGISTERED_ENQUIRY;
          }
        };
  }

  // ---------------------------------------------------------------------------
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "5,10,5,15",
    "18,10,18,23",
    "30,10,23,23",
    "5,2147483647,5,23"
  })
  void aWindowStartsAtTheRequestedItemAndNeverRepeatsTheLastPage(
      int offset, int count, int start, int end) {
    var rows =
        java.util.stream.LongStream.range(0, 23)
            .mapToObj(
                id ->
                    new ConsultantSessionResponseDTO()
                        .session(
                            new de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO()
                                .id(id)))
            .toList();
    var view =
        provider.buildConversations(
            PageableListRequest.builder().offset(offset).count(count).build(),
            new Consultant(),
            rows);
    assertThat(view.getSessions()).containsExactlyElementsOf(rows.subList(start, end));
    assertThat(view.getOffset()).isEqualTo(offset);
    assertThat(view.getCount()).isEqualTo(end - start);
    assertThat(view.getTotal()).isEqualTo(23);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"0,0", "0,-1", "-1,1"})
  void malformedRequestsAreClientErrors(int offset, int count) {
    var request = PageableListRequest.builder().offset(offset).count(count).build();
    assertThrows(
        BadRequestException.class,
        () -> provider.buildConversations(request, new Consultant(), List.of()));
  }

  // buildConversations (protected)
  // ---------------------------------------------------------------------------

  @Test
  void buildConversations_Should_ReturnResponseWithSessions_When_SessionsProvided() {
    List<ConsultantSessionResponseDTO> sessions = List.of(new ConsultantSessionResponseDTO());
    PageableListRequest request = PageableListRequest.builder().offset(0).count(10).build();
    Consultant consultant = new Consultant();

    ConsultantSessionListResponseDTO result =
        provider.buildConversations(request, consultant, sessions);

    assertThat(result).isNotNull();
    assertThat(result.getSessions()).isNotNull();
    assertThat(result.getTotal()).isEqualTo(1);
  }

  @Test
  void buildConversations_Should_ReturnEmptyList_When_NoSessionsProvided() {
    PageableListRequest request = PageableListRequest.builder().offset(0).count(10).build();
    Consultant consultant = new Consultant();

    ConsultantSessionListResponseDTO result =
        provider.buildConversations(request, consultant, new ArrayList<>());

    assertThat(result).isNotNull();
    assertThat(result.getSessions()).isEmpty();
    assertThat(result.getTotal()).isEqualTo(0);
  }

  @Test
  void buildConversations_Should_CallEnricher_With_Sessions() {
    List<ConsultantSessionResponseDTO> sessions = new ArrayList<>();
    sessions.add(new ConsultantSessionResponseDTO());
    PageableListRequest request = PageableListRequest.builder().offset(0).count(10).build();
    Consultant consultant = new Consultant();
    provider.buildConversations(request, consultant, sessions);

    verify(consultantSessionEnricher).updateRequiredConsultantSessionValues(sessions);
  }

  @Test
  void buildConversations_Should_AddSupervisionMarker_ForTheRequestingConsultant_OnThePageOnly() {
    List<ConsultantSessionResponseDTO> sessions = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      sessions.add(new ConsultantSessionResponseDTO());
    }
    PageableListRequest request = PageableListRequest.builder().offset(0).count(2).build();
    Consultant consultant = new Consultant();

    ConsultantSessionListResponseDTO result =
        provider.buildConversations(request, consultant, sessions);

    verify(supervisionMarkerService).enrich(result.getSessions(), consultant);
    assertThat(result.getSessions()).hasSize(2);
  }

  @Test
  void buildConversations_Should_ApplyPagination_When_OffsetAndCountSet() {
    List<ConsultantSessionResponseDTO> sessions = new ArrayList<>();
    for (int i = 0; i < 25; i++) {
      sessions.add(new ConsultantSessionResponseDTO());
    }
    PageableListRequest request = PageableListRequest.builder().offset(10).count(10).build();
    Consultant consultant = new Consultant();

    ConsultantSessionListResponseDTO result =
        provider.buildConversations(request, consultant, sessions);

    assertThat(result.getOffset()).isEqualTo(10);
    assertThat(result.getTotal()).isEqualTo(25);
    assertThat(result.getCount()).isEqualTo(10);
  }

  @Test
  void buildConversations_Should_ReturnOffsetInResponse_When_OffsetIsSet() {
    PageableListRequest request = PageableListRequest.builder().offset(5).count(5).build();
    Consultant consultant = new Consultant();

    ConsultantSessionListResponseDTO result =
        provider.buildConversations(request, consultant, new ArrayList<>());

    assertThat(result.getOffset()).isEqualTo(5);
  }
}
