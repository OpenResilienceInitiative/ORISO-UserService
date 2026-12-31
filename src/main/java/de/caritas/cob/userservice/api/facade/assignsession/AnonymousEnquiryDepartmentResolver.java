package de.caritas.cob.userservice.api.facade.assignsession;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.legal.CentreLegalTextsPolicy;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptanceRule;
import de.caritas.cob.userservice.api.service.livechat.LiveChatCentres;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Resolves the department (agency x topic, ADR-003) an anonymous enquiry belongs to once a
 * counsellor accepts it.
 *
 * <p>Topic-based Live Chat invite links carry no agency, so the redeemed anonymous session starts
 * without one. ADR-022 decision 1 requires gate 2 to show the accepting Beratungsstelle /
 * Fachbereich document, which the entry room can only resolve from agency x topic. The department
 * is therefore the accepting counsellor's agency that offers the session's main topic.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AnonymousEnquiryDepartmentResolver {

  private final @NonNull AgencyService agencyService;
  private final @NonNull NewCounsellingDpaPolicy dpaPolicy;

  /**
   * Returns the agency to bind to the given unbound anonymous session, or empty when the session is
   * already bound, has no main topic, or none of the consultant's agencies offers that topic —
   * acceptance then succeeds without a department and the client shows an explicit non-blocking
   * warning. Refuses with {@code 403} when every centre that could take the chat is blocked ({@link
   * LiveChatAcceptanceRule}). Throws a {@code 502} {@link ResponseStatusException} when the agency
   * lookup itself fails or a centre that could decide is unreadable, so a transient outage leaves
   * the enquiry retryable instead of accepted without its department.
   */
  public Optional<Long> resolveAgencyId(Session session, Consultant consultant) {
    if (nonNull(session.getAgencyId())) {
      return Optional.empty();
    }
    var topicId = session.getMainTopicId();
    if (isNull(topicId)) {
      log.warn("Anonymous session {} has no main topic, no department to bind", session.getId());
      return Optional.empty();
    }
    var agencyIds = activeAgencyIdsOf(consultant);
    if (agencyIds.isEmpty()) {
      log.warn(
          "Accepting consultant has no agency, anonymous session {} stays without department",
          session.getId());
      return Optional.empty();
    }

    LiveChatCentres centres;
    try {
      // Uncached on purpose: an admin may just have changed the agency's topics, and this runs
      // once per acceptance.
      centres = LiveChatCentres.read(agencyService, agencyIds);
    } catch (RuntimeException e) {
      /* An outage is not "no department". Answering empty would persist the enquiry IN_PROGRESS
      without one, and the in-progress check would then refuse every retry: a passing hiccup would
      cost this help-seeker the centre's consent text for good. Fail the accept instead; nothing is
      saved yet, so the enquiry stays in the queue and the counsellor can accept it again. */
      log.warn(
          "AgencyService unavailable, accept of anonymous session {} left retryable: {}",
          session.getId(),
          e.getClass().getSimpleName());
      // AgencyService failed, not this service: docs/api-error-contract.md reserves 424/502 for a
      // failed downstream dependency (as AgencyCreationClient does). Still retryable.
      throw centresUnavailable();
    }

    var rule =
        LiveChatAcceptanceRule.of(
            agencyIds,
            centres,
            topicId,
            session.getTenantId(),
            consultant.getTenantId(),
            dpaPolicy::allowsNewCounselling);
    if (rule.undecided()) {
      // The unreadable centre may be the one that takes the chat, or a blocked one.
      log.warn(
          "A centre is not readable, accept of anonymous session {} left retryable",
          session.getId());
      throw centresUnavailable();
    }
    if (rule.blocked() != null) {
      // Only blocked centres could serve this chat (ORISO-Frontend#3068, #3138). Accepting it
      // without a department would start counselling the centre may not take.
      throw refusal(rule.blocked());
    }

    Optional<Long> agencyId = rule.open().stream().findFirst().map(AgencyDTO::getId);
    if (agencyId.isEmpty()) {
      log.warn(
          "No agency of the accepting consultant offers topic {}, anonymous session {} stays"
              + " without department",
          topicId,
          session.getId());
    }
    return agencyId;
  }

  private static ResponseStatusException centresUnavailable() {
    return new ResponseStatusException(
        HttpStatus.BAD_GATEWAY,
        "Counselling centre lookup is temporarily unavailable; accept the enquiry again");
  }

  private static CustomValidationHttpStatusException refusal(
      LiveChatAcceptBlockedReasonDTO reason) {
    return switch (reason) {
      case CENTRE_LEGAL_TEXTS_MISSING -> CentreLegalTextsPolicy.refusal();
      case CENTRE_INACTIVE ->
          new CustomValidationHttpStatusException(
              HttpStatusExceptionReason.CENTRE_INACTIVE, HttpStatus.FORBIDDEN);
      case DPA_NEW_COUNSELLING_NOT_ALLOWED ->
          new CustomValidationHttpStatusException(
              HttpStatusExceptionReason.DPA_NEW_COUNSELLING_NOT_ALLOWED, HttpStatus.FORBIDDEN);
    };
  }

  private static List<Long> activeAgencyIdsOf(Consultant consultant) {
    if (isNull(consultant.getConsultantAgencies())) {
      return List.of();
    }
    return consultant.getConsultantAgencies().stream()
        .filter(Objects::nonNull)
        .filter(consultantAgency -> isNull(consultantAgency.getDeleteDate()))
        .map(ConsultantAgency::getAgencyId)
        .filter(Objects::nonNull)
        .distinct()
        .sorted()
        .toList();
  }
}
