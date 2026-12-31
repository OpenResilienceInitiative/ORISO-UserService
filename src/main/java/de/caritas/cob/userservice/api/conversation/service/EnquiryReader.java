package de.caritas.cob.userservice.api.conversation.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionReader.agencies;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EnquiryCountDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EnquiryCountsDTO;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.conversation.provider.LiveChatQueuePresence;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.RegisteredEnquiryCounts;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.chat.CrossTraegerNames;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Transactional;

/** Shared read rules for the two feeds and the consultant's navigation badge. */
@Service
@RequiredArgsConstructor
@Slf4j
public class EnquiryReader {

  private final SessionRepository sessions;
  private final ConsultantTopicRepository topics;
  private final LiveChatQueuePresence presence;
  private final CrossTraegerNames names;
  private final UserAccountService accounts;

  @Transactional(readOnly = true)
  public Page<ConsultantSessionResponseDTO> registeredPage(
      Consultant viewer, PageableListRequest request) {
    var page = request.pageable();
    var agencies = agencies(viewer);
    var assignedTopics = assignedTopics(viewer);
    if (agencies.isEmpty() && assignedTopics.isEmpty()) return Page.empty(page);
    var rows = sessions.findRegisteredEnquiries(agencies, assignedTopics, page);
    return rows.map(new SessionMapper(names.shownFor(rows.getContent()))::toConsultantSessionDto);
  }

  @Transactional(readOnly = true)
  public Page<ConsultantSessionResponseDTO> anonymousPage(
      Consultant viewer, PageableListRequest request) {
    var page = request.pageable();
    var assignedTopics = assignedTopics(viewer);
    if (assignedTopics.isEmpty()) return Page.empty(page);
    var now = nowInUtc();
    var cutoff = presence.holdCutoff(now);
    // Only the topic queue crosses tenant boundaries. Map the page before closing the transaction.
    var rows =
        TenantContext.supplyAcrossTenants(
            () ->
                sessions.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
                    assignedTopics, NEW, cutoff, ANONYMOUS, page));
    var mapper = new SessionMapper(names.shownFor(rows.getContent()));
    return rows.map(
        session ->
            mapper
                .toConsultantSessionDto(session)
                .queuePresence(presence.of(session.getUpdateDate(), now)));
  }

  private Set<Long> assignedTopics(Consultant viewer) {
    var ids = topics.findTopicIdsByConsultantId(viewer.getId());
    return ids == null ? Set.of() : Set.copyOf(ids);
  }

  // Each scalar read gets its own transaction. A failure in one feed must not mark the other
  // transaction rollback-only. Authentication failures always propagate unchanged.
  public EnquiryCountsDTO currentCounts() {
    var viewer = accounts.retrieveValidatedConsultant();
    var agencies = agencies(viewer);
    Set<Long> assignedTopics;
    try {
      assignedTopics = assignedTopics(viewer);
    } catch (DataAccessException | TransactionException ex) {
      throw new ServiceUnavailableException("Enquiry scope is temporarily unavailable");
    }
    var cutoff = presence.holdCutoff(nowInUtc());
    var registered =
        count(
            "registered",
            () ->
                agencies.isEmpty() && assignedTopics.isEmpty()
                    ? new RegisteredEnquiryCounts(0L, 0L)
                    : sessions.countRegisteredEnquiries(
                        agencies, assignedTopics, cutoff, ANONYMOUS));
    var anonymous =
        count(
            "anonymous",
            () ->
                assignedTopics.isEmpty()
                    ? 0L
                    : TenantContext.supplyAcrossTenants(
                        () ->
                            sessions.countAnonymousEnquiries(
                                assignedTopics, NEW, cutoff, ANONYMOUS)));
    if (registered.isEmpty() && anonymous.isEmpty()) {
      throw new ServiceUnavailableException("Enquiry counts are temporarily unavailable");
    }
    var result =
        new EnquiryCountsDTO()
            .registered(feed(registered.map(RegisteredEnquiryCounts::total)))
            .anonymous(feed(anonymous));
    if (registered.isPresent() && anonymous.isPresent()) {
      result.uniqueCount(registered.get().uniqueWith(anonymous.get()));
    }
    return result;
  }

  private static EnquiryCountDTO feed(Optional<Long> total) {
    var feed = new EnquiryCountDTO().available(total.isPresent());
    total.ifPresent(feed::count);
    return feed;
  }

  private static <T> Optional<T> count(String feed, Supplier<T> query) {
    try {
      return Optional.of(query.get());
    } catch (DataAccessException | TransactionException ex) {
      log.warn("Enquiry count unavailable for {} ({})", feed, ex.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}
