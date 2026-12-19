package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.effectiveAccessType;

import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes the handover timeline and Matrix cards. The calling workflow supplies client-safe copy
 * and decides when to schedule mail. Offer events and takeover cards wait for commit. Ordinary
 * timeline rows still participate in the business transaction.
 */
@RequiredArgsConstructor
@Slf4j
final class CaseHandoverNotifications {
  private final EventNotificationService eventNotificationService;
  private final MatrixSessionSystemMessageService matrixSessionSystemMessageService;
  private final ConsultantDisplayNameResolver consultantDisplayNameResolver;

  void offered(CaseHandoverRequest request) {
    publishOfferTimelineEvent(
        "case-handover-offer:" + request.getId(),
        request.getRequesterConsultant(),
        "case.handover.offer.received",
        "Case handover offer",
        String.format("A colleague offered you case #%s", request.getSession().getId()),
        request);
    publishOfferTimelineEvent(
        "case-handover-offer-sent:" + request.getId(),
        request.getInitiatorConsultant(),
        "case.handover.offer.sent",
        "Case handover offer sent",
        String.format(
            "You offered case #%s to %s",
            request.getSession().getId(), resolveConsultantName(request.getRequesterConsultant())),
        request);
  }

  void offerDeclined(CaseHandoverRequest request) {
    publishOfferTimelineEvent(
        "case-handover-offer-declined:" + request.getId(),
        request.getInitiatorConsultant(),
        "case.handover.offer.declined",
        "Case handover offer declined",
        String.format(
            "%s declined your offer for case #%s",
            resolveConsultantName(request.getRequesterConsultant()), request.getSession().getId()),
        request);
  }

  /** Both counsellors learn that the offer is off; the recipient's open offer card goes stale. */
  void offerWithdrawn(CaseHandoverRequest request) {
    Session session = request.getSession();
    publishOfferTimelineEvent(
        "case-handover-offer-withdrawn:" + request.getId() + ":recipient",
        request.getRequesterConsultant(),
        "case.handover.offer.withdrawn",
        "Case handover offer withdrawn",
        String.format(
            "%s withdrew the offer for case #%s",
            resolveConsultantName(request.getInitiatorConsultant()), session.getId()),
        request);
    publishOfferTimelineEvent(
        "case-handover-offer-withdrawn:" + request.getId() + ":requester",
        request.getInitiatorConsultant(),
        "case.handover.offer.withdrawn",
        "Case handover offer withdrawn",
        String.format("You withdrew your offer for case #%s", session.getId()),
        request);
  }

  private void publishOfferTimelineEvent(
      String deduplicationKey,
      Consultant recipient,
      String eventType,
      String title,
      String text,
      CaseHandoverRequest request) {
    if (recipient == null || recipient.getId() == null) {
      return;
    }
    Session session = request.getSession();
    runAfterCommit(
        () ->
            eventNotificationService.createEventOnce(
                deduplicationKey,
                recipient.getId(),
                eventType,
                EventNotificationService.CATEGORY_SYSTEM,
                title,
                text,
                eventNotificationService.buildCaseHandoverOfferParams(
                    session,
                    resolveConsultantName(request.getInitiatorConsultant()),
                    request.getId()),
                "/sessions/consultant/sessionView/session/"
                    + session.getId()
                    + "?caseHandoverRequestId="
                    + request.getId(),
                session.getId(),
                session.getTenantId()));
  }

  /**
   * Runs a notification after the caller's commit. Each action is isolated: one failing
   * notification must not stop the ones registered after it, since a retry of the already settled
   * request notifies nobody again.
   */
  private void runAfterCommit(Runnable action) {
    Runnable isolated =
        () -> {
          try {
            action.run();
          } catch (RuntimeException notificationFailure) {
            log.warn(
                "Case handover after-commit notification failed ({})",
                notificationFailure.getClass().getSimpleName());
          }
        };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      isolated.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            isolated.run();
          }
        });
  }

  void granted(
      CaseHandoverRequest request, String clientName, boolean handBack, String clientDescription) {
    Session session = request.getSession();
    Consultant requester = request.getRequesterConsultant();
    String requesterName = resolveConsultantName(requester);
    boolean coAccess = effectiveAccessType(request) == AccessType.CO_ACCESS;
    notifyClientOwnerChanged(
        session,
        clientName,
        handBack,
        clientDescription,
        new MatrixSessionSystemMessageService.GrantedAccessMetadata(
            request.getId(), request.getClientConsent(), effectiveAccessType(request)),
        // A takeover raises the new owner's room power level only after the commit; the card is
        // posted as that owner, so it has to follow the raise (registration order) or Matrix
        // answers 403 and the advice seeker is never told (ORISO-Frontend#2934).
        !coAccess);
    // #1010 task 1a: the explanation is counsellor-written free text that can reference case
    // content. It is no longer copied into the notification, which kept it in plaintext for good;
    // the handover-request API serves it on demand instead.
    String params =
        eventNotificationService.buildCaseHandoverParams(
            session, requesterName, request.getReasonCode(), reasonLabelOf(request), null);

    if (requester != null && requester.getId() != null) {
      eventNotificationService.createEvent(
          requester.getId(),
          "case.handover.granted",
          EventNotificationService.CATEGORY_SYSTEM,
          "Case handover completed",
          String.format(
              "You took over case #%s. Reason: %s", session.getId(), request.getReasonLabel()),
          params,
          buildConsultantSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    }

    Consultant previousConsultant = request.getPreviousConsultant();
    if (previousConsultant != null && previousConsultant.getId() != null) {
      eventNotificationService.createEvent(
          previousConsultant.getId(),
          "case.handover.granted",
          EventNotificationService.CATEGORY_SYSTEM,
          coAccess ? "Time-limited case review granted" : "Case handover completed",
          coAccess
              ? String.format(
                  "%s may read case #%s for %d minutes. Reason: %s",
                  requesterName,
                  session.getId(),
                  request.getMaxAccessDurationMinutes(),
                  reasonLabelOf(request))
              : String.format(
                  "%s took over case #%s. Reason: %s",
                  requesterName, session.getId(), reasonLabelOf(request)),
          params,
          buildConsultantSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    }
  }

  void reassigned(Session session, String clientName, boolean handBack, String clientDescription) {
    notifyClientOwnerChanged(
        session,
        clientName,
        handBack,
        clientDescription,
        new MatrixSessionSystemMessageService.GrantedAccessMetadata(
            null, null, AccessType.TAKEOVER),
        true);
  }

  /**
   * ORISO-Frontend#2934: what the advice seeker is told whenever the case owner changes: the
   * designed chat card, posted as the new owner, and the in-app event. {@code chatAfterCommit}
   * posts the card only once the owner change is committed, so a rolled-back change leaves no card;
   * the event is a row in the same transaction and rolls back with it.
   */
  private void notifyClientOwnerChanged(
      Session session,
      String clientName,
      boolean handBack,
      String clientDescription,
      MatrixSessionSystemMessageService.GrantedAccessMetadata metadata,
      boolean chatAfterCommit) {
    Runnable card =
        () ->
            postGrantedChatSystemMessage(
                session, clientName, clientDescription, metadata, handBack);
    if (chatAfterCommit) {
      runAfterCommit(card);
    } else {
      card.run();
    }
    if (session.getUser() == null || session.getUser().getUserId() == null) {
      return;
    }
    boolean coAccess = metadata.accessType() == AccessType.CO_ACCESS;
    // No name means no name: the client has its own neutral wording for an empty requesterName.
    String clientParams =
        handBack
            ? eventNotificationService.buildCaseHandBackParams(session, clientName)
            : eventNotificationService.buildCaseHandoverParams(
                session, clientName, null, null, null, null, metadata.accessType().name());
    eventNotificationService.createEvent(
        session.getUser().getUserId(),
        "case.handover.granted",
        EventNotificationService.CATEGORY_SYSTEM,
        coAccess
            ? "Time-limited case review granted"
            : handBack ? "Your counsellor is back" : "New counsellor took over your case",
        clientDescription,
        clientParams,
        buildAskerSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /**
   * Posts the designed in-chat system notification ("new counsellor took over your case") into the
   * session's Matrix room. Emission failures must never fail the handover itself.
   */
  private void postGrantedChatSystemMessage(
      Session session,
      String clientName,
      String description,
      MatrixSessionSystemMessageService.GrantedAccessMetadata metadata,
      boolean handBack) {
    try {
      if (handBack) {
        matrixSessionSystemMessageService.postCaseHandBackMessage(
            session, clientName, description, metadata);
      } else {
        matrixSessionSystemMessageService.postCaseHandoverGrantedMessage(
            session, clientName, description, metadata);
      }
    } catch (RuntimeException exception) {
      log.warn(
          "Case-handover system message could not be posted ({})",
          exception.getClass().getSimpleName());
    }
  }

  void consentRequested(
      CaseHandoverRequest request, String clientName, String title, String description) {
    Session session = request.getSession();
    boolean teamTakeover = CaseHandoverReasonCodes.isTeamTakeover(request.getReasonCode());
    // The request id remains so the advice seeker can answer the consent prompt. The configured
    // reason and counsellor-written explanation stay staff-only and are never copied into the
    // advice seeker's notification payload.
    eventNotificationService.createEvent(
        session.getUser().getUserId(),
        "case.handover.consent.requested",
        EventNotificationService.CATEGORY_SYSTEM,
        title,
        description,
        teamTakeover
            ? eventNotificationService.buildCaseHandoverTakeoverParams(
                session,
                clientName,
                request.getId(),
                request.getClientConsent() == null ? null : request.getClientConsent().name())
            : eventNotificationService.buildCaseHandoverParams(
                session,
                clientName,
                null,
                null,
                request.getId(),
                request.getClientConsent() == null ? null : request.getClientConsent().name(),
                effectiveAccessType(request).name()),
        buildAskerSessionActionPath(session) + "?caseHandoverRequestId=" + request.getId(),
        session.getId(),
        session.getTenantId());
  }

  void consentDeclined(CaseHandoverRequest request) {
    Consultant requester = request.getRequesterConsultant();
    Session session = request.getSession();
    if (requester == null || requester.getId() == null) {
      return;
    }
    eventNotificationService.createEvent(
        requester.getId(),
        "case.handover.consent.declined",
        EventNotificationService.CATEGORY_SYSTEM,
        "Case handover declined",
        String.format(
            "Client consent was declined for case #%s. Reason: %s",
            session.getId(), reasonLabelOf(request)),
        eventNotificationService.buildCaseHandoverParams(
            session,
            resolveConsultantName(requester),
            request.getReasonCode(),
            reasonLabelOf(request),
            request.getId()),
        buildConsultantSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  private String buildAskerSessionActionPath(Session session) {
    return "/sessions/user/view/session/" + session.getId();
  }

  private String buildConsultantSessionActionPath(Session session) {
    String roomRef = session.getMatrixRoomId();
    return roomRef != null
        ? "/sessions/consultant/sessionView/" + roomRef + "/" + session.getId()
        : null;
  }

  private String reasonLabelOf(CaseHandoverRequest request) {
    return CaseHandoverReasonCodes.displayLabel(request.getReasonCode(), request.getReasonLabel());
  }

  /**
   * The counsellor name for <em>staff-facing</em> handover texts (colleague events and offers). It
   * may fall back to the username. Since FE#2934 client-facing text uses {@link
   * ConsultantDisplayNameResolver#resolveClientDisplayName} and neutral descriptions instead, which
   * never show the login.
   *
   * <p>ADR-002 §2 / #1200: never the real name. This used to fall back to {@link
   * Consultant#getFullName()} whenever the public display name was blank — which is exactly the
   * population the pseudonymity rule exists to protect, so the counsellor's Matrix profile showed a
   * pseudonym while their real name sat in a chat message in the same room. {@link
   * ConsultantDisplayNameResolver} is the single place that decides which name may go there.
   */
  private String resolveConsultantName(Consultant consultant) {
    if (consultant == null) {
      return "A counsellor";
    }
    var resolved =
        consultantDisplayNameResolver.resolveMatrixDisplayName(
            consultant.getDisplayName(), consultant.getUsername());
    return resolved == null || resolved.isBlank() ? "A counsellor" : resolved;
  }
}
