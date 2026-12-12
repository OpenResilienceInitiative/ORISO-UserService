package de.caritas.cob.userservice.api.conversation.facade;

import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.assignsession.AssignEnquiryFacade;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Facade to encapsulate necessary steps to accept an anonymous enquiry. */
@Service
@RequiredArgsConstructor
public class AcceptAnonymousEnquiryFacade {

  private final @NonNull AssignEnquiryFacade assignEnquiryFacade;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull LiveChatAccountClaimService claims;
  private final @NonNull UserAccountService userAccountProvider;

  /**
   * Accepts the anonymous enquiry with the given session id and assigns the session to the current
   * authenticated consultant.
   *
   * <p>#774: anonymous Live Chat enquiries are deliberately cross-tenant — the asker's session
   * lives in its own tenant while the accepting consultant is in another (the queue makes them
   * visible across tenants). The assignment therefore runs with the Hibernate tenant filter
   * disabled (technical context), the same mechanism {@link
   * de.caritas.cob.userservice.api.conversation.provider.AnonymousEnquiryConversationListProvider}
   * uses to list them. Without it {@code findByIdForUpdate} cannot find the cross-tenant session
   * and the accept fails with 404. The caller's tenant is always restored afterwards so no other
   * work in the request leaks.
   *
   * @param sessionId the id of the anonymous session
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void acceptAnonymousEnquiry(Long sessionId) {
    var callerTenant = TenantContext.getCurrentTenant();
    try {
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);

      // Share the guest lock with expiry, and check its committed claim before accepting.
      // Resolve only the guest ID first so there is no stale Session in the persistence context.
      var session =
          sessionRepository
              .findUserIdBySessionId(sessionId)
              .flatMap(userRepository::findByUserIdForUpdate)
              .filter(guest -> !claims.hasCleanupStarted(guest.getUserId()))
              .flatMap(guest -> sessionRepository.findByIdForUpdate(sessionId))
              .orElseThrow(
                  () -> new NotFoundException("Session with id %s does not exist", sessionId));

      var consultant = this.userAccountProvider.retrieveValidatedConsultant();
      this.assignEnquiryFacade.assignAnonymousEnquiry(session, consultant);
    } finally {
      if (callerTenant == null) {
        TenantContext.clear();
      } else {
        TenantContext.setCurrentTenant(callerTenant);
      }
    }
  }
}
