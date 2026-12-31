package de.caritas.cob.userservice.api.service.notification;

import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Rechecks required personal consent without redirecting the committed recipient snapshot. */
@Service
@RequiredArgsConstructor
public class CaseHandoverRequiredConsentMailEligibility {
  private final @NonNull CaseHandoverRequestRepository requests;
  private final @NonNull NotificationAccountEligibility accounts;

  @Transactional(readOnly = true)
  public boolean isEligible(CaseHandoverEmailNotification.Mail mail) {
    var request = requests.findById(mail.requestId()).orElse(null);
    if (request == null
        || !Objects.equals(request.getId(), mail.requestId())
        || !Objects.equals(request.getTenantId(), mail.tenantId())
        || !requiresPersonalConsent(request)) return false;
    var session = request.getSession();
    if (session == null
        || session.getStatus()
            == de.caritas.cob.userservice.api.model.Session.SessionStatus.REJECTED
        || !Objects.equals(session.getId(), mail.sessionId())
        || !Objects.equals(session.getTenantId(), mail.tenantId())
        || !Objects.equals(session.getMatrixRoomId(), mail.matrixRoomId())) return false;
    // Asked for the conversation; the account may be registered with another Träger
    // (ORISO-Frontend#3066).
    var recipient = session.getUser();
    if (recipient == null
        || recipient.getDeleteDate() != null
        || mail.recipientUserId() == null
        || mail.recipientUserId().isBlank()
        || !Objects.equals(recipient.getUserId(), mail.recipientUserId())
        || mail.recipient() == null
        || mail.recipient().isBlank()
        || !Objects.equals(recipient.getEmail(), mail.recipient())) return false;
    var currentOwner = session.getConsultant();
    var originalOwner = request.getPreviousConsultant();
    if (!Objects.equals(
        currentOwner == null ? null : currentOwner.getId(),
        originalOwner == null ? null : originalOwner.getId())) return false;
    // Same lifecycle and identity rule as every other notification recipient.
    return accounts.allows(recipient.getUserId());
  }

  static boolean requiresPersonalConsent(CaseHandoverRequest request) {
    return request != null
        && request.getAccessType() == CaseHandoverRequest.AccessType.TAKEOVER
        && request.getStatus() == CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT
        && (request.getClientConsent() == CaseHandoverConsentMode.OPT_IN
            || (request.getClientConsent() == null
                && Boolean.TRUE.equals(request.getClientConsentRequired())));
  }
}
