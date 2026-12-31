package de.caritas.cob.userservice.api.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CreateEnquiryMessageException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.model.EnquiryData;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicConsultantRoutingService;
import de.caritas.cob.userservice.api.service.erstantwort.ErstantwortPayloadBuilder;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.AgencyPreAssignmentRoomService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CreateEnquiryMessageFacadeTest {

  private static final long SESSION_ID = 42L;
  private static final long AGENCY_ID = 7L;
  private static final String USER_ID = "user-1";
  private static final String MATRIX_USER_ID = "@user-1:oriso.test";
  private static final String MATRIX_ROOM_ID = "!room:oriso.test";
  private static final String MATRIX_TOKEN = "matrix-token";
  private static final String MATRIX_EVENT_ID = "$event";
  private static final String MESSAGE = "I need advice";

  @Mock private SessionService sessionService;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private EmailNotificationFacade emailNotificationFacade;
  @Mock private ConsultantAgencyService consultantAgencyService;
  @Mock private TopicConsultantRoutingService topicConsultantRoutingService;
  @Mock private EventNotificationService eventNotificationService;
  @Mock private AgencyPreAssignmentRoomService agencyPreAssignmentRoomService;

  /* ADR-018: the Erstantwort is posted at the end of a successful dispatch.
  Mocked, not stubbed — these tests are about the dispatch itself, and the
  Erstantwort has its own tests in service/erstantwort. */
  @Mock private ErstantwortPayloadBuilder erstantwortPayloadBuilder;
  @Mock private MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  private CreateEnquiryMessageFacade facade;

  private User user;
  private Session session;
  private EnquiryData enquiryData;

  private CreateEnquiryMessageFacade createFacade(
      de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy dpaPolicy) {
    return new CreateEnquiryMessageFacade(
        sessionService,
        dpaPolicy,
        matrixSynapseService,
        emailNotificationFacade,
        consultantAgencyService,
        topicConsultantRoutingService,
        eventNotificationService,
        agencyPreAssignmentRoomService,
        erstantwortPayloadBuilder,
        matrixSessionSystemMessageService,
        new de.caritas.cob.userservice.api.service.erstantwort.ErstantwortTenantTextResolver(
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.erstantwort.TenantErstantwortContentClient
                    .class)),
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.erstantwort.ErstantwortPlatformTextService
                .class),
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.erstantwort.JourneyFirstReplyBuilder.class));
  }

  @BeforeEach
  void setUp() {
    facade =
        createFacade(de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy());
    user = new User();
    user.setUserId(USER_ID);
    user.setMatrixUserId(MATRIX_USER_ID);

    session = new Session();
    session.setId(SESSION_ID);
    session.setAgencyId(AGENCY_ID);
    session.setUser(user);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setIsConsultantDirectlySet(false);
    session.setMatrixRoomId(MATRIX_ROOM_ID);

    enquiryData = new EnquiryData(user, SESSION_ID, MESSAGE, "de");
  }

  @Test
  void finalizesEncryptedEnquiryThroughExistingMatrixRoomAndUpdatesSession() {
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn(MATRIX_TOKEN);
    when(matrixSynapseService.getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", MATRIX_EVENT_ID,
                    "sender", MATRIX_USER_ID,
                    "type", "m.room.encrypted")));

    var response = facade.createEnquiryMessage(enquiryData);

    assertThat(response.getMatrixRoomId()).isEqualTo(MATRIX_ROOM_ID);
    assertThat(response.getSessionId()).isEqualTo(SESSION_ID);
    assertThat(response.getT()).isEqualTo(MATRIX_EVENT_ID);
    verify(sessionService).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
    verify(emailNotificationFacade).sendNewEnquiryEmailNotification(same(finalized), any());
    verify(agencyPreAssignmentRoomService, never()).ensureHoldingRoom(session, user);
    verify(matrixSynapseService, never()).sendMessage(MATRIX_ROOM_ID, MESSAGE, MATRIX_TOKEN);
  }

  // ORISO-Frontend#3068: a first enquiry not sent yet is still new counselling, so at a partly
  // blocked centre its topic must be one the centre serves and has released.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource(
      nullValues = "none",
      value = {"NEW,none", "NEW,1", "NEW,4", "INITIAL,none", "INITIAL,4"})
  void refusesUnsentEnquiryAtPartlyBlockedCentreWithoutAReleasedServedTopic(
      de.caritas.cob.userservice.api.model.Session.SessionStatus status, Long topicId) {
    givenSession(status, topicId);

    assertThatThrownBy(
            () -> facadeWithCentre(List.of(4L), true).checkEnquiryPermission(SESSION_ID, user))
        .satisfies(refusal -> assertReason(refusal, "CENTRE_LEGAL_TEXTS_MISSING"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource(
      nullValues = "none",
      value = {"NEW,3,true", "NEW,none,false", "IN_PROGRESS,none,true", "IN_PROGRESS,4,true"})
  void allowsEnquiryForReleasedTopicReleasedCentreOrBegunCounselling(
      de.caritas.cob.userservice.api.model.Session.SessionStatus status,
      Long topicId,
      boolean partlyBlocked) {
    givenSession(status, topicId);

    assertThatCode(
            () ->
                facadeWithCentre(partlyBlocked ? List.of(4L) : List.of(), true)
                    .checkEnquiryPermission(SESSION_ID, user))
        .doesNotThrowAnyException();
  }

  @Test
  void stillRefusesUnsentEnquiryWhenTheAvvDoes() {
    givenSession(de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW, 3L);

    assertThatThrownBy(
            () -> facadeWithCentre(List.of(4L), false).checkEnquiryPermission(SESSION_ID, user))
        .satisfies(refusal -> assertReason(refusal, "DPA_NEW_COUNSELLING_NOT_ALLOWED"));
  }

  private void givenSession(
      de.caritas.cob.userservice.api.model.Session.SessionStatus status, Long topicId) {
    session.setStatus(status);
    session.setMainTopicId(topicId);
    givenExistingSession();
  }

  private static void assertReason(Throwable refusal, String reason) {
    assertThat(
            ((de.caritas.cob.userservice.api.exception.httpresponses
                        .CustomValidationHttpStatusException)
                    refusal)
                .getCustomHttpHeaders()
                .getFirst("X-Reason"))
        .isEqualTo(reason);
  }

  /** The centre serves topics 3 and 4; the real counselling policy reads it and the AVV. */
  private CreateEnquiryMessageFacade facadeWithCentre(
      List<Long> blockedTopicIds, boolean avvSigned) {
    var agencies =
        org.mockito.Mockito.mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class);
    org.mockito.Mockito.lenient()
        .when(agencies.getAgencyWithoutCaching(AGENCY_ID))
        .thenReturn(
            new de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO()
                .id(AGENCY_ID)
                .tenantId(41L)
                .topicIds(List.of(3L, 4L))
                .legallyBlockedTopicIds(blockedTopicIds));
    var owner =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.dpa.TenantDpaGateReadClient.class);
    org.mockito.Mockito.lenient()
        .when(owner.read(41L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.DpaGateStatusDTO()
                .dpaPublished(true)
                .dpaSigned(avvSigned));
    return createFacade(
        new de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy(
            owner, agencies, null));
  }

  @Test
  void rejectsSessionThatDoesNotBelongToUser() {
    var otherUser = new User();
    otherUser.setUserId("other-user");
    session.setUser(otherUser);
    givenExistingSession();

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(CreateEnquiryMessageException.class)
        .hasMessageContaining("not found for user");

    verify(matrixSynapseService, never()).sendMessage(MATRIX_ROOM_ID, MESSAGE, MATRIX_TOKEN);
  }

  @Test
  void rejectsAnonymousSession() {
    session.setRegistrationType(RegistrationType.ANONYMOUS);
    givenExistingSession();

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(CreateEnquiryMessageException.class)
        .hasMessageContaining("is anonymous");
  }

  @Test
  void rejectsSecondEnquiryForSameSession() {
    session.setEnquiryMessageDate(LocalDateTime.now());
    givenExistingSession();

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining("already written");
  }

  @Test
  void requiresMatrixIdentityBeforeSending() {
    user.setMatrixUserId(null);
    givenExistingSession();

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("has no Matrix account");

    verify(matrixSynapseService, never()).loginAsUserAccessToken(MATRIX_USER_ID);
  }

  @Test
  void requiresMatrixAccessTokenBeforeValidatingEncryptedEvent() {
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn("");

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("Could not validate encrypted Matrix enquiry event");

    verify(matrixSynapseService, never()).sendMessage(MATRIX_ROOM_ID, MESSAGE, MATRIX_TOKEN);
  }

  @Test
  void rejectsMissingEncryptedMatrixEventReference() {
    givenExistingSession();

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("requires an encrypted Matrix event");

    verify(sessionService, never()).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
    verify(matrixSynapseService, never()).sendMessage(MATRIX_ROOM_ID, MESSAGE, MATRIX_TOKEN);
  }

  @Test
  void rejectsPlaintextMatrixEvent() {
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn(MATRIX_TOKEN);
    when(matrixSynapseService.getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", MATRIX_EVENT_ID,
                    "sender", MATRIX_USER_ID,
                    "type", "m.room.message")));

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("not an encrypted Matrix event");

    verify(sessionService, never()).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
  }

  @Test
  void rejectsEncryptedEventFromDifferentSender() {
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn(MATRIX_TOKEN);
    when(matrixSynapseService.getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", MATRIX_EVENT_ID,
                    "sender", "@attacker:oriso.test",
                    "type", "m.room.encrypted")));

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("was not sent by enquiry user");

    verify(sessionService, never()).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
  }

  @Test
  void rejectsUnknownMatrixEvent() {
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn(MATRIX_TOKEN);
    when(matrixSynapseService.getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("Could not read Matrix enquiry event");

    verify(sessionService, never()).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
  }

  @Test
  void rejectsMatrixResponseWithDifferentEventId() {
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn(MATRIX_TOKEN);
    when(matrixSynapseService.getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", "$different-event",
                    "sender", MATRIX_USER_ID,
                    "type", "m.room.encrypted")));

    assertThatThrownBy(() -> facade.createEnquiryMessage(enquiryData))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessageContaining("did not match");

    verify(sessionService, never()).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
  }

  @Test
  void provisionsMissingMatrixRoomBeforeSending() {
    session.setMatrixRoomId(null);
    givenExistingSession();
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    when(matrixSynapseService.loginAsUserAccessToken(MATRIX_USER_ID)).thenReturn(MATRIX_TOKEN);
    when(matrixSynapseService.getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", MATRIX_EVENT_ID,
                    "sender", MATRIX_USER_ID,
                    "type", "m.room.encrypted")));
    org.mockito.Mockito.doAnswer(
            invocation -> {
              session.setMatrixRoomId(MATRIX_ROOM_ID);
              return null;
            })
        .when(agencyPreAssignmentRoomService)
        .ensureHoldingRoom(session, user);

    facade.createEnquiryMessage(enquiryData);

    verify(agencyPreAssignmentRoomService).ensureHoldingRoom(session, user);
    verify(matrixSynapseService).getRoomEvent(MATRIX_ROOM_ID, MATRIX_EVENT_ID, MATRIX_TOKEN);
  }

  @Test
  void appointmentEnquiryUpdatesSessionWithoutSendingMatrixMessage() {
    enquiryData.setConsultantEmail("consultant@example.test");
    givenExistingSession();

    var response = facade.createEnquiryMessage(enquiryData);

    assertThat(response.getMatrixRoomId()).isEqualTo(MATRIX_ROOM_ID);
    assertThat(response.getT()).isEmpty();
    verify(matrixSynapseService, never()).loginAsUserAccessToken(MATRIX_USER_ID);
    verify(matrixSynapseService, never()).sendMessage(MATRIX_ROOM_ID, MESSAGE, MATRIX_TOKEN);
    verify(sessionService).finalizeEnquiry(session, "de", MATRIX_ROOM_ID);
  }

  private Session finalized;

  private void givenExistingSession() {
    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(session));
    org.mockito.Mockito.lenient()
        .when(sessionService.finalizeEnquiry(session, "de", MATRIX_ROOM_ID))
        .thenAnswer(
            invocation -> {
              // A distinct row proves the facade continues with the finalized session.
              finalized = new Session();
              finalized.setId(session.getId());
              finalized.setAgencyId(session.getAgencyId());
              finalized.setUser(session.getUser());
              finalized.setRegistrationType(session.getRegistrationType());
              finalized.setIsConsultantDirectlySet(session.getIsConsultantDirectlySet());
              finalized.setMatrixRoomId(invocation.getArgument(2));
              finalized.setStatus(SessionStatus.NEW);
              return finalized;
            });
  }
}
