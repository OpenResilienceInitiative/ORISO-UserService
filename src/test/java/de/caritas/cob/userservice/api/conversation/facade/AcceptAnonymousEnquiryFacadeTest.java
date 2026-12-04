package de.caritas.cob.userservice.api.conversation.facade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.assignsession.AssignEnquiryFacade;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AcceptAnonymousEnquiryFacadeTest {

  @InjectMocks private AcceptAnonymousEnquiryFacade acceptAnonymousEnquiryFacade;

  @Mock private AssignEnquiryFacade assignEnquiryFacade;

  @Mock private SessionRepository sessionRepository;

  @Mock private UserRepository userRepository;
  @Mock private LiveChatAccountClaimService claims;

  @Mock private UserAccountService userAccountService;

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void
      acceptAnonymousEnquiry_Should_loadSessionCrossTenant_And_restoreCallerTenant_When_multiTenant() {
    TenantContext.setCurrentTenant(5L);
    Session session = new EasyRandom().nextObject(Session.class);
    var tenantDuringLoad = new AtomicReference<Long>();
    resolveGuest(session);
    when(sessionRepository.findByIdForUpdate(session.getId()))
        .thenAnswer(
            invocation -> {
              tenantDuringLoad.set(TenantContext.getCurrentTenant());
              return Optional.of(session);
            });

    this.acceptAnonymousEnquiryFacade.acceptAnonymousEnquiry(session.getId());

    // The cross-tenant session is loaded with the tenant filter disabled (technical tenant)...
    assertEquals(TenantContext.TECHNICAL_TENANT_ID, tenantDuringLoad.get());
    // ...and the caller's tenant is restored afterwards so nothing else in the request leaks.
    assertEquals(5L, TenantContext.getCurrentTenant());
  }

  @Test
  void acceptAnonymousEnquiry_Should_useServicesCorrectly_When_sessionExists() {
    Session session = new EasyRandom().nextObject(Session.class);
    resolveGuest(session);
    when(sessionRepository.findByIdForUpdate(session.getId())).thenReturn(Optional.of(session));

    this.acceptAnonymousEnquiryFacade.acceptAnonymousEnquiry(session.getId());

    var locks = inOrder(sessionRepository, userRepository, claims, assignEnquiryFacade);
    locks.verify(sessionRepository).findUserIdBySessionId(session.getId());
    locks.verify(userRepository).findByUserIdForUpdate("guest");
    locks.verify(claims).hasCleanupStarted("guest");
    locks.verify(sessionRepository).findByIdForUpdate(session.getId());
    locks.verify(assignEnquiryFacade).assignAnonymousEnquiry(eq(session), any());
    verify(userAccountService, times(1)).retrieveValidatedConsultant();
  }

  @Test
  void doesNotStartAssignmentWhenQueueCleanupHasRemovedTheGuest() {
    when(sessionRepository.findUserIdBySessionId(1L)).thenReturn(Optional.of("guest"));
    when(userRepository.findByUserIdForUpdate("guest")).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class, () -> acceptAnonymousEnquiryFacade.acceptAnonymousEnquiry(1L));
    verify(sessionRepository, never()).findByIdForUpdate(1L);
    verify(assignEnquiryFacade, never()).assignAnonymousEnquiry(any(), any());
  }

  @Test
  void doesNotStartAssignmentWhenCommittedCleanupStillHasAWaitingSession() {
    var guest = new User();
    guest.setUserId("guest");
    when(sessionRepository.findUserIdBySessionId(1L)).thenReturn(Optional.of("guest"));
    when(userRepository.findByUserIdForUpdate("guest")).thenReturn(Optional.of(guest));
    when(claims.hasCleanupStarted("guest")).thenReturn(true);

    assertThrows(
        NotFoundException.class, () -> acceptAnonymousEnquiryFacade.acceptAnonymousEnquiry(1L));
    verify(sessionRepository, never()).findByIdForUpdate(1L);
    verify(assignEnquiryFacade, never()).assignAnonymousEnquiry(any(), any());
  }

  private void resolveGuest(Session session) {
    when(sessionRepository.findUserIdBySessionId(session.getId())).thenReturn(Optional.of("guest"));
    var guest = new User();
    guest.setUserId("guest");
    when(userRepository.findByUserIdForUpdate("guest")).thenReturn(Optional.of(guest));
  }

  @Test
  void acceptAnonymousEnquiry_Should_throwNotFoundException_When_sessionDoesNotExist() {
    assertThrows(
        NotFoundException.class,
        () -> {
          this.acceptAnonymousEnquiryFacade.acceptAnonymousEnquiry(1L);
        });
  }
}
