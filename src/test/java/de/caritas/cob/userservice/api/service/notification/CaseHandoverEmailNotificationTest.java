package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.consultingtype.ReleaseToggle;
import de.caritas.cob.userservice.api.service.consultingtype.ReleaseToggleService;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import de.caritas.cob.userservice.mailservice.generated.web.model.Dialect;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class CaseHandoverEmailNotificationTest {
  private final CaseHandoverMailSender sender = mock(CaseHandoverMailSender.class);
  private final ReleaseToggleService toggles = mock(ReleaseToggleService.class);
  private final IdentityClientConfig identity = mock(IdentityClientConfig.class);
  private final CaseHandoverEmailNotification notification =
      new CaseHandoverEmailNotification(sender, toggles, identity);
  private final TransactionTemplate transaction =
      new TransactionTemplate(new TestTransactionManager());

  @Test
  void consentUsesTheCommittedRequestAndImmutableRecipientTenantSnapshot() {
    CaseHandoverRequest request = request(Status.PENDING_CLIENT_CONSENT, AccessType.TAKEOVER);
    transaction.executeWithoutResult(
        status -> {
          notification.consentRequested(request);
          request.getSession().getUser().setEmail("later@example.test");
          request.setTenantId(99L);
          verifyNoInteractions(sender);
        });
    var sent = ArgumentCaptor.forClass(CaseHandoverEmailNotification.Mail.class);
    verify(sender).send(sent.capture());
    assertThat(sent.getValue().outcome())
        .isEqualTo(CaseHandoverEmailNotification.Outcome.CONSENT_REQUESTED);
    assertThat(sent.getValue().tenantId()).isEqualTo(40L);
    assertThat(sent.getValue().recipient()).isEqualTo("asker@example.test");
    assertThat(sent.getValue().language()).isEqualTo(LanguageCode.en);
    assertThat(sent.getValue().recipientUserId()).isEqualTo("asker-id");
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseHandoverConsentMode.class,
      names = {"OPT_OUT", "NONE"})
  void alreadyPermittedConsentModeCannotQueueMailEvenWithStalePendingStatus(
      CaseHandoverConsentMode mode) {
    var request = request(Status.PENDING_CLIENT_CONSENT, AccessType.TAKEOVER);
    request.setClientConsent(mode);
    request.setClientConsentRequired(true);
    transaction.executeWithoutResult(status -> notification.consentRequested(request));
    verifyNoInteractions(sender);
  }

  @ParameterizedTest
  @EnumSource(AccessType.class)
  void requiredTakeoverQueuesWithoutOptionalPreferencesWhileCoAccessDoesNot(AccessType type) {
    var request = request(Status.PENDING_CLIENT_CONSENT, type);
    request.getSession().getUser().setNotificationsEnabled(false);
    request
        .getSession()
        .getUser()
        .setNotificationsSettings("{\"reassignmentNotificationEnabled\":false}");
    when(toggles.isToggleEnabled(
            de.caritas.cob.userservice.api.service.consultingtype.ReleaseToggle
                .NEW_EMAIL_NOTIFICATIONS))
        .thenReturn(true);
    transaction.executeWithoutResult(status -> notification.consentRequested(request));
    if (type == AccessType.TAKEOVER) verify(sender).send(org.mockito.ArgumentMatchers.any());
    else verifyNoInteractions(sender);
  }

  // ORISO-Frontend#2714: OPT_OUT and NONE never asked the advice seeker, so this mail is the only
  // way they learn about the handover outside the app.
  @ParameterizedTest
  @EnumSource(AccessType.class)
  void optOutGrantInformsTheAdviceSeekerWithTheAccessType(AccessType type) {
    var request = request(Status.GRANTED_PENDING_CLIENT_OPTOUT, type);
    request.setClientConsent(CaseHandoverConsentMode.OPT_OUT);
    transaction.executeWithoutResult(status -> notification.clientInformed(request));
    var sent = ArgumentCaptor.forClass(CaseHandoverEmailNotification.Mail.class);
    verify(sender).send(sent.capture());
    assertThat(sent.getValue().outcome())
        .isEqualTo(CaseHandoverEmailNotification.Outcome.CLIENT_INFORMED);
    assertThat(sent.getValue().recipient()).isEqualTo("asker@example.test");
    assertThat(sent.getValue().recipientUserId()).isEqualTo("asker-id");
    assertThat(sent.getValue().accessType()).isEqualTo(type);
  }

  @ParameterizedTest
  @EnumSource(AccessType.class)
  void silentRequestsNeverQueueClientMailEvenWithAStaleStatus(AccessType type) {
    var request = request(Status.PENDING_CLIENT_CONSENT, type);
    request.setClientConsent(CaseHandoverConsentMode.SILENT);
    transaction.executeWithoutResult(
        status -> {
          notification.consentRequested(request);
          request.setStatus(Status.GRANTED);
          notification.clientInformed(request);
          request.setStatus(Status.RECLAIMED);
          notification.clientInformedOfReclaim(request);
        });
    verifyNoInteractions(sender);
  }

  @Test
  void noneGrantInformsTheAdviceSeeker() {
    var request = request(Status.GRANTED, AccessType.TAKEOVER);
    request.setClientConsent(CaseHandoverConsentMode.NONE);
    transaction.executeWithoutResult(status -> notification.clientInformed(request));
    verify(sender).send(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void grantAfterPersonalConsentDoesNotMailTheAdviceSeekerAgain() {
    var request = request(Status.GRANTED, AccessType.TAKEOVER);
    request.setClientConsent(CaseHandoverConsentMode.OPT_IN);
    var unknown = request(Status.GRANTED, AccessType.TAKEOVER);
    unknown.setId(13L);
    var pending = request(Status.PENDING_CLIENT_CONSENT, AccessType.TAKEOVER);
    pending.setId(14L);
    pending.setClientConsent(CaseHandoverConsentMode.NONE);
    transaction.executeWithoutResult(
        status -> {
          notification.clientInformed(request);
          notification.clientInformed(unknown);
          notification.clientInformed(pending);
          notification.clientInformed(null);
        });
    verifyNoInteractions(sender);
  }

  // ORISO-Frontend#2934: a reclaim mails the advice seeker under the takeover's own consent rule.
  @Test
  void reclaimOfAnOptOutOrNoneTakeoverInformsTheAdviceSeeker() {
    var optOut = request(Status.RECLAIMED, AccessType.TAKEOVER);
    optOut.setClientConsent(CaseHandoverConsentMode.OPT_OUT);
    var none = request(Status.RECLAIMED, AccessType.TAKEOVER);
    none.setId(13L);
    none.setClientConsent(CaseHandoverConsentMode.NONE);
    transaction.executeWithoutResult(
        status -> {
          notification.clientInformedOfReclaim(optOut);
          notification.clientInformedOfReclaim(none);
        });
    var sent = ArgumentCaptor.forClass(CaseHandoverEmailNotification.Mail.class);
    verify(sender, times(2)).send(sent.capture());
    assertThat(sent.getAllValues())
        .allSatisfy(
            mail -> {
              assertThat(mail.outcome())
                  .isEqualTo(CaseHandoverEmailNotification.Outcome.CLIENT_INFORMED);
              assertThat(mail.recipientUserId()).isEqualTo("asker-id");
            });
  }

  @Test
  void reclaimOfAnOptInTakeoverOrOfAnUnreclaimedRequestMailsNobody() {
    var optIn = request(Status.RECLAIMED, AccessType.TAKEOVER);
    optIn.setClientConsent(CaseHandoverConsentMode.OPT_IN);
    var stillGranted = request(Status.GRANTED, AccessType.TAKEOVER);
    stillGranted.setId(13L);
    stillGranted.setClientConsent(CaseHandoverConsentMode.NONE);
    transaction.executeWithoutResult(
        status -> {
          notification.clientInformedOfReclaim(optIn);
          notification.clientInformedOfReclaim(stillGranted);
          notification.clientInformedOfReclaim(null);
        });
    verifyNoInteractions(sender);
  }

  @Test
  void adviceSeekerWithoutUsableEmailIsInformedInAppOnly() {
    var request = request(Status.GRANTED, AccessType.TAKEOVER);
    request.setClientConsent(CaseHandoverConsentMode.NONE);
    request.getSession().getUser().setEmail(" ");
    transaction.executeWithoutResult(status -> notification.clientInformed(request));
    verifyNoInteractions(sender);
  }

  @Test
  void rolledBackTakeoverSendsNothing() {
    CaseHandoverRequest request = request(Status.PENDING_CLIENT_CONSENT, AccessType.TAKEOVER);
    transaction.executeWithoutResult(
        status -> {
          notification.consentRequested(request);
          status.setRollbackOnly();
        });
    verifyNoInteractions(sender);
  }

  @Test
  void repeatedSchedulingOfOneOutcomeSendsOnceButOtherRequestsAreIndependent() {
    CaseHandoverRequest first = request(Status.GRANTED, AccessType.TAKEOVER);
    CaseHandoverRequest second = request(Status.GRANTED, AccessType.TAKEOVER);
    second.setId(13L);
    transaction.executeWithoutResult(
        status -> {
          notification.ownershipGranted(first);
          notification.ownershipGranted(first);
          notification.ownershipGranted(second);
        });
    verify(sender, times(2)).send(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void coAccessConsentSendsButOnlyTakeoverOwnershipSends() {
    CaseHandoverRequest pendingCoAccess =
        request(Status.PENDING_CLIENT_CONSENT, AccessType.CO_ACCESS);
    CaseHandoverRequest grantedCoAccess = request(Status.GRANTED, AccessType.CO_ACCESS);
    grantedCoAccess.setId(13L);
    CaseHandoverRequest nonPendingTakeover = request(Status.GRANTED, AccessType.TAKEOVER);
    nonPendingTakeover.setId(14L);
    transaction.executeWithoutResult(
        status -> {
          notification.consentRequested(pendingCoAccess);
          notification.ownershipGranted(grantedCoAccess);
          notification.consentRequested(nonPendingTakeover);
        });
    var sent = ArgumentCaptor.forClass(CaseHandoverEmailNotification.Mail.class);
    verify(sender).send(sent.capture());
    assertThat(sent.getValue().requestId()).isEqualTo(pendingCoAccess.getId());
    assertThat(sent.getValue().outcome())
        .isEqualTo(CaseHandoverEmailNotification.Outcome.CONSENT_REQUESTED);
    assertThat(sent.getValue().accessType()).isEqualTo(AccessType.CO_ACCESS);
    verifyNoMoreInteractions(sender);
  }

  @Test
  void grantedMailTargetsTheIncomingConsultantOnly() {
    CaseHandoverRequest request = request(Status.GRANTED, AccessType.TAKEOVER);
    transaction.executeWithoutResult(status -> notification.ownershipGranted(request));
    var sent = ArgumentCaptor.forClass(CaseHandoverEmailNotification.Mail.class);
    verify(sender).send(sent.capture());
    assertThat(sent.getValue().outcome()).isEqualTo(CaseHandoverEmailNotification.Outcome.GRANTED);
    assertThat(sent.getValue().recipient()).isEqualTo("incoming@example.test");
    assertThat(sent.getValue().dialect()).isEqualTo(Dialect.INFORMAL);
  }

  @Test
  void mismatchedTenantCannotQueueMail() {
    CaseHandoverRequest request = request(Status.GRANTED, AccessType.TAKEOVER);
    request.setTenantId(41L);
    transaction.executeWithoutResult(
        status ->
            assertThatThrownBy(() -> notification.ownershipGranted(request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("matching tenant"));
    verifyNoInteractions(sender);
  }

  @Test
  void noTransactionCannotSendMailForAnUncommittedRequest() {
    assertThatThrownBy(
            () ->
                notification.consentRequested(
                    request(Status.PENDING_CLIENT_CONSENT, AccessType.TAKEOVER)))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(sender);
  }

  @Test
  void dispatchFailureCannotTurnACommittedTakeoverIntoAnErrorResponse() {
    doThrow(new IllegalStateException("provider response contains case details"))
        .when(sender)
        .send(org.mockito.ArgumentMatchers.any());
    transaction.executeWithoutResult(
        status -> notification.ownershipGranted(request(Status.GRANTED, AccessType.TAKEOVER)));
    verify(sender).send(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void incomingConsultantOptOutAfterCommitPreventsDelayedGrantEmail() {
    var request = request(Status.GRANTED, AccessType.TAKEOVER);
    request.getRequesterConsultant().setTenantId(40L);
    request.getSession().setConsultant(request.getRequesterConsultant());
    request.getRequesterConsultant().setNotificationsEnabled(true);
    request
        .getRequesterConsultant()
        .setNotificationsSettings("{\"reassignmentNotificationEnabled\":true}");
    when(toggles.isToggleEnabled(ReleaseToggle.NEW_EMAIL_NOTIFICATIONS)).thenReturn(true);
    transaction.executeWithoutResult(status -> notification.ownershipGranted(request));
    var queued = ArgumentCaptor.forClass(CaseHandoverEmailNotification.Mail.class);
    verify(sender).send(queued.capture());

    var routes = mock(TenantSystemEmailRouteService.class);
    var delivery = mock(TenantSystemEmailDelivery.class);
    var tenants = mock(TenantService.class);
    var urls = mock(TenantTemplateSupplier.class);
    var composer = mock(CaseHandoverMailComposer.class);
    var route =
        new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.PLATFORM, null);
    var tenant = new RestrictedTenantDTO().id(40L);
    when(routes.resolve(40L)).thenReturn(Optional.of(route));
    when(tenants.getRestrictedTenantDataFresh(40L)).thenReturn(tenant);
    when(urls.getTenantBaseUrl(tenant)).thenReturn("https://tenant.example.test");
    when(composer.compose(queued.getValue(), "https://tenant.example.test"))
        .thenReturn(new OrisoEmailRenderer.RenderedEmail("Notice", "<p>Sign in</p>", "Sign in"));
    var requests = mock(CaseHandoverRequestRepository.class);
    when(requests.findById(12L)).thenReturn(Optional.of(request));
    var sessions = mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class);
    when(sessions.findById(77L)).thenReturn(Optional.of(request.getSession()));
    var identities =
        mock(de.caritas.cob.userservice.api.port.out.IdentityAccountStatusLookup.class);
    when(identities.findEnabledById("incoming-id")).thenReturn(Optional.of(true));
    var accounts =
        new NotificationAccountEligibility(mock(AccountInactivityService.class), identities);
    var delayedSender =
        new CaseHandoverMailSender(
            routes,
            delivery,
            tenants,
            urls,
            composer,
            new CaseHandoverGrantedMailEligibility(requests, toggles, accounts),
            new CaseHandoverRequiredConsentMailEligibility(requests, accounts),
            sessions,
            toggles);

    when(delivery.sendConfirmed(
            org.mockito.ArgumentMatchers.eq(40L),
            org.mockito.ArgumentMatchers.eq(route),
            org.mockito.ArgumentMatchers.eq(TenantSystemEmailDelivery.Purpose.HANDOVER_CONFIRMED),
            org.mockito.ArgumentMatchers.eq("incoming@example.test"),
            org.mockito.ArgumentMatchers.any()))
        .thenReturn(true);
    delayedSender.send(queued.getValue());
    verify(delivery)
        .sendConfirmed(
            org.mockito.ArgumentMatchers.eq(40L),
            org.mockito.ArgumentMatchers.eq(route),
            org.mockito.ArgumentMatchers.eq(TenantSystemEmailDelivery.Purpose.HANDOVER_CONFIRMED),
            org.mockito.ArgumentMatchers.eq("incoming@example.test"),
            org.mockito.ArgumentMatchers.any());
    org.mockito.Mockito.clearInvocations(delivery);

    request.getRequesterConsultant().setNotificationsEnabled(false);
    delayedSender.send(queued.getValue());

    verifyNoInteractions(delivery);
  }

  private CaseHandoverRequest request(Status status, AccessType type) {
    User asker =
        User.builder()
            .userId("asker-id")
            .username("asker")
            .email("asker@example.test")
            .languageCode(LanguageCode.en)
            .build();
    Consultant incoming =
        Consultant.builder()
            .id("incoming-id")
            .username("incoming")
            .firstName("Incoming")
            .lastName("Counsellor")
            .email("incoming@example.test")
            .languageCode(LanguageCode.de)
            .status(de.caritas.cob.userservice.api.model.ConsultantStatus.IN_PROGRESS)
            .build();
    Session session =
        Session.builder()
            .id(77L)
            .tenantId(40L)
            .matrixRoomId("!room:example.test")
            .user(asker)
            .registrationType(Session.RegistrationType.REGISTERED)
            .postcode("12345")
            .status(Session.SessionStatus.IN_PROGRESS)
            .build();
    return CaseHandoverRequest.builder()
        .id(12L)
        .tenantId(40L)
        .session(session)
        .requesterConsultant(incoming)
        .status(status)
        .clientConsentRequired(status == Status.PENDING_CLIENT_CONSENT)
        .accessType(type)
        .build();
  }

  private static final class TestTransactionManager extends AbstractPlatformTransactionManager {
    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {}

    @Override
    protected void doCommit(DefaultTransactionStatus status) {}

    @Override
    protected void doRollback(DefaultTransactionStatus status) {}
  }
}
