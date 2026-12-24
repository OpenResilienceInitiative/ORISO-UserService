package de.caritas.cob.userservice.api.conversation.provider;

import static de.caritas.cob.userservice.api.conversation.model.ConversationListType.ANONYMOUS_ENQUIRY;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.conversation.model.ConversationListType;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.conversation.service.EnquiryReader;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionEnricher;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * {@link ConversationListProvider} for anonymous Live Chat enquiries.
 *
 * <p>ADR-008 limits standing supervision to registered cases, so this provider deliberately does
 * not add supervision markers. The shared marker and supervisor-management paths enforce the same
 * registration boundary after an anonymous enquiry has been assigned.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnonymousEnquiryConversationListProvider implements ConversationListProvider {

  private final @NonNull UserAccountService userAccountProvider;
  private final @NonNull EnquiryReader enquiries;
  private final @NonNull ConsultantSessionEnricher consultantSessionEnricher;
  private final @NonNull LiveChatAcceptance acceptance;

  @Override
  public ConsultantSessionListResponseDTO buildConversations(PageableListRequest request) {
    var viewer = userAccountProvider.retrieveValidatedConsultant();
    var page = enquiries.anonymousPage(viewer, request);
    var sessions = page.getContent();

    acceptance.markBlocked(sessions, viewer.getId());

    // A card can be accepted without optional metadata. Permission and queue checks are complete.
    try {
      consultantSessionEnricher.updateRequiredConsultantSessionValues(sessions);
    } catch (Exception ex) {
      log.warn(
          "Returning {} anonymous enquiries without enrichment ({})",
          sessions.size(),
          ex.getClass().getSimpleName());
    }

    return new ConsultantSessionListResponseDTO()
        .sessions(sessions)
        .count(sessions.size())
        .offset(request.getOffset())
        .total(Math.toIntExact(page.getTotalElements()));
  }

  /** {@inheritDoc} */
  @Override
  public ConversationListType providedType() {
    return ANONYMOUS_ENQUIRY;
  }
}
