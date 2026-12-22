package de.caritas.cob.userservice.api.conversation.service;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.conversation.provider.LiveChatQueuePresence;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.RegisteredEnquiryCounts;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.CannotCreateTransactionException;

class EnquiryReaderTest {
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final ConsultantTopicRepository topics = mock(ConsultantTopicRepository.class);
  private final UserAccountService accounts = mock(UserAccountService.class);
  private final Consultant viewer = mock(Consultant.class);
  private final EnquiryReader enquiries =
      new EnquiryReader(
          sessions,
          topics,
          new LiveChatQueuePresence(15, 15),
          de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted(),
          accounts);
  private static final Set<Long> TOPICS = Set.of(11L, 22L);
  private static final Set<Long> AGENCIES = Set.of(7L, 8L);

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenant(83L);
    when(viewer.getId()).thenReturn("consultant");
    when(viewer.getConsultantAgencies()).thenReturn(Set.of(link(7), link(8)));
    when(accounts.retrieveValidatedConsultant()).thenReturn(viewer);
    when(topics.findTopicIdsByConsultantId("consultant")).thenReturn(List.of(11L, 22L, 11L));
  }

  private static ConsultantAgency link(long id) {
    return ConsultantAgency.builder().id(id).agencyId(id).build();
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void theBadgeUsesOneScopeLookupAndTwoScalarQueriesWithSeparateTenantBoundaries() {
    when(sessions.countRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), any(), eq(ANONYMOUS)))
        .thenAnswer(
            call -> {
              assertThat(TenantContext.getCurrentTenant()).isEqualTo(83L);
              return new RegisteredEnquiryCounts(4, 1);
            });
    when(sessions.countAnonymousEnquiries(eq(TOPICS), eq(NEW), any(), eq(ANONYMOUS)))
        .thenAnswer(
            call -> {
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              return 2L;
            });
    var counts = enquiries.currentCounts();
    assertThat(counts.getRegistered().getAvailable()).isTrue();
    assertThat(counts.getRegistered().getCount().get()).isEqualTo(4L);
    assertThat(counts.getAnonymous().getAvailable()).isTrue();
    assertThat(counts.getAnonymous().getCount().get()).isEqualTo(2L);
    assertThat(counts.getUniqueCount().get()).isEqualTo(5L);
    verify(accounts).retrieveValidatedConsultant();
    verify(topics).findTopicIdsByConsultantId("consultant");
    verify(sessions).countRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), any(), eq(ANONYMOUS));
    verify(sessions).countAnonymousEnquiries(eq(TOPICS), eq(NEW), any(), eq(ANONYMOUS));
    verifyNoMoreInteractions(sessions, topics, accounts);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(83L);
  }

  @Test
  void aDepartureBetweenCountsCannotSubtractFromTheStillKnownFeed() {
    when(sessions.countRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), any(), eq(ANONYMOUS)))
        .thenReturn(new RegisteredEnquiryCounts(3, 2));
    when(sessions.countAnonymousEnquiries(eq(TOPICS), eq(NEW), any(), eq(ANONYMOUS)))
        .thenReturn(1L);
    assertThat(enquiries.currentCounts().getUniqueCount().get()).isEqualTo(3L);
  }

  @Test
  void theRegisteredPageBindsTheExactRangeAndBothScopesTogether() {
    var range = ArgumentCaptor.forClass(Pageable.class);
    when(sessions.findRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), range.capture()))
        .thenReturn(Page.empty());
    enquiries.registeredPage(viewer, PageableListRequest.builder().offset(5).count(10).build());
    assertThat(range.getValue().getOffset()).isEqualTo(5L);
    assertThat(range.getValue().getPageSize()).isEqualTo(10);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(83L);
  }

  @Test
  void noScopeGivesTwoReliableZeroesWithoutReadingSessions() {
    when(viewer.getConsultantAgencies()).thenReturn(null);
    when(topics.findTopicIdsByConsultantId("consultant")).thenReturn(List.of());
    var result = enquiries.currentCounts();
    assertThat(result.getRegistered().getAvailable()).isTrue();
    assertThat(result.getRegistered().getCount().get()).isZero();
    assertThat(result.getAnonymous().getAvailable()).isTrue();
    assertThat(result.getAnonymous().getCount().get()).isZero();
    assertThat(
            enquiries.registeredPage(
                viewer, PageableListRequest.builder().offset(1).count(10).build()))
        .isEmpty();
    verifyNoInteractions(sessions);
  }

  @Test
  void aFailedAnonymousQueryIsUnavailableAndRestoresTheConsultantsTenant() {
    when(sessions.countRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), any(), eq(ANONYMOUS)))
        .thenReturn(new RegisteredEnquiryCounts(3, 1));
    when(sessions.countAnonymousEnquiries(anySet(), any(), any(), any()))
        .thenThrow(new CannotCreateTransactionException("synthetic"));
    var result = enquiries.currentCounts();
    assertThat(result.getRegistered().getCount().get()).isEqualTo(3L);
    assertThat(result.getAnonymous().getAvailable()).isFalse();
    assertThat(result.getUniqueCount().orElse(null)).isNull();
    assertThat(result.getAnonymous().getCount().orElse(null)).isNull();
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(83L);
  }

  @Test
  void aFailedRegisteredQueryDoesNotHideTheAnonymousCount() {
    when(sessions.countRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), any(), eq(ANONYMOUS)))
        .thenThrow(new DataAccessResourceFailureException("synthetic"));
    when(sessions.countAnonymousEnquiries(anySet(), any(), any(), any())).thenReturn(1L);
    var result = enquiries.currentCounts();
    assertThat(result.getRegistered().getAvailable()).isFalse();
    assertThat(result.getUniqueCount().orElse(null)).isNull();
    assertThat(result.getRegistered().getCount().orElse(null)).isNull();
    assertThat(result.getAnonymous().getCount().get()).isEqualTo(1L);
  }

  @Test
  void aFailureOfBothCountsIsAnOutage() {
    when(sessions.countRegisteredEnquiries(eq(AGENCIES), eq(TOPICS), any(), eq(ANONYMOUS)))
        .thenThrow(new DataAccessResourceFailureException("synthetic"));
    when(sessions.countAnonymousEnquiries(anySet(), any(), any(), any()))
        .thenThrow(new CannotCreateTransactionException("synthetic"));
    assertThatThrownBy(enquiries::currentCounts).isInstanceOf(ServiceUnavailableException.class);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(83L);
  }

  @Test
  void aSharedLookupFailureNeverRunsAnUnscopedQuery() {
    when(topics.findTopicIdsByConsultantId("consultant"))
        .thenThrow(new DataAccessResourceFailureException("synthetic"));
    assertThatThrownBy(enquiries::currentCounts).isInstanceOf(ServiceUnavailableException.class);
    verifyNoInteractions(sessions);
  }

  @Test
  void aRejectedAccountRemainsForbidden() {
    when(accounts.retrieveValidatedConsultant()).thenThrow(new ForbiddenException("synthetic"));
    assertThatThrownBy(enquiries::currentCounts).isInstanceOf(ForbiddenException.class);
    verifyNoInteractions(sessions, topics);
  }
}
