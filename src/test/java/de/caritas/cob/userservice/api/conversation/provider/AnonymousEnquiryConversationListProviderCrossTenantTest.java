package de.caritas.cob.userservice.api.conversation.provider;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.conversation.service.EnquiryReader;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionEnricher;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

/**
 * The anonymous Live Chat queue is topic-bound and deliberately cross-agency AND cross-tenant: any
 * consultant assigned to a topic sees anonymous enquiries for that topic regardless of the asker's
 * tenant. Tenant isolation on Session queries is enforced by {@code TenantAspect}, which enables
 * the Hibernate {@code tenantFilter} for the current tenant and disables it only in technical
 * context. These tests pin that the topic-only queue query runs in technical context (filter off)
 * and that the caller's tenant is restored afterwards — and that no AgencyService lookup happens.
 */
@ExtendWith(MockitoExtension.class)
class AnonymousEnquiryConversationListProviderCrossTenantTest {

  private static final Long CONSULTANT_TENANT = 83L;

  @Mock private UserAccountService userAccountProvider;
  @Mock private SessionRepository sessionRepository;
  @Mock private ConsultantSessionEnricher consultantSessionEnricher;
  @Mock private ConsultantTopicRepository consultantTopicRepository;
  @Mock private LiveChatAcceptance acceptance;

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  private AnonymousEnquiryConversationListProvider newProvider() {
    var provider =
        new AnonymousEnquiryConversationListProvider(
            userAccountProvider,
            new EnquiryReader(
                sessionRepository,
                consultantTopicRepository,
                new LiveChatQueuePresence(60, 15),
                de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted(),
                userAccountProvider),
            consultantSessionEnricher,
            acceptance);
    return provider;
  }

  private Consultant consultant() {
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    lenient().when(consultant.getId()).thenReturn("consultant-83");
    return consultant;
  }

  @Test
  void anonymousFeedUsesAnExactRowOffsetEvenWhenItDoesNotAlignWithPageSize() {
    var consultant = consultant();
    when(userAccountProvider.retrieveValidatedConsultant()).thenReturn(consultant);
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-83"))
        .thenReturn(List.of(11L));
    when(sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            anySet(), any(), any(), any(), any(Pageable.class)))
        .thenAnswer(
            call -> {
              var page = call.<Pageable>getArgument(4);
              assertThat(page.getOffset()).isEqualTo(5L);
              assertThat(page.getPageSize()).isEqualTo(10);
              return new PageImpl<Session>(List.of(), page, 23);
            });
    var page =
        newProvider().buildConversations(PageableListRequest.builder().count(10).offset(5).build());
    assertThat(page.getTotal()).isEqualTo(23);
    assertThat(page.getOffset()).isEqualTo(5);
  }

  @Test
  void buildConversations_Should_runTopicQueueQueryCrossTenant_And_restoreTenant() {
    TenantContext.setCurrentTenant(CONSULTANT_TENANT);
    var consultant = consultant();
    when(userAccountProvider.retrieveValidatedConsultant()).thenReturn(consultant);
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-83"))
        .thenReturn(List.of(11L));

    var tenantDuringQuery = new AtomicReference<Long>();
    when(sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            anySet(), any(), any(), any(), any(Pageable.class)))
        .thenAnswer(
            invocation -> {
              tenantDuringQuery.set(TenantContext.getCurrentTenant());
              return new PageImpl<Session>(List.of());
            });

    newProvider().buildConversations(PageableListRequest.builder().count(5).offset(0).build());

    assertThat(tenantDuringQuery.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(CONSULTANT_TENANT);
  }

  @Test
  void buildConversations_Should_notAddSupervisionMarkersBecauseLiveChatIsOutOfScope() {
    var consultant = consultant();
    var session =
        Session.builder()
            .id(91L)
            .registrationType(Session.RegistrationType.ANONYMOUS)
            .postcode("12345")
            .languageCode(LanguageCode.de)
            .status(Session.SessionStatus.NEW)
            .teamSession(false)
            .build();
    when(userAccountProvider.retrieveValidatedConsultant()).thenReturn(consultant);
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-83"))
        .thenReturn(List.of(11L));
    when(sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            anySet(), any(), any(), any(), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(session)));

    var response =
        newProvider().buildConversations(PageableListRequest.builder().count(5).offset(0).build());

    assertThat(response.getSessions()).hasSize(1);
    // ORISO-Frontend#3138: each card says when this counsellor could not accept it.
    verify(acceptance).markBlocked(response.getSessions(), "consultant-83");
    assertThat(response.getSessions().getFirst().getSession().getSupervision()).isNull();
  }

  @Test
  void buildConversations_Should_holdPlacesForTheConfiguredTime_andSayWhoIsAsleep() {
    var consultant = consultant();
    var now = nowInUtc();
    var asleep = waiting(92L, now.minusMinutes(10));
    var awake = waiting(93L, now.minusSeconds(2));
    when(userAccountProvider.retrieveValidatedConsultant()).thenReturn(consultant);
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-83"))
        .thenReturn(List.of(11L));
    var cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    when(sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            anySet(), any(), cutoff.capture(), any(), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(asleep, awake)));

    var sessions =
        newProvider()
            .buildConversations(PageableListRequest.builder().count(5).offset(0).build())
            .getSessions();

    // The same 60 minutes the presence counts down from, so a place never vanishes early.
    assertThat(cutoff.getValue()).isCloseTo(now.minusMinutes(60), within(2, ChronoUnit.SECONDS));
    assertThat(sessions.get(0).getQueuePresence().getAsleep()).isTrue();
    assertThat(sessions.get(0).getQueuePresence().getSecondsUntilRemoved())
        .isBetween(50 * 60 - 2, 50 * 60);
    assertThat(sessions.get(1).getQueuePresence().getAsleep()).isFalse();
  }

  private static Session waiting(long id, LocalDateTime lastSeen) {
    var session =
        Session.builder()
            .id(id)
            .registrationType(Session.RegistrationType.ANONYMOUS)
            .postcode("12345")
            .languageCode(LanguageCode.de)
            .status(Session.SessionStatus.NEW)
            .teamSession(false)
            .build();
    session.setUpdateDate(lastSeen);
    return session;
  }

  @Test
  void buildConversations_Should_returnEmpty_When_consultantHasNoTopics() {
    TenantContext.setCurrentTenant(CONSULTANT_TENANT);
    var consultant = consultant();
    when(userAccountProvider.retrieveValidatedConsultant()).thenReturn(consultant);
    when(consultantTopicRepository.findTopicIdsByConsultantId("consultant-83"))
        .thenReturn(List.of());

    var response =
        newProvider().buildConversations(PageableListRequest.builder().count(5).offset(0).build());

    assertThat(response.getSessions()).isEmpty();
    // A consultant without a topic assignment triggers no visibility query at all.
    verify(sessionRepository, never())
        .findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            anySet(), any(), any(), any(), any(Pageable.class));
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(CONSULTANT_TENANT);
  }
}
