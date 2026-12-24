package de.caritas.cob.userservice.api.conversation.provider;

import static de.caritas.cob.userservice.api.conversation.model.ConversationListType.REGISTERED_ENQUIRY;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static java.util.Objects.nonNull;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hibernate.validator.internal.util.CollectionHelper.asSet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.api.client.util.Lists;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.conversation.model.ConversationListType;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionData;
import de.caritas.cob.userservice.api.model.SessionData.SessionDataType;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.apache.commons.collections4.iterators.PeekingIterator;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
public class RegisteredEnquiryConversationListProviderIT {

  @Autowired
  private RegisteredEnquiryConversationListProvider registeredEnquiryConversationListProvider;

  @Autowired private SessionRepository sessionRepository;

  @Autowired private UserRepository userRepository;

  @Autowired private EntityManager entityManager;

  @MockitoBean private UserAccountService userAccountProvider;

  @BeforeEach
  public void setup() {
    Consultant consultant = mock(Consultant.class);
    ConsultantAgency consultantAgency = mock(ConsultantAgency.class);
    when(consultant.getId()).thenReturn("consultant-id");
    when(consultantAgency.getAgencyId()).thenReturn(1L);
    when(consultant.getConsultantAgencies()).thenReturn(asSet(consultantAgency));
    when(this.userAccountProvider.retrieveValidatedConsultant()).thenReturn(consultant);
  }

  @AfterEach
  public void cleanDatabase() {
    this.sessionRepository.deleteAll();
  }

  @Test
  void anUnalignedWindowOnlyHydratesTheRequestedSessions() {
    saveRegisteredSessions(23);
    entityManager.clear();
    var stats =
        entityManager
            .getEntityManagerFactory()
            .unwrap(org.hibernate.SessionFactory.class)
            .getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long before = stats.getEntityStatistics(Session.class.getName()).getLoadCount();
      var page =
          registeredEnquiryConversationListProvider.buildConversations(
              PageableListRequest.builder().offset(5).count(10).build());
      assertThat(page.getTotal(), is(23));
      assertThat(page.getSessions(), hasSize(10));
      assertThat(page.getOffset(), is(5));
      assertThat(
          stats.getEntityStatistics(Session.class.getName()).getLoadCount() - before, is(10L));
      var empty =
          registeredEnquiryConversationListProvider.buildConversations(
              PageableListRequest.builder().offset(30).count(10).build());
      assertThat(empty.getTotal(), is(23));
      assertThat(empty.getSessions(), hasSize(0));
      assertThat(
          stats.getEntityStatistics(Session.class.getName()).getLoadCount() - before, is(10L));
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  @Test
  public void
      buildConversations_Should_returnExpectedResponseDTO_When_consultantHasRegisteredEnquiries() {
    saveRegisteredSessions(10);
    PageableListRequest request = PageableListRequest.builder().count(5).offset(0).build();

    ConsultantSessionListResponseDTO responseDTO =
        this.registeredEnquiryConversationListProvider.buildConversations(request);

    assertThat(responseDTO.getCount(), is(5));
    assertThat(responseDTO.getOffset(), is(0));
    assertThat(responseDTO.getTotal(), is(10));
    assertThat(responseDTO.getSessions(), hasSize(5));
  }

  @Test
  public void buildConversations_Should_returnExpectedElements_When_paginationParamsAreAtTheEnd() {
    saveRegisteredSessions(10);
    PageableListRequest request = PageableListRequest.builder().count(3).offset(9).build();

    ConsultantSessionListResponseDTO responseDTO =
        this.registeredEnquiryConversationListProvider.buildConversations(request);

    assertThat(responseDTO.getCount(), is(1));
    assertThat(responseDTO.getOffset(), is(9));
    assertThat(responseDTO.getTotal(), is(10));
    assertThat(responseDTO.getSessions(), hasSize(1));
  }

  @Test
  public void buildConversations_Should_returnElementsInExpectedOrder() {
    saveRegisteredSessions(100);
    PageableListRequest request = PageableListRequest.builder().count(100).offset(0).build();

    ConsultantSessionListResponseDTO responseDTO =
        this.registeredEnquiryConversationListProvider.buildConversations(request);

    PeekingIterator<ConsultantSessionResponseDTO> peeker =
        new PeekingIterator<>(responseDTO.getSessions().iterator());
    while (peeker.hasNext()) {
      ConsultantSessionResponseDTO current = peeker.next();
      ConsultantSessionResponseDTO next = peeker.peek();
      if (nonNull(next)) {
        assertThat(next.getLatestMessage(), lessThanOrEqualTo(current.getLatestMessage()));
      }
    }
  }

  @Test
  public void
      buildConversations_Should_includeSessionData_When_registeredEnquiryWasReloadedDetached() {
    saveRegisteredSessionWithSessionData();
    entityManager.clear();
    PageableListRequest request = PageableListRequest.builder().count(1).offset(0).build();

    ConsultantSessionListResponseDTO responseDTO =
        this.registeredEnquiryConversationListProvider.buildConversations(request);

    Map<String, Object> sessionData = responseDTO.getSessions().get(0).getUser().getSessionData();
    assertThat(responseDTO.getCount(), is(1));
    assertThat(sessionData.get("age"), is("42"));
  }

  @Test
  public void buildConversations_Should_hideDraftsFromPagesAndTotalsUntilSubmitted() {
    saveRegisteredSessions(3);
    Session draft =
        StreamSupport.stream(sessionRepository.findAll().spliterator(), false)
            .filter(session -> session.getStatus() == SessionStatus.NEW)
            .findFirst()
            .orElseThrow();
    draft.setEnquiryMessageDate(null);
    draft = sessionRepository.save(draft);
    PageableListRequest request = PageableListRequest.builder().count(2).offset(0).build();

    ConsultantSessionListResponseDTO before =
        registeredEnquiryConversationListProvider.buildConversations(request);

    assertThat(before.getTotal(), is(2));
    assertThat(before.getCount(), is(2));
    assertThat(before.getSessions(), hasSize(2));

    draft.setEnquiryMessageDate(LocalDateTime.now());
    sessionRepository.save(draft);

    ConsultantSessionListResponseDTO after =
        registeredEnquiryConversationListProvider.buildConversations(
            PageableListRequest.builder().count(2).offset(2).build());

    assertThat(after.getTotal(), is(3));
    assertThat(after.getCount(), is(1));
    assertThat(after.getSessions(), hasSize(1));
  }

  @Test
  public void providedType_Should_return_registeredEnquiry() {
    ConversationListType conversationListType =
        this.registeredEnquiryConversationListProvider.providedType();

    assertThat(conversationListType, is(REGISTERED_ENQUIRY));
  }

  private void saveRegisteredSessions(int amount) {
    var random = new Random();
    List<Session> sessions =
        new EasyRandom().objects(Session.class, amount + 4).collect(Collectors.toList());
    User user = this.userRepository.findAll().iterator().next();
    var sessionIndex = new AtomicInteger();
    var baseDate = LocalDateTime.of(2026, 1, 1, 12, 0);
    sessions.forEach(
        session -> {
          var orderedDate = baseDate.minusDays(sessionIndex.getAndIncrement());
          session.setRegistrationType(REGISTERED);
          session.setConsultant(null);
          session.setUser(user);
          session.setId(null);
          // A random string would not fit the column; these are no direct-link sessions (#1952).
          session.setDirectLinkMedium(null);
          session.setConversationType(null);
          session.setSessionData(null);
          session.setPostcode("12345");
          // Ordinary enquiries of the agency; a random mark would move them to the topic rule.
          session.setAnonymousStyle(false);
          session.setAgencyId(1L);
          session.setStatus(SessionStatus.NEW);
          session.setConsultingTypeId(random.nextInt(127));
          session.setMainTopicId(null);
          session.setSessionTopics(Lists.newArrayList());
          session.setCreateDate(orderedDate);
          session.setEnquiryMessageDate(orderedDate);
          session.setUpdateDate(orderedDate);
        });
    sessions.get(0).setStatus(SessionStatus.INITIAL);
    sessions.get(1).setStatus(SessionStatus.IN_PROGRESS);
    sessions.get(2).setStatus(SessionStatus.DONE);
    sessions.get(3).setStatus(SessionStatus.IN_ARCHIVE);
    this.sessionRepository.saveAll(sessions);
  }

  private void saveRegisteredSessionWithSessionData() {
    User user = this.userRepository.findAll().iterator().next();
    Session session = new Session(user, 1, "12345", 1L, SessionStatus.NEW, false);
    session.setId(null);
    session.setConversationType(null);
    session.setLanguageCode(LanguageCode.de);
    session.setEnquiryMessageDate(LocalDateTime.now());
    session.setCreateDate(LocalDateTime.now());
    session.setUpdateDate(LocalDateTime.now());
    session.setMainTopicId(9L);
    session.setIsConsultantDirectlySet(false);
    session.setSessionTopics(Lists.newArrayList());
    SessionData age = new SessionData(session, SessionDataType.REGISTRATION, "age", "42");
    session.setSessionData(Arrays.asList(age));

    this.sessionRepository.save(session);
  }
}
