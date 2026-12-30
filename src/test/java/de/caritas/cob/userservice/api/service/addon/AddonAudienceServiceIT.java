package de.caritas.cob.userservice.api.service.addon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.agencyadminserivce.generated.ApiClient;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.AdminAgencyControllerApi;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminFullResponseDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminResponseDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminResponseDTO.CounsellingRelationsEnum;
import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.config.apiclient.AgencyAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.AgencyFilter;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Range;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Registration;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Usage;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

/** Against the database, with a tenant of its own so the seeded users do not count. */
@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional
class AddonAudienceServiceIT {

  private static final Long TENANT = 9471L;
  private static final Long OTHER_TENANT = 9472L;
  private static final Instant DAY = Instant.parse("2026-11-20T00:00:00Z");
  private static final Instant NEXT_DAY = Instant.parse("2026-11-21T00:00:00Z");

  @Autowired private AddonAudienceService service;
  @Autowired private EntityManager entityManager;
  @MockitoBean private TopicService topicService;
  @MockitoBean private AgencyService agencyService;
  @MockitoBean private AgencyAdminServiceApiControllerFactory agencyAdminApi;

  @Value("${identity.email-dummy-suffix}")
  private String emailDummySuffix;

  @BeforeEach
  void technicalCall() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void findsAskersOfTheTenantInUse() {
    asker("aud-1", user -> {});
    asker("aud-other", user -> user.setTenantId(OTHER_TENANT));
    asker("aud-deleted", user -> user.setDeleteDate(LocalDateTime.now()));
    asker("aud-guest", user -> user.setTemporaryAccount(true));
    asker("aud-read-only", user -> user.setDeletionLifecycleState(otherThanActive()));

    var found = find("asker", q -> {});

    assertThat(found.userIds()).containsExactly("aud-1");
    assertThat(found.total()).isEqualTo(1);
    assertThat(found.next()).isNull();
  }

  @Test
  void takesThePeriodOfTheEnquiryFromInclusiveUntilExclusive() {
    session(asker("aud-before"), s -> s.setEnquiryMessageDate(utc(DAY).minusSeconds(1)));
    session(asker("aud-first"), s -> s.setEnquiryMessageDate(utc(DAY)));
    session(asker("aud-last"), s -> s.setEnquiryMessageDate(utc(NEXT_DAY).minusSeconds(1)));
    session(asker("aud-after"), s -> s.setEnquiryMessageDate(utc(NEXT_DAY)));
    session(asker("aud-never"), s -> s.setEnquiryMessageDate(null));

    var found = find("asker", q -> q.enquiry(DAY, NEXT_DAY));

    assertThat(found.userIds()).containsExactly("aud-first", "aud-last");
  }

  @Test
  void wantsAgencyEnquiryAndAcceptanceInTheSameSession() {
    var match = asker("aud-match");
    session(match, s -> accepted(s, 3L, DAY));
    session(match, s -> accepted(s, 3L, DAY));
    var mixed = asker("aud-mixed");
    session(mixed, s -> accepted(s, 4L, DAY));
    session(mixed, s -> s.setAgencyId(3L));

    var found = find("asker", q -> q.enquiry(DAY, NEXT_DAY).agencies(List.of(3L)).accepted(true));

    assertThat(found.userIds()).containsExactly("aud-match");
    assertThat(found.total()).isEqualTo(1);
  }

  @Test
  void tellsAcceptedFromWaitingEnquiries() {
    session(asker("aud-new"), s -> s.setStatus(SessionStatus.NEW));
    session(asker("aud-running"), s -> s.setStatus(SessionStatus.IN_PROGRESS));
    session(asker("aud-archived"), s -> s.setStatus(SessionStatus.IN_ARCHIVE));
    session(
        asker("aud-live-chat"),
        s -> {
          s.setStatus(SessionStatus.IN_PROGRESS);
          s.setRegistrationType(RegistrationType.ANONYMOUS);
        });
    session(
        asker("aud-foreign-session"),
        s -> {
          s.setStatus(SessionStatus.IN_PROGRESS);
          s.setTenantId(OTHER_TENANT);
        });

    assertThat(find("asker", q -> q.accepted(true)).userIds())
        .containsExactly("aud-archived", "aud-running");
    assertThat(find("asker", q -> q.accepted(false)).userIds()).containsExactly("aud-new");
  }

  @Test
  void filtersByRegistration() {
    asker("aud-old", user -> user.setCreateDate(utc(DAY).minusDays(1)));
    asker("aud-that-day", user -> user.setCreateDate(utc(DAY).plusHours(5)));

    assertThat(find("asker", q -> q.registered(DAY, NEXT_DAY)).userIds())
        .containsExactly("aud-that-day");
    assertThat(find("asker", q -> q.registered(null, DAY)).userIds()).containsExactly("aud-old");
  }

  @Test
  void filtersByWhenTheAccountWasLastUsed() {
    asker("aud-gone");
    asker("aud-that-day");
    asker("aud-unknown");
    consultant("aud-con-gone", ConsultantStatus.CREATED, utc(DAY));
    used("aud-gone", DAY.minusSeconds(1));
    used("aud-that-day", DAY);
    used("aud-con-gone", DAY.minusSeconds(1));

    assertThat(find("asker", q -> q.lastUsedUntil = DAY).userIds()).containsExactly("aud-gone");
    assertThat(
            find(
                    "asker",
                    q -> {
                      q.lastUsedFrom = DAY;
                      q.lastUsedUntil = NEXT_DAY;
                    })
                .userIds())
        .containsExactly("aud-that-day");
    assertThat(find("consultant", q -> q.lastUsedUntil = DAY).userIds())
        .containsExactly("aud-con-gone");
    assertThat(find("consultant", q -> q.lastUsedFrom = DAY).userIds()).isEmpty();
  }

  private void used(String id, Instant at) {
    entityManager
        .createNativeQuery(
            "INSERT INTO account_inactivity"
                + "(identity_id,tenant_id,assigned_months,revision,last_activity,due_at,status)"
                + " VALUES(:id,:tenant,24,0,:at,:at,'ACTIVE')")
        .setParameter("id", id)
        .setParameter("tenant", TENANT)
        .setParameter("at", utc(at))
        .executeUpdate();
  }

  @Test
  void filtersByRegistrationData() {
    registered("aud-anna", 18, "FEMALE", "SELF_COUNSELLING", "80331");
    registered("aud-bert", 27, "male", "RELATIVE_COUNSELLING", "81000");
    registered("aud-cleo", 28, "DIVERSE", "SELF_COUNSELLING", "10115");
    registered("aud-none", null, null, null, "00000");

    assertThat(find("asker", q -> q.registration(18, 27, null, null, null, null)).userIds())
        .containsExactly("aud-anna", "aud-bert");
    assertThat(
            find(
                    "asker",
                    q -> q.registration(null, null, List.of("MALE", "diverse"), null, null, null))
                .userIds())
        .containsExactly("aud-bert", "aud-cleo");
    assertThat(
            find(
                    "asker",
                    q -> q.registration(19, null, null, List.of("SELF_COUNSELLING"), null, null))
                .userIds())
        .containsExactly("aud-cleo");
    assertThat(
            find("asker", q -> q.registration(null, null, null, null, null, List.of("8", "10115")))
                .userIds())
        .containsExactly("aud-anna", "aud-bert", "aud-cleo");
    assertThat(
            find("asker", q -> q.registration(null, null, null, null, null, List.of("0")))
                .userIds())
        .isEmpty();
    assertThat(find("asker", q -> q.registration(null, null, null, null, List.of(), null)).total())
        .isEqualTo(4);
  }

  @Test
  void findsTopicsByNameAndNobodyForAnUnknownOne() {
    session(asker("aud-alc"), s -> s.setMainTopicId(7L));
    session(asker("aud-can"), s -> s.setMainTopicId(8L));
    when(topicService.getTopicNamesForTenant(TENANT))
        .thenReturn(
            Map.of(
                7L, new TopicDTO().id(7L).name("Alkohol, Tabak"),
                8L, new TopicDTO().id(8L).name("Cannabis")));

    assertThat(topic("alkohol, tabak").userIds()).containsExactly("aud-alc");
    assertThat(topic("Unbekannt")).isEqualTo(new AddonAudienceDTO(0, List.of(), null));
    when(topicService.getTopicNamesForTenant(TENANT)).thenThrow(new IllegalStateException("down"));
    assertThatThrownBy(() -> topic("Cannabis")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void tellsWhoGaveAnEmailAddress() {
    asker("aud-given");
    asker("aud-dummy", user -> user.setEmail("aud-dummy" + emailDummySuffix.toUpperCase()));
    asker("aud-blank", user -> user.setEmail(" "));

    assertThat(find("asker", q -> q.email(true)).userIds()).containsExactly("aud-given");
    assertThat(find("asker", q -> q.email(false)).userIds())
        .containsExactly("aud-blank", "aud-dummy");
  }

  @Test
  void tellsWhoNeverSentAnEnquiry() {
    asker("aud-registered");
    session(asker("aud-draft"), s -> s.setEnquiryMessageDate(null));
    var both = asker("aud-sent");
    session(both, s -> s.setEnquiryMessageDate(null));
    session(both, s -> s.setEnquiryMessageDate(utc(DAY)));

    assertThat(find("asker", q -> q.enquiry = false).userIds())
        .containsExactly("aud-draft", "aud-registered");
    assertThat(find("asker", q -> q.enquiry = true).userIds()).containsExactly("aud-sent");
  }

  @Test
  void countsAppointmentsOfAPersonIncludingDeletedOnes() {
    var counsellor = consultant("aud-c-app", ConsultantStatus.CREATED, utc(DAY));
    asker("aud-app-0");
    var one = session(asker("aud-app-1"), s -> s.setConsultant(counsellor));
    appointment(one, SessionAppointment.Status.SCHEDULED, false);
    appointment(one, SessionAppointment.Status.CANCELLED, false);
    var three = asker("aud-app-3");
    var first = session(three, s -> {});
    // Counted for the statistics, so it is part of the summary; the other one is deleted already.
    appointment(first, SessionAppointment.Status.SCHEDULED, true);
    summary(first, 2);
    appointment(session(three, s -> {}), SessionAppointment.Status.SCHEDULED, false);

    assertThat(find("asker", q -> q.appointments = new Range(1, null)).userIds())
        .containsExactly("aud-app-1", "aud-app-3");
    assertThat(find("asker", q -> q.appointments = new Range(3, 3)).userIds())
        .containsExactly("aud-app-3");
    assertThat(find("asker", q -> q.appointments = new Range(null, 0)).userIds())
        .containsExactly("aud-app-0");
    assertThat(find("consultant", q -> q.appointments = new Range(1, 1)).userIds())
        .containsExactly("aud-c-app");
  }

  @Test
  void countsActiveAndClosedCasesOfConsultants() {
    consultant("aud-c-idle", ConsultantStatus.CREATED, utc(DAY));
    var busy = consultant("aud-c-busy", ConsultantStatus.CREATED, utc(DAY));
    var client = asker("aud-client");
    caseOf(busy, client, SessionStatus.IN_PROGRESS);
    caseOf(busy, client, SessionStatus.IN_PROGRESS);
    caseOf(busy, client, SessionStatus.DONE);
    session(
        client,
        s -> {
          s.setConsultant(busy);
          s.setStatus(SessionStatus.IN_PROGRESS);
          s.setDeleteDate(LocalDateTime.now());
        });

    assertThat(find("consultant", q -> q.activeCases = new Range(2, 2)).userIds())
        .containsExactly("aud-c-busy");
    assertThat(find("consultant", q -> q.closedCases = new Range(1, null)).userIds())
        .containsExactly("aud-c-busy");
    assertThat(
            find(
                    "consultant",
                    q -> {
                      q.activeCases = new Range(null, 0);
                      q.closedCases = new Range(null, 0);
                    })
                .userIds())
        .containsExactly("aud-c-idle");
  }

  @Test
  void leavesOutTheTechnicalUserAndSessionsOfGroupChats() {
    var counsellor = consultant("aud-c-group", ConsultantStatus.CREATED, utc(DAY));
    var system = asker("group-chat-system-" + TENANT);
    caseOf(counsellor, system, SessionStatus.IN_PROGRESS);
    caseOf(counsellor, system, SessionStatus.DONE);
    asker("aud-person");

    assertThat(find("asker", q -> {}).userIds()).containsExactly("aud-person");
    assertThat(find("asker", q -> q.accepted(true)).userIds()).isEmpty();
    assertThat(find("consultant", q -> q.activeCases = new Range(1, null)).userIds()).isEmpty();
    assertThat(find("consultant", q -> q.closedCases = new Range(1, null)).userIds()).isEmpty();
    assertThat(find("consultant", q -> q.activeCases = new Range(null, 0)).userIds())
        .containsExactly("aud-c-group");
  }

  @Test
  void tellsWhoIsInAGroupChat() {
    var owner = consultant("aud-c-owner", ConsultantStatus.CREATED, utc(DAY));
    var member = consultant("aud-c-member", ConsultantStatus.CREATED, utc(DAY));
    var team = consultant("aud-c-team", ConsultantStatus.CREATED, utc(DAY));
    var circle = chat(owner, ConversationType.SELF_HELP, false);
    participant(circle, member);
    chat(team, ConversationType.INTERNAL_GROUP, false);
    var room = chat(team, ConversationType.SELF_HELP, true);
    asker("aud-alone");
    entityManager.persist(UserChat.builder().user(asker("aud-group")).chat(circle).build());
    entityManager.persist(UserChat.builder().user(asker("aud-room")).chat(room).build());

    assertThat(find("asker", q -> q.groupChat = true).userIds()).containsExactly("aud-group");
    assertThat(find("asker", q -> q.groupChat = false).userIds())
        .containsExactly("aud-alone", "aud-room");
    assertThat(find("consultant", q -> q.groupChat = true).userIds())
        .containsExactly("aud-c-member", "aud-c-owner");
    assertThat(find("consultant", q -> q.groupChat = false).userIds())
        .containsExactly("aud-c-team");
  }

  @Test
  void findsPeopleByWhatTheirAgencyIsLike() {
    agency(consultant("aud-c-3", ConsultantStatus.CREATED, utc(DAY)), 3L, null);
    agency(consultant("aud-c-4", ConsultantStatus.CREATED, utc(DAY)), 4L, null);
    session(asker("aud-at-3"), s -> s.setAgencyId(3L));
    session(asker("aud-at-4"), s -> s.setAgencyId(4L));
    when(topicService.getTopicNamesForTenant(TENANT))
        .thenReturn(Map.of(7L, new TopicDTO().id(7L).name("Alkohol")));
    var agencies =
        List.of(
            new AgencyDTO().id(3L).postcode("80331").topicIds(List.of(7L)),
            new AgencyDTO().id(4L).postcode("10115").topicIds(List.of(8L)));
    when(agencyService.getPublicAgenciesForTenant(eq(TENANT), anyList()))
        .thenAnswer(
            call ->
                agencies.stream()
                    .filter(a -> call.<List<Long>>getArgument(1).contains(a.getId()))
                    .toList());
    var api = mock(AdminAgencyControllerApi.class);
    when(agencyAdminApi.createControllerApi()).thenReturn(api);
    when(api.getApiClient()).thenReturn(mock(ApiClient.class));
    when(api.getAgency(anyLong()))
        .thenAnswer(
            call ->
                new AgencyAdminFullResponseDTO()
                    .embedded(
                        new AgencyAdminResponseDTO()
                            .counsellingRelations(
                                List.of(
                                    call.getArgument(0).equals(3L)
                                        ? CounsellingRelationsEnum.SELF_COUNSELLING
                                        : CounsellingRelationsEnum.RELATIVE_COUNSELLING))));

    assertThat(agency("consultant", List.of("alkohol"), null, null)).containsExactly("aud-c-3");
    assertThat(agency("asker", null, null, List.of("1"))).containsExactly("aud-at-4");
    assertThat(agency("consultant", null, List.of("RELATIVE_COUNSELLING"), null))
        .containsExactly("aud-c-4");
    assertThat(agency("asker", List.of("Alkohol"), List.of("RELATIVE_COUNSELLING"), null))
        .isEmpty();
    assertThat(
            find(
                    "consultant",
                    q -> {
                      q.agencies(List.of(4L));
                      q.agency = new AgencyFilter(List.of("Alkohol"), null, null);
                    })
                .userIds())
        .isEmpty();
  }

  private List<String> agency(
      String role, List<String> topics, List<String> relations, List<String> postcodes) {
    return find(role, q -> q.agency = new AgencyFilter(topics, relations, postcodes)).userIds();
  }

  private void caseOf(Consultant consultant, User client, SessionStatus status) {
    session(
        client,
        s -> {
          s.setConsultant(consultant);
          s.setStatus(status);
        });
  }

  private void appointment(Session session, SessionAppointment.Status status, boolean recorded) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStartTime(DAY);
    appointment.setEndTime(DAY.plusSeconds(3600));
    appointment.setKind(SessionAppointment.Kind.VIDEO);
    appointment.setStatus(status);
    appointment.setStatRecorded(recorded);
    entityManager.persist(appointment);
  }

  private void summary(Session session, int count) {
    var summary = new SessionAppointmentSummary();
    summary.setSessionId(session.getId());
    summary.setAppointmentCount(count);
    entityManager.persist(summary);
  }

  private Chat chat(Consultant owner, ConversationType type, boolean appointmentRoom) {
    var chat =
        Chat.builder()
            .topic("Audience")
            .consultingTypeId(1)
            .initialStartDate(utc(DAY))
            .startDate(utc(DAY))
            .duration(60)
            .repetitive(true)
            .chatInterval(Chat.ChatInterval.WEEKLY)
            .repeatCount(1)
            .timezone("UTC")
            .chatModality(Chat.ChatModality.TEXT)
            .conversationType(type)
            .appointmentRoom(appointmentRoom)
            .chatOwner(owner)
            .createDate(utc(DAY))
            .updateDate(utc(DAY))
            .build();
    entityManager.persist(chat);
    return chat;
  }

  private void participant(Chat chat, Consultant consultant) {
    var participant = new GroupChatParticipant();
    // As the core writes it: chatId is the id of a session, seriesId the chat.
    participant.setChatId(987654L);
    participant.setSeriesId(chat.getId());
    participant.setConsultantId(consultant.getId());
    entityManager.persist(participant);
  }

  private AddonAudienceDTO topic(String name) {
    return find("asker", q -> q.registration(null, null, null, null, List.of(name), null));
  }

  private void registered(String id, Integer age, String gender, String relation, String postcode) {
    session(
        asker(id),
        s -> {
          s.setUserAge(age);
          s.setUserGender(gender);
          s.setCounsellingRelation(relation);
          s.setPostcode(postcode);
        });
  }

  @Test
  void pagesThroughAllAndCountsWithoutIds() {
    for (var id : List.of("aud-c", "aud-a", "aud-b")) {
      asker(id);
    }

    var first = find("asker", q -> q.page(null, 2));
    assertThat(first.userIds()).containsExactly("aud-a", "aud-b");
    assertThat(first.next()).isEqualTo("aud-b");
    var second = find("asker", q -> q.page(first.next(), 2));
    assertThat(second.userIds()).containsExactly("aud-c");
    assertThat(second.total()).isEqualTo(3);
    assertThat(second.next()).isNull();
    assertThat(find("asker", q -> q.page(null, 0)))
        .isEqualTo(new AddonAudienceDTO(3, List.of(), null));
  }

  @Test
  void findsConsultantsByAgencyAndRegistration() {
    var inAgency = consultant("aud-con-1", ConsultantStatus.CREATED, utc(DAY));
    agency(inAgency, 3L, null);
    agency(consultant("aud-con-left", ConsultantStatus.CREATED, utc(DAY)), 3L, utc(DAY));
    agency(consultant("aud-con-pending", ConsultantStatus.IN_PROGRESS, utc(DAY)), 3L, null);

    assertThat(find("consultant", q -> q.agencies(List.of(3L))).userIds())
        .containsExactly("aud-con-1");
    assertThat(find("consultant", q -> q.registered(null, DAY)).userIds()).isEmpty();
    assertThat(find("consultant", q -> q.registered(DAY, null)).userIds())
        .containsExactly("aud-con-1", "aud-con-left");
  }

  @Test
  void refusesWhatItCannotAnswer() {
    assertBadRequest("admin", q -> {});
    assertBadRequest(null, q -> {});
    assertBadRequest("consultant", q -> q.accepted(true));
    assertBadRequest("asker", q -> q.page(null, 1001));
    assertBadRequest("consultant", q -> q.email(true));
    assertBadRequest("consultant", q -> q.enquiry = false);
    assertBadRequest("asker", q -> q.activeCases = new Range(0, null));
    assertBadRequest("asker", q -> q.agency = new AgencyFilter(null, null, List.of("x")));
    assertBadRequest("consultant", q -> q.registration(18, null, null, null, null, null));
    assertBadRequest("asker", q -> q.registration(null, null, null, null, null, List.of("8%")));
    assertThatThrownBy(
            () ->
                service.find(
                    new AddonAudienceQuery(
                        0L, "asker", null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null)))
        .isInstanceOf(BadRequestException.class);
  }

  private void assertBadRequest(String role, Consumer<Criteria> criteria) {
    assertThatThrownBy(() -> find(role, criteria)).isInstanceOf(BadRequestException.class);
  }

  private AddonAudienceDTO find(String role, Consumer<Criteria> criteria) {
    entityManager.flush();
    var q = new Criteria();
    criteria.accept(q);
    return service.find(
        new AddonAudienceQuery(
            TENANT,
            role,
            q.agencyIds,
            q.registeredFrom,
            q.registeredUntil,
            q.lastUsedFrom,
            q.lastUsedUntil,
            q.enquiryFrom,
            q.enquiryUntil,
            q.accepted,
            q.enquiry,
            q.registration,
            q.email,
            new Usage(q.appointments, q.activeCases, q.closedCases, q.groupChat),
            q.agency,
            q.after,
            q.limit));
  }

  private static class Criteria {
    private List<Long> agencyIds;
    private Instant registeredFrom;
    private Instant registeredUntil;
    private Instant lastUsedFrom;
    private Instant lastUsedUntil;
    private Instant enquiryFrom;
    private Instant enquiryUntil;
    private Boolean accepted;
    private Registration registration;
    private Boolean email;
    private Boolean enquiry;
    private Range appointments = new Range(null, null);
    private Range activeCases = new Range(null, null);
    private Range closedCases = new Range(null, null);
    private Boolean groupChat;
    private AgencyFilter agency;
    private String after;
    private Integer limit;

    Criteria agencies(List<Long> ids) {
      agencyIds = ids;
      return this;
    }

    Criteria registered(Instant from, Instant until) {
      registeredFrom = from;
      registeredUntil = until;
      return this;
    }

    Criteria enquiry(Instant from, Instant until) {
      enquiryFrom = from;
      enquiryUntil = until;
      return this;
    }

    Criteria accepted(boolean value) {
      accepted = value;
      return this;
    }

    Criteria registration(
        Integer ageFrom,
        Integer ageTo,
        List<String> genders,
        List<String> relations,
        List<String> topics,
        List<String> postcodes) {
      registration = new Registration(ageFrom, ageTo, genders, relations, topics, postcodes);
      return this;
    }

    Criteria email(boolean given) {
      email = given;
      return this;
    }

    Criteria page(String from, int size) {
      after = from;
      limit = size;
      return this;
    }
  }

  private static DeletionLifecycleState otherThanActive() {
    return List.of(DeletionLifecycleState.values()).stream()
        .filter(state -> state != DeletionLifecycleState.ACTIVE)
        .findFirst()
        .orElseThrow();
  }

  private User asker(String id) {
    return asker(id, user -> {});
  }

  private User asker(String id, Consumer<User> customizer) {
    var user = new User(id, null, id, id + "@example.invalid", true);
    user.setTenantId(TENANT);
    user.setLanguageCode(LanguageCode.de);
    entityManager.persist(user);
    // After persist: JPA auditing sets the creation date itself.
    user.setCreateDate(utc(DAY));
    customizer.accept(user);
    return user;
  }

  private Session session(User user, Consumer<Session> customizer) {
    var session = new Session(user, 1, "00000", 1L, SessionStatus.NEW, false);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setTenantId(TENANT);
    customizer.accept(session);
    entityManager.persist(session);
    return session;
  }

  private static void accepted(Session session, Long agencyId, Instant enquiry) {
    session.setAgencyId(agencyId);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setEnquiryMessageDate(utc(enquiry));
  }

  private Consultant consultant(String id, ConsultantStatus status, LocalDateTime created) {
    var consultant =
        Consultant.builder()
            .id(id)
            .matrixUserId("@" + id + ":oriso.invalid")
            .username(id)
            .firstName("Audience")
            .lastName("Test")
            .email(id + "@example.invalid")
            .encourage2fa(true)
            .magicLinkLoginEnabled(false)
            .notifyEnquiriesRepeating(true)
            .notifyNewChatMessageFromAdviceSeeker(true)
            .walkThroughEnabled(true)
            .languageCode(LanguageCode.de)
            .tenantId(TENANT)
            .status(status)
            .createDate(created)
            .updateDate(created)
            .build();
    entityManager.persist(consultant);
    return consultant;
  }

  private void agency(Consultant consultant, Long agencyId, LocalDateTime deleted) {
    entityManager.persist(
        ConsultantAgency.builder()
            .consultant(consultant)
            .agencyId(agencyId)
            .tenantId(TENANT)
            .createDate(utc(DAY))
            .updateDate(utc(DAY))
            .deleteDate(deleted)
            .build());
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
