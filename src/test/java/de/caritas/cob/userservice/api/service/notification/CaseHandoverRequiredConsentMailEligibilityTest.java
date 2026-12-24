package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CaseHandoverRequiredConsentMailEligibilityTest {

  private static final long REGISTERED_WITH = 7L;
  private static final long COUNSELLED_BY = 8L;

  private final CaseHandoverRequestRepository requests = mock(CaseHandoverRequestRepository.class);
  private final NotificationAccountEligibility accounts =
      mock(NotificationAccountEligibility.class);
  private final CaseHandoverRequiredConsentMailEligibility eligibility =
      new CaseHandoverRequiredConsentMailEligibility(requests, accounts);

  /** ORISO-Frontend#3066: consent is asked for the conversation, wherever the account belongs. */
  @Test
  void theAdviceSeekerIsAskedInTheTenantOfTheConversation() {
    givenRequest(COUNSELLED_BY, COUNSELLED_BY);

    assertThat(eligibility.isEligible(mail(COUNSELLED_BY))).isTrue();
  }

  @Test
  void aMailOfAnotherTenantThanTheConversationsIsNotSent() {
    givenRequest(COUNSELLED_BY, COUNSELLED_BY);
    assertThat(eligibility.isEligible(mail(REGISTERED_WITH))).isFalse();

    givenRequest(REGISTERED_WITH, COUNSELLED_BY);
    assertThat(eligibility.isEligible(mail(REGISTERED_WITH))).isFalse();
  }

  private void givenRequest(long requestTenant, long sessionTenant) {
    var seeker = new User();
    seeker.setUserId("seeker");
    seeker.setEmail("seeker@example.test");
    seeker.setTenantId(REGISTERED_WITH);
    var session = new Session();
    session.setId(5L);
    session.setTenantId(sessionTenant);
    session.setMatrixRoomId("!room:example.test");
    session.setUser(seeker);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    var request = new CaseHandoverRequest();
    request.setId(3L);
    request.setTenantId(requestTenant);
    request.setSession(session);
    request.setAccessType(CaseHandoverRequest.AccessType.TAKEOVER);
    request.setStatus(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);
    request.setClientConsent(CaseHandoverConsentMode.OPT_IN);
    when(requests.findById(3L)).thenReturn(Optional.of(request));
    when(accounts.allows("seeker")).thenReturn(true);
  }

  private static CaseHandoverEmailNotification.Mail mail(long tenant) {
    return new CaseHandoverEmailNotification.Mail(
        3L,
        5L,
        "!room:example.test",
        CaseHandoverEmailNotification.Outcome.CONSENT_REQUESTED,
        tenant,
        "seeker@example.test",
        LanguageCode.de,
        null,
        "seeker");
  }
}
