package de.caritas.cob.userservice.api.conversation.provider;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.session.SessionSupervisionMarkerService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionEnricher;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/** Default basic provider for conversation lists. */
@RequiredArgsConstructor
public abstract class DefaultConversationListProvider implements ConversationListProvider {

  private final @NonNull ConsultantSessionEnricher consultantSessionEnricher;
  private final @NonNull SessionSupervisionMarkerService supervisionMarkerService;

  /** {@inheritDoc} */
  protected ConsultantSessionListResponseDTO buildConversations(
      PageableListRequest pageableListRequest,
      Consultant consultant,
      List<ConsultantSessionResponseDTO> sessionList) {

    return buildPage(
        pageableListRequest,
        consultant,
        pageableListRequest.slice(sessionList),
        sessionList.size());
  }

  protected ConsultantSessionListResponseDTO buildPage(
      PageableListRequest pageableListRequest,
      Consultant consultant,
      List<ConsultantSessionResponseDTO> pageList,
      int total) {
    consultantSessionEnricher.updateRequiredConsultantSessionValues(pageList);
    // ADR-008 marker for the requester, resolved with constant batched work for this page only.
    supervisionMarkerService.enrich(pageList, consultant);

    return new ConsultantSessionListResponseDTO()
        .sessions(pageList)
        .offset(pageableListRequest.getOffset())
        .count(pageList.size())
        .total(total);
  }
}
