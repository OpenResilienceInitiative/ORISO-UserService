package de.caritas.cob.userservice.api.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.EnquiryData;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicConsultantRoutingService;
import de.caritas.cob.userservice.api.service.erstantwort.ErstantwortContext;
import de.caritas.cob.userservice.api.service.erstantwort.ErstantwortModality;
import de.caritas.cob.userservice.api.service.erstantwort.ErstantwortPayloadBuilder;
import de.caritas.cob.userservice.api.service.erstantwort.ErstantwortTenantTextResolver;
import de.caritas.cob.userservice.api.service.erstantwort.TenantErstantwortContentClient;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.AgencyPreAssignmentRoomService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.MultilingualContent;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * The orchestration half of ORISO-UserService#926, raised in review.
 *
 * <p><b>Why this file exists.</b> The other facade tests leave {@link ErstantwortPayloadBuilder}
 * unstubbed, so it returns {@code null} and {@code postErstantwort} exits before it posts anything.
 * Those tests therefore pass unchanged if the whole Erstantwort orchestration is deleted or
 * reordered — over-mocking that hides the defect rather than exposing it. Here the builder returns
 * a real body, so removing the call makes these fail.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CreateEnquiryMessageFacadeErstantwortTest {

  private static final String BODY = "[SYSTEM_NOTIFICATION]{\"type\":\"FIRST_RESPONSE\"}";
  private static final String ROOM_ID = "!room:matrix.test";
  private static final String EVENT_ID = "$enquiry";

  @Mock private SessionService sessionService;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private EmailNotificationFacade emailNotificationFacade;
  @Mock private ConsultantAgencyService consultantAgencyService;
  @Mock private TopicConsultantRoutingService topicConsultantRoutingService;
  @Mock private EventNotificationService eventNotificationService;
  @Mock private AgencyPreAssignmentRoomService agencyPreAssignmentRoomService;
  @Mock private ErstantwortPayloadBuilder erstantwortPayloadBuilder;
  @Mock private MatrixSessionSystemMessageService matrixSessionSystemMessageService;
  @Mock private TenantErstantwortContentClient tenantContentClient;

  @Mock
  private de.caritas.cob.userservice.api.service.erstantwort.ErstantwortPlatformTextService
      platformTextService;

  @Mock private de.caritas.cob.userservice.api.service.journey.PublicJourneyService journeys;

  private de.caritas.cob.userservice.api.service.erstantwort.JourneyFirstReplyBuilder
      journeyFirstReplyBuilder;

  private CreateEnquiryMessageFacade facade;

  private Session session;
  private User user;

  @BeforeEach
  void setUp() {
    journeyFirstReplyBuilder =
        new de.caritas.cob.userservice.api.service.erstantwort.JourneyFirstReplyBuilder(
            journeys, new ErstantwortPayloadBuilder());
    org.springframework.test.util.ReflectionTestUtils.setField(
        journeyFirstReplyBuilder, "enabled", true);
    facade =
        new CreateEnquiryMessageFacade(
            sessionService,
            de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy(),
            matrixSynapseService,
            emailNotificationFacade,
            consultantAgencyService,
            topicConsultantRoutingService,
            eventNotificationService,
            agencyPreAssignmentRoomService,
            erstantwortPayloadBuilder,
            matrixSessionSystemMessageService,
            new ErstantwortTenantTextResolver(tenantContentClient),
            platformTextService,
            journeyFirstReplyBuilder);
    user = new User();
    user.setUserId("asker-1");
    user.setMatrixUserId("@asker:matrix.test");
    user.setLanguageFormal(true);

    session = new Session();
    session.setId(42L);
    session.setUser(user);
    session.setAgencyId(1L);
    session.setMatrixRoomId(ROOM_ID);
    session.setStatus(SessionStatus.INITIAL);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setIsConsultantDirectlySet(false);

    when(sessionService.getSession(42L)).thenReturn(Optional.of(session));
    when(sessionService.finalizeEnquiry(session, "de", ROOM_ID))
        .thenAnswer(
            invocation -> {
              session.setStatus(SessionStatus.NEW);
              session.setEnquiryMessageDate(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
              return session;
            });
    when(matrixSynapseService.loginAsUserAccessToken(anyString())).thenReturn("token");
    when(matrixSynapseService.getRoomEvent(anyString(), anyString(), anyString()))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id",
                    EVENT_ID,
                    "sender",
                    user.getMatrixUserId(),
                    "type",
                    "m.room.encrypted")));
    when(consultantAgencyService.findConsultantsByAgencyId(1L))
        .thenReturn(List.<ConsultantAgency>of());
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any())).thenReturn(BODY);
  }

  /** ADR-036 decision 42: a topic that no journey reaches keeps the version-1 first reply. */
  @Test
  void aTopicWithoutAJourneyKeepsTheVersionOneFirstReply() {
    session.setMainTopicId(5L);
    when(journeys.forRegistration(5L, 1L)).thenReturn(Optional.empty());

    facade.createEnquiryMessage(enquiryData());

    verify(erstantwortPayloadBuilder).buildFirstResponseBody(any());
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(session, BODY);
  }

  /** ADR-036 decision 42: a topic a journey reaches gets the journey's on-board steps. */
  @Test
  void aTopicWithAJourneyGetsTheJourneysOnBoardSteps() {
    session.setMainTopicId(5L);
    var panel =
        Map.<String, Object>of(
            "id",
            "u25:info",
            "kind",
            "panel",
            "aspects",
            List.of(
                Map.of(
                    "id",
                    "u25:aspect",
                    "title",
                    Map.of("de", "Neu bei U25"),
                    "body",
                    Map.of("de", "<p>Wir antworten Dir bald.</p>"))));
    when(journeys.forRegistration(5L, 1L))
        .thenReturn(
            Optional.of(
                new de.caritas.cob.userservice.api.service.journey.PublicJourneyService
                    .PublicJourney(
                    "j1", Map.of("phases", Map.of("flight", List.of(panel))), null, null)));

    facade.createEnquiryMessage(enquiryData());

    verify(erstantwortPayloadBuilder, org.mockito.Mockito.never()).buildFirstResponseBody(any());
    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    assertThat(body.getValue())
        .contains("\"version\":2")
        .contains("Neu bei U25")
        .contains("Wir antworten Dir bald.")
        .contains("0800 111 0 111");
  }

  private EnquiryData enquiryData() {
    var data = new EnquiryData(user, 42L, "Hallo", "de");
    data.setMatrixEventId(EVENT_ID);
    return data;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"de", "de@informal", "en", "fr", "ru", "tr", "ti"})
  void enquiryDispatchFreezesTheRequestedUiLanguageInItsSystemMessage(String locale)
      throws Exception {
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any()))
        .thenAnswer(
            call -> new ErstantwortPayloadBuilder().buildFirstResponseBody(call.getArgument(0)));
    var data = enquiryData();
    data.setUiLocale(locale);
    facade.createEnquiryMessage(data);
    var context = ArgumentCaptor.forClass(ErstantwortContext.class);
    verify(erstantwortPayloadBuilder).buildFirstResponseBody(context.capture());
    assertThat(context.getValue().getLocale()).isEqualTo(locale);
    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    var parsed =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(
                body.getValue()
                    .substring(ErstantwortPayloadBuilder.SYSTEM_NOTIFICATION_PREFIX.length()));
    assertThat(parsed.path("type").asText()).isEqualTo("FIRST_RESPONSE");
    assertThat(parsed.path("bausteine").size()).isGreaterThan(0);
    assertThat(body.getValue()).doesNotContain("{{", "erstantwort.");
    verify(eventNotificationService).createFirstResponseNotification(session);
  }

  @Test
  void tenantAuthoredTextsReachThePostedPayload() {
    session.setTenantId(77L);
    when(tenantContentClient.readContent(77L))
        .thenReturn(
            new MultilingualContent()
                .erstantwortGreeting(Map.of("de", "<p>Willkommen beim Träger Sonnenblume</p>"))
                .erstantwortEmergencyAddition(Map.of("de", "<p>Notruf Sonnenblume 0800</p>"))
                .erstantwortResponseDeadlineDays(4));
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any()))
        .thenAnswer(
            call -> new ErstantwortPayloadBuilder().buildFirstResponseBody(call.getArgument(0)));
    var data = enquiryData();
    data.setUiLocale("de");

    facade.createEnquiryMessage(data);

    verify(tenantContentClient).readContent(77L);
    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    assertThat(body.getValue())
        .contains("Willkommen beim Träger Sonnenblume")
        .contains("emergencyAddition")
        .contains("Notruf Sonnenblume 0800")
        .doesNotContain("<p>", "</p>");
  }

  /** ADR-018 §6: the centre's own text wins over the Träger's for this centre. */
  @Test
  void aCentresOwnGreetingWinsOverTheTragers() {
    session.setTenantId(77L);
    when(tenantContentClient.readContent(77L))
        .thenReturn(
            new MultilingualContent().erstantwortGreeting(Map.of("de", "<p>Träger-Gruß</p>")));
    when(platformTextService.resolveAgencyTexts(1L, "de", false))
        .thenReturn(
            de.caritas.cob.userservice.api.service.erstantwort.ErstantwortTenantTexts.builder()
                .greeting("Gruß der Beratungsstelle")
                .build());
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any()))
        .thenAnswer(
            call -> new ErstantwortPayloadBuilder().buildFirstResponseBody(call.getArgument(0)));
    var data = enquiryData();
    data.setUiLocale("de");

    facade.createEnquiryMessage(data);

    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    assertThat(body.getValue()).contains("Gruß der Beratungsstelle").doesNotContain("Träger-Gruß");
  }

  /** The platform admin's texts reach the payload for the asker's language and formality. */
  @Test
  void platformAdminTextsReachThePostedPayload() {
    user.setLanguageFormal(false);
    when(platformTextService.resolvePlatformTexts("en", true))
        .thenReturn(Map.of("greeting", "Welcome from the platform"));
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any()))
        .thenAnswer(
            call -> new ErstantwortPayloadBuilder().buildFirstResponseBody(call.getArgument(0)));
    var data = enquiryData();
    data.setUiLocale("en");

    facade.createEnquiryMessage(data);

    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    assertThat(body.getValue()).contains("Welcome from the platform");
  }

  /**
   * #1565: when TenantService cannot be read (timeout, refused, pool saturated) the centre's text
   * is unknown. Omitting the sentence is the right result: the rest of the first reply goes out and
   * the platform does not guess who reads along.
   */
  @Test
  void whenTheTenantLookupFailsTheReplyGoesOutWithoutWhoReadsAlong() {
    session.setTenantId(77L);
    when(tenantContentClient.readContent(77L))
        .thenThrow(new java.util.concurrent.RejectedExecutionException("pool busy"));
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any()))
        .thenAnswer(
            call -> new ErstantwortPayloadBuilder().buildFirstResponseBody(call.getArgument(0)));
    var data = enquiryData();
    data.setUiLocale("de");

    var response = facade.createEnquiryMessage(data);

    assertThat(response.getMatrixRoomId()).isEqualTo(ROOM_ID);
    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    assertThat(body.getValue())
        .doesNotContain("whoReadsAlong", "Fachkräfte", "Wer Ihre Nachricht liest")
        .contains("\"greeting\"", "responseDeadline", "noPersonalData", "emergencyNumbers")
        .contains("\"closing\"");
    verify(eventNotificationService).createFirstResponseNotification(session);
  }

  @Test
  void aCentresOwnWhoReadsAlongTextReachesThePostedPayload() {
    session.setTenantId(77L);
    when(tenantContentClient.readContent(77L))
        .thenReturn(
            new MultilingualContent()
                .erstantwortWhoReadsAlong(Map.of("de", "<p>Unser Team und die Supervision.</p>")));
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any()))
        .thenAnswer(
            call -> new ErstantwortPayloadBuilder().buildFirstResponseBody(call.getArgument(0)));
    var data = enquiryData();
    data.setUiLocale("de");

    facade.createEnquiryMessage(data);

    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), body.capture());
    assertThat(body.getValue()).contains("whoReadsAlong", "Unser Team und die Supervision.");
  }

  @Test
  void dispatchPostsTheErstantwortAndWritesOneTimelineEntry() {
    facade.createEnquiryMessage(enquiryData());

    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), eq(BODY));
    verify(eventNotificationService).createFirstResponseNotification(session);
  }

  @Test
  void buildsTheContextForAgencyCounsellingWithTheAskerFormality() {
    facade.createEnquiryMessage(enquiryData());

    var captor = ArgumentCaptor.forClass(ErstantwortContext.class);
    verify(erstantwortPayloadBuilder).buildFirstResponseBody(captor.capture());

    assertThat(captor.getValue().getModality()).isEqualTo(ErstantwortModality.AGENCY_COUNSELLING);
    assertThat(captor.getValue().isInformal()).isFalse();
  }

  @Test
  void usesTheInformalVariantForAnInformalAsker() {
    /* Without this, every German wording fell back to the formal variant, so an
    informal Träger's advice seekers were addressed with "Sie" throughout the
    one message that is supposed to be the platform speaking to them. */
    user.setLanguageFormal(false);

    facade.createEnquiryMessage(enquiryData());

    var captor = ArgumentCaptor.forClass(ErstantwortContext.class);
    verify(erstantwortPayloadBuilder).buildFirstResponseBody(captor.capture());
    assertThat(captor.getValue().isInformal()).isTrue();
  }

  @Test
  void postsNothingWhenThePayloadCouldNotBeBuilt() {
    when(erstantwortPayloadBuilder.buildFirstResponseBody(any())).thenReturn(null);

    facade.createEnquiryMessage(enquiryData());

    verify(matrixSessionSystemMessageService, never()).postFirstResponseMessage(any(), anyString());
    verify(eventNotificationService, never()).createFirstResponseNotification(any());
  }

  @Test
  void anErstantwortFailureDoesNotFailTheEnquiryDispatch() {
    /* The person's message reaching a counsellor outranks the platform's own
    greeting. A thrown exception here would roll back a dispatched enquiry. */
    doThrow(new RuntimeException("matrix down"))
        .when(matrixSessionSystemMessageService)
        .postFirstResponseMessage(any(), anyString());

    var response = facade.createEnquiryMessage(enquiryData());

    assertThat(response).isNotNull();
    assertThat(response.getMatrixRoomId()).isEqualTo(ROOM_ID);
  }

  @Test
  void aTimelineFailureDoesNotFailTheEnquiryDispatchEither() {
    doThrow(new RuntimeException("db down"))
        .when(eventNotificationService)
        .createFirstResponseNotification(any());

    var response = facade.createEnquiryMessage(enquiryData());

    assertThat(response).isNotNull();
    verify(matrixSessionSystemMessageService).postFirstResponseMessage(eq(session), eq(BODY));
  }
}
