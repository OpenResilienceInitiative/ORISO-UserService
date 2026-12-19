package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.EventNotification;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.TeamDiscussion;
import de.caritas.cob.userservice.api.model.TeamDiscussionParticipant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.EventNotificationRepository;
import de.caritas.cob.userservice.api.port.out.NotificationRoomLevelRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionParticipantRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * WP-06 Activity Timeline (Slice 2, Tier 1) — coverage for the persisted "New client request"
 * ({@code request.new}) event and the structured params it carries (ADR-AT-01).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EventNotificationServiceTest {

  @InjectMocks private EventNotificationService eventNotificationService;
  @Mock private EventNotificationRepository eventNotificationRepository;
  @Mock private SessionRepository sessionRepository;
  @Mock private UserRepository userRepository;
  @Mock private ConsultantRepository consultantRepository;

  @Mock
  private org.springframework.beans.factory.ObjectProvider<MatrixCaseReplyActorAuthorizer>
      caseWriterAuthorizer;

  @Mock private IdentityTombstoneService identityTombstoneService;
  @Mock private EventNotificationDeduplicationWriter deduplicationWriter;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.MatrixFeedUpdateSignalService
      feedUpdateSignalService;

  // The real rule, not a mock: ConsultantDisplayNameResolver is the single place that decides
  // which counsellor name may be published (ADR-002 §2).
  @Spy
  private ConsultantDisplayNameResolver consultantDisplayNameResolver =
      new ConsultantDisplayNameResolver();

  @Captor private ArgumentCaptor<EventNotification> eventCaptor;

  private final ObjectMapper objectMapper = new ObjectMapper();

  private Session sessionMock() {
    Session session = mock(Session.class);
    when(session.getId()).thenReturn(100L);
    when(session.getTenantId()).thenReturn(7L);
    when(session.getAgencyId()).thenReturn(42L);
    when(session.getMainTopicId()).thenReturn(5L);
    when(session.getConsultingTypeId()).thenReturn(1);
    when(session.getMatrixRoomId()).thenReturn(null);
    when(session.getMatrixRoomId()).thenReturn("!room-1:matrix.example");
    return session;
  }

  // ---------------------------------------------------------------------------
  // createMentionNotifications (ORISO-UserService#1510)
  // ---------------------------------------------------------------------------

  private static final String MENTION_ROOM = "!room-1:matrix.example";
  private static final String MENTION_KEY = "message.new:$event-1";

  private PrivacyEnvelope mentionEnvelope() {
    return PrivacyEnvelope.builder().messageId("$event-1").contentClass("TEXT").build();
  }

  @Test
  void createMentionNotifications_writesTheMessageRowMarkedAsMention() throws Exception {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));

    eventNotificationService.createMentionNotifications(
        MENTION_ROOM, "sender", null, mentionEnvelope(), Set.of("colleague"));

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    EventNotification row = eventCaptor.getValue();
    assertEquals("colleague", row.getRecipientUserId());
    assertEquals("message.new", row.getEventType());
    assertEquals(MENTION_KEY, row.getDeduplicationKey());
    JsonNode params = objectMapper.readTree(row.getParams());
    assertThat(params.get("mentioned").asBoolean()).isTrue();
    assertThat(params.get("recipientRole").asText()).isEqualTo("consultant");
    // The colleague is not the conversation's counsellor, and still a counsellor.
    assertThat(row.getActionPath()).startsWith("/sessions/consultant/");
  }

  @Test
  void createMentionNotifications_writesNothingWhileTheRecipientSeesTheMainChat() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));
    eventNotificationService.updateActiveView("colleague", MENTION_ROOM, null, true, false);

    eventNotificationService.createMentionNotifications(
        MENTION_ROOM, "sender", null, mentionEnvelope(), Set.of("colleague"));

    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  @Test
  void createMentionNotifications_writesTheRowWhileASidePanelHidesTheMainChat() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));
    eventNotificationService.updateActiveView("colleague", MENTION_ROOM, "$thread", true, true);

    eventNotificationService.createMentionNotifications(
        MENTION_ROOM, "sender", null, mentionEnvelope(), Set.of("colleague"));

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertEquals("colleague", eventCaptor.getValue().getRecipientUserId());
  }

  @Test
  void createMentionNotifications_writesNothingWhileTheMentionedThreadFillsTheScreen() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));
    eventNotificationService.updateActiveView("colleague", MENTION_ROOM, "$thread", true, true);

    eventNotificationService.createMentionNotifications(
        MENTION_ROOM, "sender", "$thread", mentionEnvelope(), Set.of("colleague"));

    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  @Test
  void createMessageNotification_staysSuppressedWhileASidePanelHidesTheMainChat() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn("colleague");
    when(session.getConsultant()).thenReturn(consultant);
    eventNotificationService.updateActiveView("colleague", MENTION_ROOM, "$thread", true, true);

    eventNotificationService.createMessageNotificationFromRoom(
        MENTION_ROOM, "sender", mentionEnvelope());

    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  @Test
  void createMentionNotifications_marksTheThreadReplyRowInAThread() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));

    eventNotificationService.createMentionNotifications(
        MENTION_ROOM, "sender", "$root", mentionEnvelope(), Set.of("colleague"));

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertEquals("thread.reply.new:$event-1", eventCaptor.getValue().getDeduplicationKey());
  }

  /** The Matrix listener often wins: it writes the row and cannot read m.mentions. */
  @Test
  void createMentionNotifications_marksTheRowTheListenerWroteFirstAndTellsTheClient() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId(MENTION_ROOM)).thenReturn(Optional.of(session));
    when(eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            "colleague", MENTION_KEY))
        .thenReturn(true);
    when(deduplicationWriter.markMentionedInNewTransaction("colleague", MENTION_KEY, 100L))
        .thenReturn(true);

    eventNotificationService.createMentionNotifications(
        MENTION_ROOM, "sender", null, mentionEnvelope(), Set.of("colleague"));

    verify(deduplicationWriter, never()).persistInNewTransaction(any());
    verify(feedUpdateSignalService).signalFeedUpdated("colleague");
  }

  @Test
  void createMentionNotifications_writesNothingWithoutTheMatrixEventId() {
    eventNotificationService.createMentionNotifications(
        MENTION_ROOM,
        "sender",
        null,
        PrivacyEnvelope.builder().contentClass("TEXT").build(),
        Set.of("colleague"));

    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  // ---------------------------------------------------------------------------
  // buildCaseHandoverParams (#1010 task 1a)
  // ---------------------------------------------------------------------------

  @Test
  void buildCaseHandoverParams_carriesTheFieldsTheClientNeedsToRenderTheCard() throws Exception {
    Session session = sessionMock();

    String params =
        eventNotificationService.buildCaseHandoverParams(
            session, "Dr. Muster", "COUNSELLOR_IS_ILL", "Counsellor is ill", 88L);

    JsonNode parsed = objectMapper.readTree(params);
    assertThat(parsed.get("sessionId").asLong()).isEqualTo(100L);
    assertThat(parsed.get("roomRef").asText()).isEqualTo("!room-1:matrix.example");
    assertThat(parsed.get("requesterName").asText()).isEqualTo("Dr. Muster");
    assertThat(parsed.get("reasonCode").asText()).isEqualTo("COUNSELLOR_IS_ILL");
    assertThat(parsed.get("reasonLabel").asText()).isEqualTo("Counsellor is ill");
    assertThat(parsed.get("caseHandoverRequestId").asLong()).isEqualTo(88L);
  }

  @Test
  void buildCaseHandoverTakeoverParams_saysTakeoverButNeverTheReason() throws Exception {
    // FE#2494 *4: the advice seeker's card reads "möchte Ihren Fall übernehmen".
    JsonNode parsed =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandoverTakeoverParams(
                sessionMock(), "Jacqueline B.", 91L, "OPT_IN"));
    assertThat(parsed.get("accessType").asText()).isEqualTo("TAKEOVER");
    assertThat(parsed.get("caseHandoverRequestId").asLong()).isEqualTo(91L);
    assertThat(parsed.get("clientConsent").asText()).isEqualTo("OPT_IN");
    assertThat(parsed.has("reasonCode")).isFalse();
    assertThat(parsed.has("reasonLabel")).isFalse();
  }

  @Test
  void buildCaseHandBackParams_marksAHandBackAndOmitsAMissingName() throws Exception {
    // ORISO-Frontend#2934: the notification centre words the case going back, not a new owner.
    JsonNode named =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandBackParams(sessionMock(), "Jacqueline B."));
    assertThat(named.get("handBack").asBoolean()).isTrue();
    assertThat(named.get("accessType").asText()).isEqualTo("TAKEOVER");
    assertThat(named.get("requesterName").asText()).isEqualTo("Jacqueline B.");

    JsonNode nameless =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandBackParams(sessionMock(), null));
    assertThat(nameless.has("requesterName")).isFalse();
  }

  @Test
  void buildCaseHandoverParams_marksTheExistingConsentCardAsOptOutVariant() throws Exception {
    JsonNode parsed =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandoverParams(
                sessionMock(),
                "Dr. Muster",
                "COUNSELLOR_ASKED_FOR_ADVICE",
                "Rat benötigt",
                88L,
                "OPT_OUT"));

    assertThat(parsed.get("clientConsent").asText()).isEqualTo("OPT_OUT");
  }

  @Test
  void buildCaseHandoverParams_carriesTheFrozenAccessTypeForTheAdviceSeekersWording()
      throws Exception {
    JsonNode parsed =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandoverParams(
                sessionMock(), "Dr. Muster", null, null, 88L, "NONE", "CO_ACCESS"));

    assertThat(parsed.get("accessType").asText()).isEqualTo("CO_ACCESS");
    assertThat(parsed.get("clientConsent").asText()).isEqualTo("NONE");
  }

  /**
   * The params object is the replacement for the stored English sentence, so it must stay a set of
   * known keys. Nothing here may become a channel for the free text task 1a removed.
   */
  @Test
  void buildCaseHandoverParams_carriesNothingBeyondTheKnownKeys() throws Exception {
    JsonNode parsed =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandoverParams(
                sessionMock(), "Dr. Muster", "COUNSELLOR_IS_ILL", "Counsellor is ill", 88L));

    assertThat(parsed.fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder(
            "sessionId",
            "roomRef",
            "requesterName",
            "reasonCode",
            "reasonLabel",
            "caseHandoverRequestId",
            "conversationType");
  }

  @Test
  void buildCaseHandoverParams_omitsAbsentValuesRatherThanWritingNulls() throws Exception {
    JsonNode parsed =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandoverParams(
                sessionMock(), "Dr. Muster", null, null, null));

    assertThat(parsed.has("reasonCode")).isFalse();
    assertThat(parsed.has("reasonLabel")).isFalse();
    assertThat(parsed.has("caseHandoverRequestId")).isFalse();
  }

  @Test
  void buildCaseHandoverOfferParams_identifiesCaseRequestAndInitiatorWithoutReasonText()
      throws Exception {
    JsonNode parsed =
        objectMapper.readTree(
            eventNotificationService.buildCaseHandoverOfferParams(
                sessionMock(), "Current Owner", 88L));

    assertThat(parsed.fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder(
            "sessionId", "roomRef", "initiatorName", "caseHandoverRequestId", "conversationType");
    assertThat(parsed.get("conversationType").asText()).isEqualTo("AGENCY_COUNSELLING");
    assertThat(parsed.get("sessionId").asLong()).isEqualTo(100L);
    assertThat(parsed.get("caseHandoverRequestId").asLong()).isEqualTo(88L);
    assertThat(parsed.get("initiatorName").asText()).isEqualTo("Current Owner");
    assertThat(parsed.has("reasonCode")).isFalse();
    assertThat(parsed.has("explanation")).isFalse();
  }

  @Test
  void buildSessionScopedParams_carriesTheSessionReference() throws Exception {
    JsonNode parsed =
        objectMapper.readTree(eventNotificationService.buildSessionScopedParams(sessionMock()));

    assertThat(parsed.get("sessionId").asLong()).isEqualTo(100L);
    assertThat(parsed.get("roomRef").asText()).isEqualTo("!room-1:matrix.example");
  }

  // ---------------------------------------------------------------------------
  // createNewClientRequestNotifications
  // ---------------------------------------------------------------------------

  @Test
  void createNewClientRequestNotifications_persistsRequestNewEventPerRecipient() throws Exception {
    Session session = sessionMock();

    eventNotificationService.createNewClientRequestNotifications(
        session, List.of("consultant-a", "consultant-b"));

    verify(eventNotificationRepository, times(2)).save(eventCaptor.capture());
    List<EventNotification> saved = eventCaptor.getAllValues();

    EventNotification first = saved.get(0);
    assertEquals("request.new", first.getEventType());
    assertEquals(EventNotificationService.CATEGORY_SYSTEM, first.getCategory());
    assertEquals("New client request", first.getTitle());
    assertEquals("A new client request is waiting.", first.getText());
    assertEquals(Long.valueOf(100L), first.getSourceSessionId());
    assertEquals(Long.valueOf(7L), first.getTenantId());
    assertEquals(
        "/sessions/consultant/sessionPreview/!room-1:matrix.example/100", first.getActionPath());
    assertEquals("consultant-a", first.getRecipientUserId());
    assertEquals("consultant-b", saved.get(1).getRecipientUserId());

    assertNotNull(first.getParams());
    JsonNode params = objectMapper.readTree(first.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertEquals(42L, params.get("agencyId").asLong());
    assertEquals(5L, params.get("topicId").asLong());
    assertEquals(1, params.get("consultingTypeId").asInt());
  }

  @Test
  void createNewClientRequestNotifications_skipsBlankAndDeduplicatesRecipients() {
    Session session = sessionMock();

    eventNotificationService.createNewClientRequestNotifications(
        session, Arrays.asList("consultant-a", null, "  ", "consultant-a", "consultant-b"));

    // null/blank dropped, duplicate "consultant-a" collapsed -> 2 distinct recipients.
    verify(eventNotificationRepository, times(2)).save(any());
  }

  // ---------------------------------------------------------------------------
  // retireOpenEnquiryNotifications (ORISO-Frontend#1472)
  // ---------------------------------------------------------------------------

  @Test
  void retireOpenEnquiryNotifications_deletesOtherConsultantsEntriesAndNudgesTheirFeeds() {
    Session session = sessionMock();
    when(eventNotificationRepository.findOtherRecipientsOfSessionEvents(
            100L, EventNotificationService.OPEN_ENQUIRY_EVENT_TYPES, "consultant-a"))
        .thenReturn(List.of("consultant-b", "consultant-c"));

    eventNotificationService.retireOpenEnquiryNotifications(session, "consultant-a");

    verify(eventNotificationRepository)
        .deleteOpenEnquiryEvents(
            100L, EventNotificationService.OPEN_ENQUIRY_EVENT_TYPES, "consultant-a");
    verify(feedUpdateSignalService).signalFeedUpdated("consultant-b");
    verify(feedUpdateSignalService).signalFeedUpdated("consultant-c");
    verify(feedUpdateSignalService, never()).signalFeedUpdated("consultant-a");
  }

  @Test
  void retireOpenEnquiryNotifications_coversLiveChatWaitingRoomEntries() {
    assertTrue(EventNotificationService.OPEN_ENQUIRY_EVENT_TYPES.contains("request.new"));
    assertTrue(
        EventNotificationService.OPEN_ENQUIRY_EVENT_TYPES.contains("waiting_room.client.joined"));
  }

  @Test
  void retireOpenEnquiryNotifications_skipsDeleteWhenNobodyElseHoldsAnEntry() {
    Session session = sessionMock();
    when(eventNotificationRepository.findOtherRecipientsOfSessionEvents(any(), any(), any()))
        .thenReturn(List.of());

    eventNotificationService.retireOpenEnquiryNotifications(session, "consultant-a");

    verify(eventNotificationRepository, never()).deleteOpenEnquiryEvents(any(), any(), any());
    verify(feedUpdateSignalService, never()).signalFeedUpdated(any());
  }

  @Test
  void retireOpenEnquiryNotifications_neverFailsTheAcceptance() {
    Session session = sessionMock();
    when(eventNotificationRepository.findOtherRecipientsOfSessionEvents(any(), any(), any()))
        .thenThrow(new RuntimeException("db down"));

    assertDoesNotThrow(
        () -> eventNotificationService.retireOpenEnquiryNotifications(session, "consultant-a"));
  }

  @Test
  void retireOpenEnquiryNotifications_doesNothingWithoutSessionOrConsultant() {
    eventNotificationService.retireOpenEnquiryNotifications(null, "consultant-a");
    eventNotificationService.retireOpenEnquiryNotifications(sessionMock(), null);
    eventNotificationService.retireOpenEnquiryNotifications(sessionMock(), " ");

    verify(eventNotificationRepository, never())
        .findOtherRecipientsOfSessionEvents(any(), any(), any());
  }

  @Test
  void createNewClientRequestNotifications_doesNothingForNullInputs() {
    eventNotificationService.createNewClientRequestNotifications(null, List.of("consultant-a"));
    eventNotificationService.createNewClientRequestNotifications(sessionMock(), null);

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createNewClientRequestNotifications_swallowsExceptionForOneRecipientAndContinues() {
    Session session = sessionMock();
    when(eventNotificationRepository.save(any()))
        .thenThrow(new RuntimeException("DB error"))
        .thenReturn(mock(EventNotification.class));

    eventNotificationService.createNewClientRequestNotifications(
        session, List.of("consultant-a", "consultant-b"));

    verify(eventNotificationRepository, times(2)).save(any());
  }

  // ---------------------------------------------------------------------------
  // createWaitingRoomClientJoinedNotifications (anonymous live-chat waiting room)
  // ---------------------------------------------------------------------------

  @Test
  void createWaitingRoomClientJoinedNotifications_persistsEventPerRecipient() throws Exception {
    Session session = sessionMock();

    eventNotificationService.createWaitingRoomClientJoinedNotifications(
        session, List.of("consultant-a", "consultant-b"));

    verify(eventNotificationRepository, times(2)).save(eventCaptor.capture());
    EventNotification first = eventCaptor.getAllValues().get(0);
    assertEquals("waiting_room.client.joined", first.getEventType());
    assertEquals(EventNotificationService.CATEGORY_SYSTEM, first.getCategory());
    assertEquals("consultant-a", first.getRecipientUserId());
    assertEquals(Long.valueOf(100L), first.getSourceSessionId());
    assertEquals(
        "/sessions/consultant/sessionPreview/!room-1:matrix.example/100", first.getActionPath());
    assertEquals("consultant-b", eventCaptor.getAllValues().get(1).getRecipientUserId());

    JsonNode params = objectMapper.readTree(first.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertEquals(42L, params.get("agencyId").asLong());
    assertEquals(1, params.get("consultingTypeId").asInt());
  }

  @Test
  void createWaitingRoomClientJoinedNotifications_skipsBlankAndDeduplicatesRecipients() {
    eventNotificationService.createWaitingRoomClientJoinedNotifications(
        sessionMock(), Arrays.asList("consultant-a", null, "  ", "consultant-a", "consultant-b"));

    verify(eventNotificationRepository, times(2)).save(any());
  }

  @Test
  void createWaitingRoomClientJoinedNotifications_linksTheEnquiryListWhenNoRoomExists() {
    // #846: a waiting-room client has no Matrix room yet — the deep link must
    // land on the enquiry list, never be null (the frontend turned null into
    // the bare sessions root).
    Session session = sessionMock();
    when(session.getMatrixRoomId()).thenReturn(null);

    eventNotificationService.createWaitingRoomClientJoinedNotifications(
        session, List.of("consultant-a"));

    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertEquals("/sessions/consultant/sessionPreview", eventCaptor.getValue().getActionPath());
  }

  @Test
  void enquiryParamsCarryTheMatrixRoomReference() throws Exception {
    // #846: the frontend resolves rooms from params.roomRef instead of
    // string-splitting actionPath.
    eventNotificationService.createNewClientRequestNotifications(
        sessionMock(), List.of("consultant-a"));

    verify(eventNotificationRepository).save(eventCaptor.capture());
    JsonNode params = objectMapper.readTree(eventCaptor.getValue().getParams());
    assertEquals("!room-1:matrix.example", params.get("roomRef").asText());
  }

  @Test
  void allEmittedParamKeysStayInsideTheSharedFrontendContract() throws Exception {
    // #846 contract: every param key this service emits must be part of the
    // shared whitelist mirrored in ORISO-Frontend
    // (src/components/notificationsCenter/notificationActionTarget.ts,
    // EVENT_PARAM_KEYS). Keys outside the set are silently dropped there.
    java.util.Set<String> contract =
        java.util.Set.of(
            "sessionId",
            "sourceSessionId",
            "roomRef",
            "roomId",
            "agencyId",
            "topicId",
            "consultingTypeId",
            "senderName",
            "senderDisplayName",
            "contentClass",
            "recipientRole",
            "conversationType",
            "clientConsent",
            "threadRootId",
            "mentioned",
            "seriesId",
            "occurrenceIndex",
            "start",
            "callRoomId",
            "isVideo",
            "forcedScopeKey",
            // #1714 / FE#2494 *4: the team takeover consent card (CaseHandoverService). Ids,
            // display names and the access type, never the reason.
            "caseHandoverRequestId",
            "requesterName",
            "accessType",
            // ORISO-Frontend#2934: the case went back to a counsellor who had it before.
            "handBack",
            // #924: opaque Matrix event id, so a timeline card can correlate
            // with the exact message. An identifier, never content.
            "matrixEventId",
            // Content-only keys: not read by the frontend's action-target resolver
            // (parseEventActionParams drops them by design) — they are rendered via
            // the persisted title/text fallback. Listed here so the producer sweep
            // below stays exhaustive and any NEW unlisted key still fails the test.
            "consultantName",
            "supervisorName",
            // #1201: the counsellor rename entry carries only when the change happened; the old
            // and new names are gone from the payload, so no key may reappear here.
            "changedAt",
            // Frontend#876: planned maintenance notice (ServiceNoticeConfirmation); the frontend
            // renders the window and the status-page link from these.
            "campaignKey",
            "maintenanceDate",
            "maintenanceStart",
            "maintenanceEnd",
            "statusUrl",
            // FE#1952: which call the person knocks on (AUDIO / VIDEO). A medium, never content.
            "medium",
            // ORISO-Frontend#2252: which direct invitation a "Neuen Link anfragen" notice is
            // about, so the card can offer "Neuen Link senden". An id, never content.
            "linkId",
            // ORISO-UserService#1874: the absence-cancelled appointment travels as its id; the
            // Frontend loads its time through the appointment endpoint. Never a time here.
            "appointmentId",
            "reason",
            // ADDON_NOTIFICATION (oriso-addon/v1 contract, section 1): AddonNotificationService.
            // `actions` holds at most two buttons; their params are ids only, never content.
            "addon",
            "appId",
            "slot",
            "important",
            "title",
            "text",
            "actions");
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    Consultant consultant = mock(Consultant.class);
    when(consultant.getFirstName()).thenReturn("Carla");
    when(consultant.getLastName()).thenReturn("Consult");

    eventNotificationService.createNewClientRequestNotifications(session, List.of("consultant-a"));
    eventNotificationService.createWaitingRoomClientJoinedNotifications(
        session, List.of("consultant-a"));
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", "body");
    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", "body", "$thread-1");
    eventNotificationService.createInquiryAcceptedNotification(session, consultant);
    eventNotificationService.createSupervisorAddedNotification(session, "asker-1", "Sue Pervisor");
    eventNotificationService.createSupervisorAssignedNotification(session, "consultant-b");
    eventNotificationService.createSupervisorRemovedNotification(
        session, "asker-1", "Sue Pervisor");
    eventNotificationService.createCounselorRenamedNotification(session, "asker-1");
    var cancelled = mock(SessionAppointment.class);
    when(cancelled.getSession()).thenReturn(session);
    when(cancelled.getId()).thenReturn(UUID.randomUUID());
    eventNotificationService.createAppointmentCancelledForAbsenceNotification(cancelled);
    eventNotificationService.createCallKnockRequestedNotification(
        directLinkConversation(), knock(31L, "VIDEO"));
    eventNotificationService.createDirectInvitationRenewalRequestedNotification(
        directLinkConversation(), 41L, "asker-1", "token-1");
    // Envelope-bearing producers emit `matrixEventId` and take the dedup path,
    // so without this call and the second captor below the sweep would never
    // see the one key #924 added.
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example",
        "someone-else",
        PrivacyEnvelope.builder()
            .messageId("$event-1:matrix.example")
            .contentClass("TEXT")
            .build());
    // Frontend#876: the planned maintenance notice is produced outside this service
    // (ServiceNoticeConfirmation) but lands in the same feed; sweep it too.
    sweepPlannedServiceNoticeFeedEntry();
    sweepAddonNotificationFeedEntry();

    verify(eventNotificationRepository, org.mockito.Mockito.atLeast(9)).save(eventCaptor.capture());
    List<EventNotification> emitted = new java.util.ArrayList<>(eventCaptor.getAllValues());
    ArgumentCaptor<EventNotification> dedupCaptor =
        ArgumentCaptor.forClass(EventNotification.class);
    verify(deduplicationWriter, org.mockito.Mockito.atLeastOnce())
        .persistInNewTransaction(dedupCaptor.capture());
    emitted.addAll(dedupCaptor.getAllValues());

    assertTrue(
        emitted.stream()
            .anyMatch(
                saved -> saved.getParams() != null && saved.getParams().contains("matrixEventId")),
        "the sweep never exercised matrixEventId, so it proves nothing about that key");
    assertTrue(
        emitted.stream()
            .anyMatch(
                saved ->
                    "service.notice.planned".equals(saved.getEventType())
                        && saved.getParams() != null),
        "the sweep never exercised the planned service notice producer");
    assertTrue(
        emitted.stream()
            .anyMatch(saved -> saved.getParams() != null && saved.getParams().contains("linkId")),
        "the sweep never exercised the direct invitation renewal request producer");
    assertTrue(
        emitted.stream()
            .anyMatch(saved -> saved.getParams() != null && saved.getParams().contains("actions")),
        "the sweep never exercised the add-on notification actions");
    List<String> emittedParams = new java.util.ArrayList<>();
    for (EventNotification saved : emitted) {
      if (saved.getParams() != null) {
        emittedParams.add(saved.getParams());
      }
    }
    // FE#2494 *4: CaseHandoverService hands this builder's output to createEvent, so the sweep
    // checks it directly.
    emittedParams.add(
        eventNotificationService.buildCaseHandoverTakeoverParams(
            session, "Dr. Muster", 88L, "OPT_IN"));
    // ORISO-Frontend#2934: the hand-back params, named and nameless, go to createEvent too.
    emittedParams.add(eventNotificationService.buildCaseHandBackParams(session, "Dr. Muster"));
    emittedParams.add(eventNotificationService.buildCaseHandBackParams(session, null));
    for (String serialized : emittedParams) {
      JsonNode params = objectMapper.readTree(serialized);
      params
          .fieldNames()
          .forEachRemaining(
              key ->
                  assertTrue(contract.contains(key), "param key outside shared contract: " + key));
    }
  }

  /** An add-on notification with actions, as AddonNotificationService stores it. */
  private void sweepAddonNotificationFeedEntry() {
    var consultant = new Consultant();
    consultant.setId("consultant-a");
    consultant.setTenantId(1L);
    when(consultantRepository.findActiveByIdForUpdate("consultant-a"))
        .thenReturn(Optional.of(consultant));
    when(eventNotificationRepository.save(any())).thenAnswer(call -> call.getArgument(0));
    var target =
        new de.caritas.cob.userservice.api.adapters.web.dto.AddonNotificationRequestDTO.Target(
            "documentation", "consultant.session", Map.of("reminder", "r-1", "answer", "yes"));
    new AddonNotificationService(
            userRepository,
            consultantRepository,
            eventNotificationService,
            mock(AddonNotificationMailer.class))
        .create(
            new de.caritas.cob.userservice.api.adapters.web.dto.AddonNotificationRequestDTO(
                "consultant-a",
                1L,
                "documentation",
                "documentation",
                "consultant.session",
                100L,
                false,
                Map.of("de", "Termin dokumentieren"),
                Map.of("de", "Der Termin ist vorbei."),
                List.of(
                    new de.caritas.cob.userservice.api.adapters.web.dto.AddonNotificationRequestDTO
                        .Action(Map.of("de", "Ja"), target))));
  }

  /** Repeats a confirmed planned notice, which re-writes its feed entry through this service. */
  private void sweepPlannedServiceNoticeFeedEntry() {
    var campaigns =
        mock(de.caritas.cob.userservice.api.port.out.ServiceNoticeCampaignRepository.class);
    var recipients =
        mock(de.caritas.cob.userservice.api.port.out.ServiceNoticeRecipientRepository.class);
    var campaign = new de.caritas.cob.userservice.api.model.ServiceNoticeCampaign();
    campaign.setId(7L);
    campaign.setCampaignKey("maint-2026-10-15");
    campaign.setStatus("CONFIRMED");
    campaign.setMaintenanceDate(java.time.LocalDate.of(2026, 10, 15));
    campaign.setMaintenanceStart(java.time.LocalTime.of(22, 0));
    campaign.setMaintenanceEnd(java.time.LocalTime.of(23, 30));
    campaign.setStatusUrl("https://status.example.org/");
    campaign.setCreatedByUserId("operator-1");
    var row = new de.caritas.cob.userservice.api.model.ServiceNoticeRecipient();
    row.setId(1L);
    row.setCampaignId(7L);
    row.setRecipientId("agency-admin-1");
    row.setTenantId(1L);
    row.setMailStatus(
        de.caritas.cob.userservice.api.model.ServiceNoticeRecipient.MailStatus.values()[0]);
    when(campaigns.findByCampaignKeyForUpdate("maint-2026-10-15"))
        .thenReturn(Optional.of(campaign));
    when(recipients.findByCampaignIdOrderById(7L)).thenReturn(List.of(row));

    new de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeConfirmation(
            campaigns,
            recipients,
            mock(de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeAudience.class),
            eventNotificationService,
            mock(org.springframework.transaction.PlatformTransactionManager.class))
        .confirm("maint-2026-10-15", 1, "operator-1");
  }

  @Test
  void createWaitingRoomClientJoinedNotifications_doesNothingForNullInputs() {
    eventNotificationService.createWaitingRoomClientJoinedNotifications(
        null, List.of("consultant-a"));
    eventNotificationService.createWaitingRoomClientJoinedNotifications(sessionMock(), null);

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createWaitingRoomClientJoinedNotifications_swallowsExceptionForOneRecipientAndContinues() {
    when(eventNotificationRepository.save(any()))
        .thenThrow(new RuntimeException("DB error"))
        .thenReturn(mock(EventNotification.class));

    eventNotificationService.createWaitingRoomClientJoinedNotifications(
        sessionMock(), List.of("consultant-a", "consultant-b"));

    verify(eventNotificationRepository, times(2)).save(any());
  }

  // ---------------------------------------------------------------------------
  // createAppointmentCancelledForAbsenceNotification (ORISO-UserService#1874)
  // ---------------------------------------------------------------------------

  @Test
  void absenceCancellation_storesTheAppointmentIdButNoTimeInThePlaintextFeed() throws Exception {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    var appointmentId = UUID.fromString("6f1c2b1e-1111-4222-8333-944455556666");
    var appointment = mock(SessionAppointment.class);
    when(appointment.getSession()).thenReturn(session);
    when(appointment.getId()).thenReturn(appointmentId);
    when(appointment.getStartTime()).thenReturn(Instant.parse("2026-12-10T09:00:00Z"));
    when(appointment.getEndTime()).thenReturn(Instant.parse("2026-12-10T10:00:00Z"));

    eventNotificationService.createAppointmentCancelledForAbsenceNotification(appointment);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("appointment.cancelled.absence", saved.getEventType());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(appointmentId.toString(), params.get("appointmentId").asText());
    assertEquals("COUNSELLOR_ABSENT", params.get("reason").asText());
    assertFalse(params.has("startTime"));
    assertFalse(params.has("endTime"));
    assertFalse(saved.getParams().contains("2026-12-10"));
    assertFalse(saved.getText().contains("2026-12-10"));
  }

  // ---------------------------------------------------------------------------
  // createInquiryAcceptedNotification
  // ---------------------------------------------------------------------------

  @Test
  void createInquiryAcceptedNotification_setsSessionAndConsultantNameParams() throws Exception {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    Consultant consultant = mock(Consultant.class);
    when(consultant.getDisplayName()).thenReturn("Jane Doe");

    eventNotificationService.createInquiryAcceptedNotification(session, consultant);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("inquiry.accepted", saved.getEventType());
    assertEquals("asker-1", saved.getRecipientUserId());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertEquals("Jane Doe", params.get("consultantName").asText());
  }

  @Test
  void createInquiryAcceptedNotification_doesNothingForNullSession() {
    eventNotificationService.createInquiryAcceptedNotification(null, mock(Consultant.class));
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createInquiryAcceptedNotification_doesNothingWhenUserIsNull() {
    Session session = mock(Session.class);
    when(session.getUser()).thenReturn(null);
    eventNotificationService.createInquiryAcceptedNotification(session, mock(Consultant.class));
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createInquiryAcceptedNotification_doesNothingWhenUserIdIsNull() {
    Session session = mock(Session.class);
    User user = mock(User.class);
    when(session.getUser()).thenReturn(user);
    when(user.getUserId()).thenReturn(null);
    eventNotificationService.createInquiryAcceptedNotification(session, mock(Consultant.class));
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createInquiryAcceptedNotification_usesTheUsernameWhenTheDisplayNameIsEncoded()
      throws Exception {
    // #1201: this test asserted `"Jane Real Name"` before -- an encoded pseudonym renders as noise,
    // so the ladder skipped it and reached for the real name. The username is the right rung.
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    Consultant consultant =
        Consultant.builder()
            .id("counsellor-1")
            .username("beraterin1")
            .displayName("enc.someCrypticallyEncodedValue")
            .firstName("Jane")
            .lastName("Realname")
            .email("jane@example.org")
            .build();

    eventNotificationService.createInquiryAcceptedNotification(session, consultant);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    JsonNode params = objectMapper.readTree(eventCaptor.getValue().getParams());
    assertEquals("beraterin1", params.get("consultantName").asText());
    assertThat(eventCaptor.getValue().getText()).doesNotContain("Jane", "Realname");
  }

  @Test
  void createInquiryAcceptedNotification_returnsCounselorWhenNoPublishableNameExists()
      throws Exception {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    Consultant consultant =
        Consultant.builder()
            .id("counsellor-1")
            .username("")
            .displayName("enc.encodedDisplayName")
            .firstName("Jane")
            .lastName("Realname")
            .email("jane@example.org")
            .build();

    eventNotificationService.createInquiryAcceptedNotification(session, consultant);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    JsonNode params = objectMapper.readTree(eventCaptor.getValue().getParams());
    assertEquals("Counselor", params.get("consultantName").asText());
    assertThat(eventCaptor.getValue().getText()).doesNotContain("Jane", "Realname");
  }

  // ---------------------------------------------------------------------------
  // createSupervisorAddedNotification
  // ---------------------------------------------------------------------------

  @Test
  void createSupervisorAddedNotification_setsSessionAndSupervisorNameParams() throws Exception {
    eventNotificationService.createSupervisorAddedNotification(
        sessionMock(), "asker-1", "Sam Supervisor");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("supervisor.added", saved.getEventType());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertEquals("Sam Supervisor", params.get("supervisorName").asText());
  }

  /**
   * ORISO-Frontend#2934: without a public display name the controller passes no name, so the advice
   * seeker's entry neither names a login nor reads "null ...".
   */
  @Test
  void supervisorEntries_withoutAName_useTheNeutralWordingAndNoNameParams() throws Exception {
    eventNotificationService.createSupervisorAddedNotification(sessionMock(), "asker-1", null);
    eventNotificationService.createSupervisorRemovedNotification(sessionMock(), "asker-1", null);
    eventNotificationService.createSupervisorReplacedNotification(
        sessionMock(), "asker-1", null, null);

    verify(eventNotificationRepository, times(3)).save(eventCaptor.capture());
    for (EventNotification saved : eventCaptor.getAllValues()) {
      assertTrue(saved.getText().startsWith("A supervisor "), saved.getText());
      assertFalse(saved.getText().contains("null"), saved.getText());
      JsonNode params = objectMapper.readTree(saved.getParams());
      assertFalse(params.has("supervisorName"));
      assertFalse(params.has("previousSupervisorName"));
    }
    assertTrue(eventCaptor.getAllValues().get(2).getText().contains("the previous supervisor"));
  }

  // ---------------------------------------------------------------------------
  // createSupervisorAssignedNotification
  // ---------------------------------------------------------------------------

  @Test
  void replacementLinksTheAdviceSeekerToTheUserView() {
    var session = sessionMock();
    var owner = new de.caritas.cob.userservice.api.model.Consultant();
    owner.setId("owner");
    when(session.getConsultant()).thenReturn(owner);
    eventNotificationService.createSupervisorReplacedNotification(
        session, "client", "Patty", "Selma");
    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertEquals(
        "/sessions/user/view/!room-1:matrix.example/100", eventCaptor.getValue().getActionPath());
  }

  @Test
  void replacementLinksTheAssignedCounsellorToTheConsultantView() {
    var session = sessionMock();
    var owner = new de.caritas.cob.userservice.api.model.Consultant();
    owner.setId("owner");
    when(session.getConsultant()).thenReturn(owner);
    eventNotificationService.createSupervisorReplacedNotification(
        session, "owner", "Patty", "Selma");
    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertEquals(
        "/sessions/consultant/sessionView/!room-1:matrix.example/100",
        eventCaptor.getValue().getActionPath());
  }

  @Test
  void createSupervisorAssignedNotification_setsParamsAndConsultantActionPath() throws Exception {
    eventNotificationService.createSupervisorAssignedNotification(sessionMock(), "consultant-x");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("supervisor.assigned", saved.getEventType());
    assertEquals("consultant-x", saved.getRecipientUserId());
    assertEquals(
        "/sessions/consultant/sessionView/!room-1:matrix.example/100", saved.getActionPath());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
  }

  @Test
  void createSupervisorAssignedNotification_doesNothingForBlankRecipient() {
    eventNotificationService.createSupervisorAssignedNotification(sessionMock(), "  ");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createSupervisorAssignedNotification_doesNothingForNullSession() {
    eventNotificationService.createSupervisorAssignedNotification(null, "consultant-x");
    verify(eventNotificationRepository, never()).save(any());
  }

  // ---------------------------------------------------------------------------
  // createSupervisorRemovedNotification
  // ---------------------------------------------------------------------------

  @Test
  void createSupervisorRemovedNotification_setsSessionAndSupervisorNameParams() throws Exception {
    eventNotificationService.createSupervisorRemovedNotification(
        sessionMock(), "user-1", "Sam Supervisor");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("supervisor.removed", saved.getEventType());
    assertEquals("user-1", saved.getRecipientUserId());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertEquals("Sam Supervisor", params.get("supervisorName").asText());
  }

  @Test
  void createSupervisorRemovedNotification_doesNothingForNullSession() {
    eventNotificationService.createSupervisorRemovedNotification(null, "user-1", "Sam");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createSupervisorRemovedNotification_doesNothingForNullRecipient() {
    eventNotificationService.createSupervisorRemovedNotification(sessionMock(), null, "Sam");
    verify(eventNotificationRepository, never()).save(any());
  }

  // ---------------------------------------------------------------------------
  // ADR-002 §2 / #1201: resolveConsultantName used to fall back to getFullName(). It feeds three
  // advice-seeker feeds -- the inquiry.accepted entry, every message notification and every thread
  // reply -- so the fallback quietly became the real name for every counsellor with no pseudonym.
  // ---------------------------------------------------------------------------

  @Test
  void createInquiryAcceptedNotification_neverFallsBackToTheRealName_When_NoPseudonymIsSet()
      throws Exception {
    Session session = sessionMock();
    User adviceSeeker = mock(User.class);
    when(adviceSeeker.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(adviceSeeker);

    eventNotificationService.createInquiryAcceptedNotification(
        session, counsellorWithoutPseudonym());

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertThat(saved.getText()).contains("beraterin1").doesNotContain("Angela", "Musterfrau");
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertThat(params.get("consultantName").asText()).isEqualTo("beraterin1");
  }

  @Test
  void createMessageNotificationFromRoom_neverFallsBackToTheRealName_When_NoPseudonymIsSet() {
    // The highest-volume path: the sender label is resolved from the database whenever the Matrix
    // sync loop delivers a message without a display name.
    Session session = sessionMock();
    User adviceSeeker = mock(User.class);
    when(adviceSeeker.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(adviceSeeker);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("counsellor-1"))
        .thenReturn(Optional.of(counsellorWithoutPseudonym()));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "counsellor-1", "body");

    verify(eventNotificationRepository, org.mockito.Mockito.atLeastOnce())
        .save(eventCaptor.capture());
    assertThat(eventCaptor.getAllValues())
        .allSatisfy(
            saved -> {
              assertThat(saved.getText()).doesNotContain("Angela", "Musterfrau");
              assertThat(saved.getParams()).doesNotContain("Angela", "Musterfrau");
            });
  }

  /** A counsellor with a real name and no pseudonym: the username is all that may be published. */
  private Consultant counsellorWithoutPseudonym() {
    return Consultant.builder()
        .id("counsellor-1")
        .username("beraterin1")
        .firstName("Angela")
        .lastName("Musterfrau")
        .displayName(null)
        .email("angela@example.org")
        .build();
  }

  // ---------------------------------------------------------------------------
  // createCounselorRenamedNotification
  // ---------------------------------------------------------------------------

  @Test
  void createCounselorRenamedNotification_carriesNoCounsellorNameAtAll() throws Exception {
    // ADR-002 §2 / #1201: the recipient is the advice seeker. The predecessor of this test asserted
    // that params.oldName and params.newName held both names -- it required the disclosure.
    eventNotificationService.createCounselorRenamedNotification(sessionMock(), "asker-1");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("counselor.renamed", saved.getEventType());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertThat(params.has("oldName")).isFalse();
    assertThat(params.has("newName")).isFalse();
    assertThat(saved.getText())
        .isEqualTo("The name shown for your counselor in chat #100 has changed.");
  }

  @Test
  void createCounselorRenamedNotification_doesNothingForNullSession() {
    eventNotificationService.createCounselorRenamedNotification(null, "user-1");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createCounselorRenamedNotification_doesNothingForBlankRecipient() {
    eventNotificationService.createCounselorRenamedNotification(sessionMock(), "  ");
    verify(eventNotificationRepository, never()).save(any());
  }

  // ---------------------------------------------------------------------------
  // createMessageNotificationFromRoom — routing and guards
  // ---------------------------------------------------------------------------

  @Test
  void createMessageNotificationFromRoom_setsParamsAndNeverLeaksMessageBody() throws Exception {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", "secret message body");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    EventNotification saved = eventCaptor.getValue();
    assertEquals("message.new", saved.getEventType());
    assertEquals("asker-1", saved.getRecipientUserId());
    JsonNode params = objectMapper.readTree(saved.getParams());
    assertEquals(100L, params.get("sessionId").asLong());
    assertEquals("user", params.get("recipientRole").asText());
    assertTrue(params.has("senderName"));
    // ADR-AT-01: params carry only non-content metadata — never the message preview/body.
    assertFalse(saved.getParams().contains("secret message body"));
  }

  @Test
  void createMessageNotificationFromRoom_doesNothingForNullRoomId() {
    eventNotificationService.createMessageNotificationFromRoom(null, "sender", "msg");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_doesNothingForBlankRoomId() {
    eventNotificationService.createMessageNotificationFromRoom("  ", "sender", "msg");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_doesNothingWhenSessionNotFound() {
    when(sessionRepository.findByMatrixRoomId("unknown-room")).thenReturn(Optional.empty());
    eventNotificationService.createMessageNotificationFromRoom("unknown-room", "sender", "msg");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_filtersSystemNotificationMessages() {
    Session session = sessionMock();
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "[SYSTEM_NOTIFICATION] room created");

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_usesMatrixRoomIdLookupWhenMatrixRoomTrue() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!matrix-room-id")).thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!matrix-room-id", "sender", "hello");

    verify(sessionRepository).findByMatrixRoomId("!matrix-room-id");
    verify(eventNotificationRepository).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_suppressesNotificationWhenRecipientIsActiveInRoom() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "hello");

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_deliversWhenActiveViewHeartbeatExpired() {
    AtomicLong nowNanos = new AtomicLong();
    eventNotificationService.setMonotonicNanosForTesting(nowNanos::get);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    nowNanos.set(java.time.Duration.ofSeconds(30).toNanos());
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "hello after browser close");

    verify(eventNotificationRepository).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_suppressesConcurrentHeartbeatAtExpiry() {
    AtomicLong nowNanos = new AtomicLong();
    AtomicBoolean refreshOnExpiryCheck = new AtomicBoolean();
    AtomicBoolean refreshing = new AtomicBoolean();
    eventNotificationService.setMonotonicNanosForTesting(
        () -> {
          if (refreshOnExpiryCheck.get() && refreshing.compareAndSet(false, true)) {
            eventNotificationService.updateActiveView(
                "asker-1", "!room-1:matrix.example", null, true);
            refreshing.set(false);
            refreshOnExpiryCheck.set(false);
          }
          return nowNanos.get();
        });

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    nowNanos.set(java.time.Duration.ofSeconds(30).toNanos());
    refreshOnExpiryCheck.set(true);

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "heartbeat won expiry race");

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_heartbeatRefreshExtendsActiveView() {
    AtomicLong nowNanos = new AtomicLong();
    eventNotificationService.setMonotonicNanosForTesting(nowNanos::get);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    nowNanos.set(java.time.Duration.ofSeconds(20).toNanos());
    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    nowNanos.set(java.time.Duration.ofSeconds(40).toNanos());
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "still actively viewed");

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_doesNotSuppressWhenUserIsInDifferentRoom() {
    eventNotificationService.updateActiveView("asker-1", "different-room", null, true);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "msg");

    verify(eventNotificationRepository).save(any());
  }

  @Test
  void createMessageNotificationFromRoom_consultantReceivesNotificationWhenNotSender() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn("consultant-1");
    when(session.getConsultant()).thenReturn(consultant);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    // sender is the user — consultant should receive notification, not user
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "asker-1", "hello");

    verify(eventNotificationRepository, times(1)).save(eventCaptor.capture());
    assertEquals("consultant-1", eventCaptor.getValue().getRecipientUserId());
  }

  // ---------------------------------------------------------------------------
  // createThreadReplyNotificationFromRoom
  // ---------------------------------------------------------------------------

  @Test
  void createThreadReplyNotificationFromRoom_doesNothingForBlankRoomId() {
    eventNotificationService.createThreadReplyNotificationFromRoom(
        "  ", "sender", "reply", "thread-1");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createThreadReplyNotificationFromRoom_doesNothingWhenSessionNotFound() {
    when(sessionRepository.findByMatrixRoomId("missing-room")).thenReturn(Optional.empty());
    eventNotificationService.createThreadReplyNotificationFromRoom(
        "missing-room", "sender", "reply", "thread-1");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createThreadReplyNotificationFromRoom_suppressesWhenUserActiveInSameThread() {
    eventNotificationService.updateActiveView(
        "asker-1", "!room-1:matrix.example", "thread-root-1", true);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "reply", "thread-root-1");

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createThreadReplyNotificationFromRoom_deliversWhenActiveViewHeartbeatExpired() {
    AtomicLong nowNanos = new AtomicLong();
    eventNotificationService.setMonotonicNanosForTesting(nowNanos::get);
    eventNotificationService.updateActiveView(
        "asker-1", "!room-1:matrix.example", "thread-root-1", true);
    nowNanos.set(java.time.Duration.ofSeconds(31).toNanos());

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "reply", "thread-root-1");

    verify(eventNotificationRepository).save(any());
  }

  @Test
  void createThreadReplyNotificationFromRoom_doesNotSuppressWhenThreadRootIdMismatch() {
    eventNotificationService.updateActiveView(
        "asker-1", "!room-1:matrix.example", "thread-root-1", true);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "reply", "different-thread");

    verify(eventNotificationRepository).save(any());
  }

  // ---------------------------------------------------------------------------
  // getFeed — page and perPage clamping
  // ---------------------------------------------------------------------------

  @Test
  void getFeed_clampsNegativePageToZeroAndOverLimitPerPageToHundred() {
    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of());
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(any())).thenReturn(0L);

    var result = eventNotificationService.getFeed("user-1", -5, 999);

    assertThat(result.getPage()).isEqualTo(0);
    assertThat(result.getPerPage()).isEqualTo(100);
  }

  @Test
  void getFeed_clampsZeroPerPageToOne() {
    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of());
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(any())).thenReturn(0L);

    var result = eventNotificationService.getFeed("user-1", 0, 0);

    assertThat(result.getPerPage()).isEqualTo(1);
  }

  // ---------------------------------------------------------------------------
  // markAsRead
  // ---------------------------------------------------------------------------

  @Test
  void markAsRead_doesNotSaveWhenNotificationAlreadyRead() {
    EventNotification alreadyRead = mock(EventNotification.class);
    when(alreadyRead.getReadDate()).thenReturn(LocalDateTime.now());
    when(eventNotificationRepository.findByIdAndRecipientUserId(42L, "user-1"))
        .thenReturn(Optional.of(alreadyRead));

    eventNotificationService.markAsRead("user-1", 42L);

    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void markAsRead_savesWhenNotificationIsUnread() {
    EventNotification unread = mock(EventNotification.class);
    when(unread.getReadDate()).thenReturn(null);
    when(eventNotificationRepository.findByIdAndRecipientUserId(42L, "user-1"))
        .thenReturn(Optional.of(unread));

    LocalDate before = LocalDate.now(ZoneOffset.UTC);
    eventNotificationService.markAsRead("user-1", 42L);

    var value = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(unread).setReadDate(value.capture());
    assertCurrentUtcReadDay(value.getValue(), before);
    verify(eventNotificationRepository).save(unread);
  }

  @Test
  void markAsRead_usesUtcWhenTheServerIsStillOnThePreviousDate() {
    Clock utc = Clock.fixed(Instant.parse("2026-11-21T00:10:00Z"), ZoneOffset.UTC);
    Clock local = utc.withZone(ZoneOffset.ofHours(-8));
    assertThat(LocalDate.now(local)).isEqualTo(LocalDate.of(2026, 11, 20));
    var unread = new EventNotification();
    when(eventNotificationRepository.findByIdAndRecipientUserId(42L, "user-1"))
        .thenReturn(Optional.of(unread));

    try (var clocks = Mockito.mockStatic(Clock.class, Mockito.CALLS_REAL_METHODS)) {
      clocks.when(() -> Clock.system(ZoneOffset.UTC)).thenReturn(utc);
      clocks.when(Clock::systemDefaultZone).thenReturn(local);
      eventNotificationService.markAsRead("user-1", 42L);
    }

    assertThat(unread.getReadDate()).isEqualTo(LocalDate.of(2026, 11, 21).atStartOfDay());
  }

  // ---------------------------------------------------------------------------
  // markAllAsRead
  // ---------------------------------------------------------------------------

  @Test
  void markAllAsRead_doesNothingWhenNoUnreadNotifications() {
    when(eventNotificationRepository.findByRecipientUserIdAndReadDateIsNull("user-1"))
        .thenReturn(List.of());

    eventNotificationService.markAllAsRead("user-1");

    verify(eventNotificationRepository, never()).saveAll(any());
  }

  @Test
  void markAllAsRead_setsReadDateOnAllUnreadAndSaves() {
    EventNotification n1 = mock(EventNotification.class);
    EventNotification n2 = mock(EventNotification.class);
    when(eventNotificationRepository.findByRecipientUserIdAndReadDateIsNull("user-1"))
        .thenReturn(List.of(n1, n2));

    LocalDate before = LocalDate.now(ZoneOffset.UTC);
    eventNotificationService.markAllAsRead("user-1");

    var value = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(n1).setReadDate(value.capture());
    LocalDateTime sameDay = value.getValue();
    assertCurrentUtcReadDay(sameDay, before);
    verify(n2).setReadDate(sameDay);
    verify(eventNotificationRepository).saveAll(List.of(n1, n2));
  }

  // ---------------------------------------------------------------------------
  // clearFeed
  // ---------------------------------------------------------------------------

  @Test
  void clearFeed_delegatesToDeleteByRecipientUserId() {
    eventNotificationService.clearFeed("user-1");
    verify(eventNotificationRepository).deleteByRecipientUserId("user-1");
  }

  // ---------------------------------------------------------------------------
  // updateActiveView
  // ---------------------------------------------------------------------------

  @Test
  void updateActiveView_doesNothingForBlankUserId() {
    // No exception and no state change that would suppress future notifications
    eventNotificationService.updateActiveView("  ", "room-1", null, true);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "msg");

    // Notification must still be delivered — blank userId never registered any suppression
    verify(eventNotificationRepository).save(any());
  }

  @Test
  void updateActiveView_removesViewWhenActiveFalse() {
    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, false);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "msg");

    verify(eventNotificationRepository).save(any());
  }

  @Test
  void updateActiveView_removesViewWhenRoomIdIsBlankEvenIfActiveTrue() {
    eventNotificationService.updateActiveView("asker-1", "!room-1:matrix.example", null, true);
    eventNotificationService.updateActiveView("asker-1", "  ", null, true);

    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "msg");

    verify(eventNotificationRepository).save(any());
  }

  // ---------------------------------------------------------------------------
  // createEvent — low-level builder guards
  // ---------------------------------------------------------------------------

  @Test
  void createEvent_doesNothingForBlankRecipientUserId() {
    eventNotificationService.createEvent(
        "  ", "message.new", EventNotificationService.CATEGORY_MESSAGE, "T", "B", null, 1L, 1L);
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void createEvent_defaultsToCategorySystemWhenNullCategoryPassed() {
    eventNotificationService.createEvent(
        "user-1", "message.new", null, "Title", "Text", null, 1L, 1L);
    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertEquals(EventNotificationService.CATEGORY_SYSTEM, eventCaptor.getValue().getCategory());
  }

  @Test
  void messageEventsWithTheSameMatrixEventIdCollapseToOneRow() {
    // #942: the Matrix sync listener and the frontend POST both announce the
    // same message — the event-id-derived dedup key keeps exactly one row.
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            "asker-1", "message.new:$evt-1"))
        .thenReturn(false, true);
    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder()
            .messageId("$evt-1")
            .roomId("!room-1:matrix.example")
            .senderId("someone-else")
            .build();

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", null, false, envelope);
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", null, false, envelope);

    verify(deduplicationWriter, times(1)).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getDeduplicationKey()).isEqualTo("message.new:$evt-1");
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void overlongMatrixEventIdPersistsUnconditionallyInsteadOfSilentlyDropping() {
    // #942 review: deduplication_key is VARCHAR(191). An oversized client-supplied
    // event id must not reach createEventOnce, where the truncation failure would be
    // misread as "already persisted" and the notification silently dropped.
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder()
            .messageId("$" + "x".repeat(250))
            .roomId("!room-1:matrix.example")
            .senderId("someone-else")
            .build();

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", null, false, envelope);

    verify(eventNotificationRepository).save(any());
    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  @Test
  void messageEventsWithoutAMatrixEventIdStillPersistUnconditionally() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "someone-else", "body");

    verify(eventNotificationRepository).save(any());
    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  // ---------------------------------------------------------------------------
  // createCallKnockRequestedNotification (FE#1952: direct-link knock reaches the counsellor)
  // ---------------------------------------------------------------------------

  private Session directLinkConversation() {
    var counsellor = new Consultant();
    counsellor.setId("link-owner");
    var session = new Session();
    session.setId(500L);
    session.setTenantId(7L);
    session.setMatrixRoomId("!direct:matrix.example");
    session.setConsultant(counsellor);
    return session;
  }

  private static de.caritas.cob.userservice.api.model.GroupChatJoinRequest knock(
      Long id, String medium) {
    return de.caritas.cob.userservice.api.model.GroupChatJoinRequest.builder()
        .id(id)
        .sessionId(500L)
        .userId("asker-1")
        .medium(medium)
        .build();
  }

  @Test
  void callKnockRequested_tellsTheCounsellorOfTheConversationWhoKnocksOnWhichCall()
      throws Exception {
    eventNotificationService.createCallKnockRequestedNotification(
        directLinkConversation(), knock(31L, "VIDEO"));

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    var event = eventCaptor.getValue();
    assertThat(event.getRecipientUserId()).isEqualTo("link-owner");
    assertThat(event.getEventType()).isEqualTo("call.knock.requested");
    assertThat(event.getCategory()).isEqualTo(EventNotificationService.CATEGORY_SYSTEM);
    assertThat(event.getSourceSessionId()).isEqualTo(500L);
    assertThat(event.getTenantId()).isEqualTo(7L);
    // The counsellor opens the conversation, where they start the call and let the person in.
    assertThat(event.getActionPath())
        .isEqualTo("/sessions/consultant/sessionView/!direct:matrix.example/500");
    // One entry per knock: a second delivery of the same knock never rings twice.
    assertThat(event.getDeduplicationKey()).isEqualTo("call.knock.requested:31");
    JsonNode params = objectMapper.readTree(event.getParams());
    assertThat(params.get("medium").asText()).isEqualTo("VIDEO");
    assertThat(params.get("sessionId").asLong()).isEqualTo(500L);
    assertThat(params.get("roomRef").asText()).isEqualTo("!direct:matrix.example");
    // Nothing that names the person: the card says "someone is knocking".
    assertThat(event.getParams()).doesNotContain("asker-1");
  }

  @Test
  void callKnockRequested_isSkippedWithoutACounsellorOrKnockId() {
    var unassigned = directLinkConversation();
    unassigned.setConsultant(null);

    eventNotificationService.createCallKnockRequestedNotification(unassigned, knock(31L, "AUDIO"));
    eventNotificationService.createCallKnockRequestedNotification(
        directLinkConversation(), knock(null, "AUDIO"));
    eventNotificationService.createCallKnockRequestedNotification(null, knock(31L, "AUDIO"));

    verifyNoInteractions(deduplicationWriter);
    verify(eventNotificationRepository, never()).save(any());
  }

  @Test
  void callKnockRequested_neverBreaksTheKnock_When_TheEntryCannotBeWritten() {
    Mockito.doThrow(new IllegalStateException("db down"))
        .when(deduplicationWriter)
        .persistInNewTransaction(any());

    eventNotificationService.createCallKnockRequestedNotification(
        directLinkConversation(), knock(31L, "VIDEO"));

    verify(deduplicationWriter).persistInNewTransaction(any());
  }

  @Test
  void topicDuplicateStarted_isWrittenOncePerPairForTheExistingCounsellor() throws Exception {
    var counsellor = new Consultant();
    counsellor.setId("old-counsellor");
    var existing = new Session();
    existing.setId(5L);
    existing.setTenantId(7L);
    existing.setMainTopicId(3L);
    existing.setConsultant(counsellor);
    existing.setMatrixRoomId("!old:matrix");
    existing.setPostcode("79098");
    when(eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            "old-counsellor", "topic_duplicate.started:5:9"))
        .thenReturn(false, true);

    assertThat(eventNotificationService.createTopicDuplicateStartedNotification(existing, 9L))
        .isTrue();
    assertThat(eventNotificationService.createTopicDuplicateStartedNotification(existing, 9L))
        .isFalse();

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    var event = eventCaptor.getValue();
    assertThat(event.getRecipientUserId()).isEqualTo("old-counsellor");
    assertThat(event.getEventType()).isEqualTo("topic_duplicate.started");
    assertThat(event.getActionPath()).isEqualTo("/sessions/consultant/sessionView/!old:matrix/5");
    assertThat(event.getSourceSessionId()).isEqualTo(5L);
    assertThat(event.getTenantId()).isEqualTo(7L);
    assertThat(event.getDeduplicationKey()).isEqualTo("topic_duplicate.started:5:9");
    assertThat(objectMapper.readTree(event.getParams()))
        .isEqualTo(
            objectMapper
                .createObjectNode()
                .put("conversationType", "AGENCY_COUNSELLING")
                .put("sessionId", 5)
                .put("roomRef", "!old:matrix")
                .put("topicId", 3));
  }

  @Test
  void topicDuplicateStarted_removalDeletesExactlyThePairMarker() {
    var counsellor = new Consultant();
    counsellor.setId("old-counsellor");
    var existing = new Session();
    existing.setId(5L);
    existing.setConsultant(counsellor);

    eventNotificationService.removeTopicDuplicateStartedNotification(existing, 9L);

    verify(deduplicationWriter)
        .deleteInNewTransaction("old-counsellor", "topic_duplicate.started:5:9");
  }

  @Test
  void topicDuplicateStarted_removalWithoutCounsellorDeletesNothing() {
    var existing = new Session();
    existing.setId(5L);

    eventNotificationService.removeTopicDuplicateStartedNotification(existing, 9L);

    verify(deduplicationWriter, never()).deleteInNewTransaction(any(), any());
  }

  @Test
  void topicDuplicateStarted_withoutValidCounsellorWritesNothing() {
    var existing = new Session();
    existing.setId(5L);

    assertThat(eventNotificationService.createTopicDuplicateStartedNotification(existing, 9L))
        .isFalse();

    var counsellor = new Consultant();
    existing.setConsultant(counsellor);
    assertThat(eventNotificationService.createTopicDuplicateStartedNotification(existing, 9L))
        .isFalse();

    counsellor.setId(" ");
    assertThat(eventNotificationService.createTopicDuplicateStartedNotification(existing, 9L))
        .isFalse();
    verify(deduplicationWriter, never()).persistInNewTransaction(any());
  }

  @Test
  void createEventOnce_persistsTheDeduplicationKeyOnlyOnce() {
    when(eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            "consultant-1", "group-chat:reminder:42:0"))
        .thenReturn(false, true);

    eventNotificationService.createEventOnce(
        "group-chat:reminder:42:0",
        "consultant-1",
        "group_chat.reminder",
        EventNotificationService.CATEGORY_SYSTEM,
        "Reminder",
        "Soon",
        "{\"seriesId\":42}",
        null,
        42L,
        null);
    eventNotificationService.createEventOnce(
        "group-chat:reminder:42:0",
        "consultant-1",
        "group_chat.reminder",
        EventNotificationService.CATEGORY_SYSTEM,
        "Reminder",
        "Soon",
        "{\"seriesId\":42}",
        null,
        42L,
        null);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getDeduplicationKey()).isEqualTo("group-chat:reminder:42:0");
  }

  // ---------------------------------------------------------------------------
  // Message notification metadata
  // ---------------------------------------------------------------------------

  @Test
  void createMessageNotificationFromRoom_doesNotIncludeMessageBody() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", "secret body");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    String text = eventCaptor.getValue().getText();
    assertThat(text).contains("sent a new message");
    assertThat(text).doesNotContain("secret body");
    assertThat(text).doesNotContain("[content hidden]");
  }

  // ---------------------------------------------------------------------------
  // resolveSenderName paths (exercised via createMessageNotificationFromRoom)
  // ---------------------------------------------------------------------------

  @Test
  void resolveSenderName_resolvesTheSenderFromTheDatabaseRatherThanFromTheCaller() {
    // #1201: this test asserted that a caller-supplied "Alice Consultant" reached the stored row.
    // The parameter it used is gone -- the server identifies the sender itself. The end-to-end
    // proof that a client cannot smuggle a name in through the REST body lives in
    // EventNotificationControllerTest.
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender-id"))
        .thenReturn(Optional.of(counsellorWithoutPseudonym()));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender-id", "msg", false);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getParams())
        .contains("beraterin1")
        .doesNotContain("Angela", "Musterfrau");
  }

  @Test
  void resolveSenderName_fallsBackToConsultantRepositoryWhenNoDisplayName() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    Consultant consultant = mock(Consultant.class);
    when(consultant.getDisplayName()).thenReturn("Bob Smith");
    when(consultantRepository.findByIdAndDeleteDateIsNull("consultant-sender"))
        .thenReturn(Optional.of(consultant));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "consultant-sender", "msg");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getParams()).contains("Bob Smith");
  }

  @Test
  void resolveSenderName_fallsBackToUserRepositoryWhenNotConsultant() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    User senderUser = mock(User.class);
    when(senderUser.getUsername()).thenReturn("carol-user");
    when(consultantRepository.findByIdAndDeleteDateIsNull("user-sender"))
        .thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("user-sender"))
        .thenReturn(Optional.of(senderUser));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "user-sender", "msg");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getParams()).contains("carol-user");
  }

  /*
   * Frank, 4 Dec 2026: no "Anon"/"User" placeholder. Asker usernames are stored encoded
   * (enc.<base32>), so the old "looks encoded → User" rule named every advice seeker "User" in
   * the counsellor's notification. The decoded User-ID handle is the name; an account handle or
   * an unreadable value is never shown.
   */
  @ParameterizedTest
  @MethodSource("senderUsernames")
  void resolveSenderName_showsTheUsernameButNeverAnAccountHandle(String stored, String expected) {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    User senderUser = mock(User.class);
    when(senderUser.getUsername()).thenReturn(stored);
    when(consultantRepository.findByIdAndDeleteDateIsNull("asker-sender"))
        .thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("asker-sender"))
        .thenReturn(Optional.of(senderUser));

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "asker-sender", "msg");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    String params = eventCaptor.getValue().getParams();
    assertThat(params).contains("\"senderName\":\"" + expected + "\"");
  }

  static Stream<Arguments> senderUsernames() {
    UsernameTranscoder transcoder = new UsernameTranscoder();
    return Stream.of(
        Arguments.of("anon_7", "anon_7"),
        Arguments.of(transcoder.encodeUsername("robbe_aven_9676"), "robbe_aven_9676"),
        Arguments.of(transcoder.encodeUsername("anon_7"), "anon_7"),
        Arguments.of("Schneeeulewilhelmineausdemnorden", "Schneeeulewilhelmineausdemnorden"),
        Arguments.of(transcoder.encodeUsername("kim@example.org"), "Someone"),
        Arguments.of(transcoder.encodeUsername("kim_at_example.org"), "Someone"),
        Arguments.of(transcoder.encodeUsername("@kim:matrix.example"), "Someone"),
        Arguments.of(
            "enc."
                + transcoder.base32EncodeAndReplacePlaceholder(
                    transcoder.encodeUsername("kim"), "."),
            "Someone"),
        Arguments.of("enc.!!!!", "Someone"));
  }

  @Test
  void resolveSenderName_returnsSomeoneWhenAllRepoLookupsFail() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("unknown")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("unknown")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("unknown")).thenReturn(Optional.empty());

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "unknown", "msg");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getParams()).contains("Someone");
  }

  // ---------------------------------------------------------------------------
  // getFeed — toItem mapping (hit previously uncovered toItem path)
  // ---------------------------------------------------------------------------

  @Test
  void getFeed_mapsNotificationsToItemsWithReadAtAndCreatedAt() {
    EventNotification n = new EventNotification();
    n.setId(99L);
    n.setEventType("message.new");
    n.setCategory(EventNotificationService.CATEGORY_MESSAGE);
    n.setTitle("New message");
    n.setText("hello");
    n.setParams("{\"sessionId\":1}");
    n.setActionPath("/sessions/user/view/room/1");
    n.setSourceSessionId(1L);
    n.setReadDate(LocalDateTime.of(2026, 1, 1, 12, 0));
    n.setCreateDate(LocalDateTime.of(2026, 1, 1, 11, 0));

    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of(n));
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(any())).thenReturn(0L);

    var result = eventNotificationService.getFeed("user-1", 0, 10);

    assertThat(result.getItems()).hasSize(1);
    var item = result.getItems().get(0);
    assertThat(item.getId()).isEqualTo(99L);
    assertThat(item.getEventType()).isEqualTo("message.new");
    assertThat(item.getReadAt()).isEqualTo("2026-01-01T00:00Z");
    assertThat(item.getCreatedAt()).isEqualTo("2026-01-01T11:00Z");
  }

  @Test
  void getFeed_keepsLegacyMessageEventWithoutMatrixEventIdReadable() {
    EventNotification legacy = new EventNotification();
    legacy.setId(100L);
    legacy.setEventType("message.new");
    legacy.setCategory(EventNotificationService.CATEGORY_MESSAGE);
    legacy.setTitle("New message");
    legacy.setText("You received a new message.");
    legacy.setParams(null);
    legacy.setCreateDate(LocalDateTime.of(2026, 1, 1, 11, 0));
    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of(legacy));
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(any())).thenReturn(1L);

    var result = eventNotificationService.getFeed("user-1", 0, 10);

    assertThat(result.getItems())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.getParams()).isNull();
              assertThat(item.getEventType()).isEqualTo("message.new");
              assertThat(item.getTitle()).isEqualTo("New message");
              assertThat(item.getText()).isEqualTo("You received a new message.");
              assertThat(item.getCreatedAt()).isNotNull();
            });
  }

  @Test
  void getFeed_setsReadAtNullWhenNotificationIsUnread() {
    EventNotification n = new EventNotification();
    n.setId(1L);
    n.setEventType("request.new");
    n.setCategory(EventNotificationService.CATEGORY_SYSTEM);
    n.setTitle("T");
    n.setText("B");
    n.setCreateDate(LocalDateTime.now());
    n.setReadDate(null);

    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of(n));
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(any())).thenReturn(1L);

    var result = eventNotificationService.getFeed("user-1", 0, 10);

    assertThat(result.getItems().get(0).getReadAt()).isNull();
    assertThat(result.getUnreadCount()).isEqualTo(1L);
  }

  // ---------------------------------------------------------------------------
  // Thread reply notification metadata
  // ---------------------------------------------------------------------------

  @Test
  void createThreadReplyNotificationFromRoom_neverPersistsPreviewOrParentPreview() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "my reply text", "thread-1", false, "parent message");

    verify(eventNotificationRepository).save(eventCaptor.capture());
    String text = eventCaptor.getValue().getText();
    assertThat(text).contains("replied in a thread");
    assertThat(text).doesNotContain("my reply text");
    assertThat(text).doesNotContain("parent message");
  }

  @Test
  void createThreadReplyNotificationFromRoom_emptyPreviewStaysGeneric() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", null, "thread-1", false, null, null);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    String text = eventCaptor.getValue().getText();
    assertThat(text).contains("replied in a thread");
    assertThat(text).doesNotContain("messageId");
  }

  // ---------------------------------------------------------------------------
  // Untested delegator overloads — PrivacyEnvelope variants
  // ---------------------------------------------------------------------------

  @Test
  void createMessageNotificationFromRoom_envelopeOverloadDelegatesAndCreatesNotification() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("msg-1").contentClass("IMAGE").build();
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", envelope);

    // #942: envelope events carry a Matrix event id and persist through the
    // dedup writer instead of a plain save.
    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getEventType()).isEqualTo("message.new");
  }

  @Test
  void createMessageNotificationFromRoom_exposesOpaqueMatrixEventIdInParams() throws Exception {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("$event-1:matrix.example").contentClass("TEXT").build();

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", envelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    JsonNode params = objectMapper.readTree(eventCaptor.getValue().getParams());
    assertThat(params.path("matrixEventId").asText()).isEqualTo("$event-1:matrix.example");
  }

  @Test
  void createMessageNotificationFromRoom_deduplicatesSameMatrixEventForRecipient() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());
    when(eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            org.mockito.ArgumentMatchers.eq("asker-1"), anyString()))
        .thenReturn(false, true);
    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("$event-1:matrix.example").contentClass("TEXT").build();

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", envelope);
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", envelope);

    verify(deduplicationWriter, times(1)).persistInNewTransaction(any(EventNotification.class));
  }

  @Test
  void createMessageNotificationFromRoom_usesSharedEventKeyForDistinctRecipients() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn("consultant-1");
    when(session.getUser()).thenReturn(user);
    when(session.getConsultant()).thenReturn(consultant);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("external-sender"))
        .thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("external-sender"))
        .thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("external-sender"))
        .thenReturn(Optional.empty());
    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("$shared-event").contentClass("TEXT").build();

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "external-sender", envelope);

    verify(deduplicationWriter, times(2)).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getAllValues())
        .extracting(EventNotification::getRecipientUserId)
        .containsExactlyInAnyOrder("asker-1", "consultant-1");
    assertThat(eventCaptor.getAllValues())
        .extracting(EventNotification::getDeduplicationKey)
        .containsOnly(eventCaptor.getAllValues().get(0).getDeduplicationKey());
  }

  @Test
  void createMessageNotificationFromRoom_keepsOversizedEventIdInParamsWithoutDeduplicating()
      throws Exception {
    /*
     * #942 chose to persist unconditionally when the deduplication key would
     * exceed the column, rather than hashing it: an oversized key fails the
     * insert with a truncation error that the dedup path misreads as "already
     * persisted", which loses the notification outright.
     *
     * What #924 needs from that path is unchanged — the opaque event id must
     * still reach the params, or the card has nothing to correlate against.
     */
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());
    String opaqueEventId = "$" + "event".repeat(100);
    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId(opaqueEventId).contentClass("TEXT").build();

    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", envelope);

    verifyNoInteractions(deduplicationWriter);
    verify(eventNotificationRepository).save(eventCaptor.capture());
    JsonNode params = objectMapper.readTree(eventCaptor.getValue().getParams());
    assertThat(params.path("matrixEventId").asText()).isEqualTo(opaqueEventId);
  }

  @Test
  void createThreadReplyNotificationFromRoom_envelopeOverloadDelegatesAndCreatesNotification() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("msg-2").contentClass("FILE").build();
    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "thread-root-1", envelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getEventType()).isEqualTo("thread.reply.new");
    assertThat(eventCaptor.getValue().getText()).contains("file");
  }

  @Test
  void createThreadReplyNotificationFromRoom_exposesOpaqueMatrixEventIdInParams() throws Exception {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("$reply-1:matrix.example").contentClass("TEXT").build();

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "$thread-root", envelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    JsonNode params = objectMapper.readTree(eventCaptor.getValue().getParams());
    assertThat(params.path("matrixEventId").asText()).isEqualTo("$reply-1:matrix.example");
  }

  @Test
  void createThreadReplyNotificationFromRoom_deduplicatesSameMatrixEventForRecipient() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());
    when(eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            org.mockito.ArgumentMatchers.eq("asker-1"), anyString()))
        .thenReturn(false, true);
    PrivacyEnvelope envelope =
        PrivacyEnvelope.builder().messageId("$reply-1:matrix.example").contentClass("TEXT").build();

    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "$thread-root", envelope);
    eventNotificationService.createThreadReplyNotificationFromRoom(
        "!room-1:matrix.example", "sender", "$thread-root", envelope);

    verify(deduplicationWriter, times(1)).persistInNewTransaction(any(EventNotification.class));
  }

  // ---------------------------------------------------------------------------
  // contentLabel — via NONE preview mode (shows contentLabel in text)
  // ---------------------------------------------------------------------------

  @Test
  void createMessageNotificationFromRoom_usesContentClassAsLabel() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope imageEnvelope =
        PrivacyEnvelope.builder().messageId("m1").contentClass("IMAGE").build();
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", null, false, imageEnvelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getText()).contains("image");
  }

  @Test
  void createMessageNotificationFromRoom_fileContentClassLabelIsFile() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope fileEnvelope =
        PrivacyEnvelope.builder().messageId("m2").contentClass("FILE").build();
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", null, false, fileEnvelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getText()).contains("file");
  }

  @Test
  void createMessageNotificationFromRoom_audioContentClassLabelIsAudioMessage() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope audioEnvelope =
        PrivacyEnvelope.builder().messageId("m3").contentClass("AUDIO").build();
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", null, false, audioEnvelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getText()).contains("audio message");
  }

  @Test
  void createMessageNotificationFromRoom_videoContentClassLabelIsVideoMessage() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope videoEnvelope =
        PrivacyEnvelope.builder().messageId("m4").contentClass("VIDEO").build();
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", null, false, videoEnvelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    assertThat(eventCaptor.getValue().getText()).contains("video message");
  }

  // ---------------------------------------------------------------------------
  // normalizePreview — long message truncation
  // ---------------------------------------------------------------------------

  @Test
  void createMessageNotificationFromRoom_doesNotPersistLongPreview() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    String longMessage = "A".repeat(150);
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", longMessage);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    String text = eventCaptor.getValue().getText();
    assertThat(text).contains("sent a new message");
    assertThat(text).doesNotContain("A".repeat(118));
  }

  // ---------------------------------------------------------------------------
  // buildMessageNotificationText FULL with empty preview (messageId fallback)
  // ---------------------------------------------------------------------------

  @Test
  void createMessageNotificationFromRoom_emptyPreviewKeepsEventIdOutOfText() {
    Session session = sessionMock();
    User user = mock(User.class);
    when(user.getUserId()).thenReturn("asker-1");
    when(session.getUser()).thenReturn(user);
    when(sessionRepository.findByMatrixRoomId("!room-1:matrix.example"))
        .thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(userRepository.findByUserIdAndDeleteDateIsNull("sender")).thenReturn(Optional.empty());
    when(identityTombstoneService.resolveDisplayLabel("sender")).thenReturn(Optional.empty());

    PrivacyEnvelope envelope = PrivacyEnvelope.builder().messageId("evt-123").build();
    eventNotificationService.createMessageNotificationFromRoom(
        "!room-1:matrix.example", "sender", null, false, envelope);

    verify(deduplicationWriter).persistInNewTransaction(eventCaptor.capture());
    String text = eventCaptor.getValue().getText();
    assertThat(text).contains("sent a new message");
    assertThat(text).doesNotContain("evt-123");
  }

  @Test
  void createFirstResponseNotification_persistsSessionIdAndRoomRefInParams() throws Exception {
    /* ORISO-UserService#926: the frontend resolves the chat to open out of
    `params`. Without them the Erstantwort's one timeline entry still renders
    and leads nowhere — the person is told something happened and given no way
    back to it. */
    var user = new User();
    user.setUserId("asker-1");
    var session = new Session();
    session.setId(4711L);
    session.setUser(user);
    session.setMatrixRoomId("!room:matrix.test");

    eventNotificationService.createFirstResponseNotification(session);

    verify(eventNotificationRepository).save(eventCaptor.capture());
    var saved = eventCaptor.getValue();
    assertThat(saved.getEventType()).isEqualTo("first_response.received");
    assertThat(saved.getRecipientUserId()).isEqualTo("asker-1");

    JsonNode params = new ObjectMapper().readTree(saved.getParams());
    assertThat(params.get("sessionId").asLong()).isEqualTo(4711L);
    assertThat(params.get("roomRef").asText()).isEqualTo("!room:matrix.test");
  }

  @Test
  void createFirstResponseNotification_writesNothingWithoutAnAdviceSeeker() {
    var session = new Session();
    session.setId(4712L);

    eventNotificationService.createFirstResponseNotification(session);

    verify(eventNotificationRepository, never()).save(any());
  }

  // ---------------------------------------------------------------------------
  // #1377 slice 7 — unread total with exclusions, bulk read by event type
  // ---------------------------------------------------------------------------

  @Test
  void countUnread_withoutExclusions_usesPlainCount() {
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull("user-1"))
        .thenReturn(9L);

    assertThat(eventNotificationService.countUnread("user-1", java.util.Set.of())).isEqualTo(9L);
    assertThat(eventNotificationService.countUnread("user-1", null)).isEqualTo(9L);
    verify(eventNotificationRepository, never())
        .countByRecipientUserIdAndReadDateIsNullAndEventTypeNotIn(any(), any());
  }

  @Test
  void countUnread_withExclusions_trimsAndDedupesBeforeQuerying() {
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNullAndEventTypeNotIn(
            "user-1", new java.util.TreeSet<>(java.util.Set.of("call.missed", "supervisor.added"))))
        .thenReturn(4L);

    long count =
        eventNotificationService.countUnread(
            "user-1", java.util.Set.of(" call.missed ", "supervisor.added", "", "call.missed"));

    assertThat(count).isEqualTo(4L);
  }

  @Test
  void getFeed_withExclusions_echoesThemAndUsesTheExcludingCount() {
    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of());
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNullAndEventTypeNotIn(
            any(), any()))
        .thenReturn(2L);

    var result =
        eventNotificationService.getFeed("user-1", 0, 50, java.util.Set.of("supervisor.added"));

    assertThat(result.getUnreadCount()).isEqualTo(2L);
    assertThat(result.getExcludedEventTypes()).containsExactly("supervisor.added");
    verify(eventNotificationRepository, never()).countByRecipientUserIdAndReadDateIsNull(any());
  }

  @Test
  void getFeed_withoutExclusions_echoesAnEmptyList() {
    when(eventNotificationRepository.findByRecipientUserIdOrderByCreateDateDescIdDesc(any(), any()))
        .thenReturn(List.of());
    when(eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(any())).thenReturn(1L);

    var result = eventNotificationService.getFeed("user-1", 0, 50);

    assertThat(result.getUnreadCount()).isEqualTo(1L);
    assertThat(result.getExcludedEventTypes()).isEmpty();
  }

  @Test
  void markAsReadByEventTypes_runsOneBulkUpdateAndReportsItsCount() {
    var types = Set.of("supervisor.added");
    when(eventNotificationRepository.markReadByEventTypes(
            org.mockito.ArgumentMatchers.eq("user-1"),
            org.mockito.ArgumentMatchers.eq(types),
            any()))
        .thenReturn(2);

    LocalDate before = LocalDate.now(ZoneOffset.UTC);
    int updated =
        eventNotificationService.markAsReadByEventTypes(
            "user-1", Set.of(" supervisor.added ", "supervisor.added"));

    var value = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(eventNotificationRepository)
        .markReadByEventTypes(
            org.mockito.ArgumentMatchers.eq("user-1"),
            org.mockito.ArgumentMatchers.eq(types),
            value.capture());
    assertCurrentUtcReadDay(value.getValue(), before);
    assertThat(updated).isEqualTo(2);
    verify(eventNotificationRepository, never()).saveAll(any());
  }

  private static void assertCurrentUtcReadDay(LocalDateTime value, LocalDate before) {
    assertThat(value).isNotNull();
    assertThat(value).isEqualTo(value.toLocalDate().atStartOfDay());
    assertThat(value.toLocalDate()).isBetween(before, LocalDate.now(ZoneOffset.UTC));
  }

  @Test
  void markAsReadByEventTypes_emptyTypes_touchesNothing() {
    assertThat(eventNotificationService.markAsReadByEventTypes("user-1", java.util.Set.of()))
        .isZero();
    assertThat(eventNotificationService.markAsReadByEventTypes("user-1", null)).isZero();
    // A non-empty set that normalises to nothing (blank/null entries) is a no-op too.
    assertThat(
            eventNotificationService.markAsReadByEventTypes(
                "user-1", new java.util.HashSet<>(java.util.Arrays.asList(null, "  "))))
        .isZero();
    verify(eventNotificationRepository, never()).markReadByEventTypes(any(), any(), any());
  }

  // ---------------------------------------------------------------------------
  // ORISO-Frontend#1824 slice S6: backend proof for the writable Timeline preview.
  //
  // The preview never PATCHes /active-view, so a counsellor whose only "view" is the preview must
  // keep receiving Timeline entries. Suppression is a property of the recipient's own active view
  // and is scoped to that exact room (and, for thread replies, that exact thread). The supervision
  // side room and the team discussion are documented in docs/timeline-active-view-suppression.md.
  // ---------------------------------------------------------------------------

  private static final String S6_ROOM_A = "!room-a:matrix.example";
  private static final String S6_ROOM_B = "!room-b:matrix.example";
  private static final String S6_SIDE_ROOM = "!supervision-side:matrix.example";
  private static final String S6_TEAM_ROOM = "!team-discussion:matrix.example";
  private static final String S6_ASKER = "asker-1";
  private static final String S6_COUNSELLOR = "consultant-1";
  private static final String S6_SUPERVISOR = "supervisor-1";

  /** A 1:1 session between {@link #S6_ASKER} and {@link #S6_COUNSELLOR} on the given room. */
  private Session s6OneToOneSession(long sessionId, String roomId) {
    Session session = new Session();
    session.setId(sessionId);
    session.setTenantId(7L);
    session.setMatrixRoomId(roomId);
    User asker = new User();
    asker.setUserId(S6_ASKER);
    session.setUser(asker);
    Consultant counsellor = new Consultant();
    counsellor.setId(S6_COUNSELLOR);
    session.setConsultant(counsellor);
    when(sessionRepository.findByMatrixRoomId(roomId)).thenReturn(Optional.of(session));
    return session;
  }

  private static PrivacyEnvelope s6Message(String matrixEventId) {
    return PrivacyEnvelope.builder().messageId(matrixEventId).contentClass("TEXT").build();
  }

  /** Every Timeline row persisted so far, through either the deduplicated or the plain path. */
  private List<EventNotification> s6PersistedRows() {
    List<EventNotification> rows = new ArrayList<>();
    for (var invocation : Mockito.mockingDetails(deduplicationWriter).getInvocations()) {
      if ("persistInNewTransaction".equals(invocation.getMethod().getName())) {
        rows.add(invocation.getArgument(0));
      }
    }
    for (var invocation : Mockito.mockingDetails(eventNotificationRepository).getInvocations()) {
      if ("save".equals(invocation.getMethod().getName())) {
        rows.add(invocation.getArgument(0));
      }
    }
    return rows;
  }

  private List<EventNotification> s6RowsFor(String recipientUserId) {
    return s6PersistedRows().stream()
        .filter(row -> recipientUserId.equals(row.getRecipientUserId()))
        .toList();
  }

  @Test
  void s6_noActiveView_eachMessageCreatesItsOwnMessageNewForTheCounsellor() {
    s6OneToOneSession(100L, S6_ROOM_A);

    // The counsellor only has the Timeline preview open: no active-view PATCH was ever sent.
    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, s6Message("$m1"));
    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, s6Message("$m2"));
    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, s6Message("$m3"));

    assertThat(s6RowsFor(S6_COUNSELLOR))
        .extracting(EventNotification::getEventType, EventNotification::getDeduplicationKey)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("message.new", "message.new:$m1"),
            org.assertj.core.groups.Tuple.tuple("message.new", "message.new:$m2"),
            org.assertj.core.groups.Tuple.tuple("message.new", "message.new:$m3"));
    // The sender never gets an entry for their own message.
    assertThat(s6RowsFor(S6_ASKER)).isEmpty();
  }

  @Test
  void s6_activeViewOnAnotherRoom_suppressesNeitherMessageNewNorThreadReplyNew() {
    s6OneToOneSession(100L, S6_ROOM_A);
    // The counsellor reads room B in the real chat (main timeline and a thread of it).
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_B, "$root-b", true);

    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, s6Message("$m1"));
    eventNotificationService.createThreadReplyNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, "$root-b", s6Message("$r1"));

    assertThat(s6RowsFor(S6_COUNSELLOR))
        .extracting(EventNotification::getEventType)
        .containsExactly("message.new", "thread.reply.new");
  }

  @Test
  void s6_activeViewOnSameRoomButAnotherThread_doesNotSuppressThreadReplyNew() {
    s6OneToOneSession(100L, S6_ROOM_A);
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_A, "$root-1", true);

    eventNotificationService.createThreadReplyNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, "$root-2", s6Message("$r1"));

    assertThat(s6RowsFor(S6_COUNSELLOR))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getEventType()).isEqualTo("thread.reply.new");
              assertThat(row.getParams()).contains("\"threadRootId\":\"$root-2\"");
            });
  }

  @Test
  void s6_activeViewOnMainTimelineOfSameRoom_suppressesMessageNewButNotThreadReplyNew() {
    s6OneToOneSession(100L, S6_ROOM_A);
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_A, null, true);

    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, s6Message("$m1"));
    eventNotificationService.createThreadReplyNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, "$root-1", s6Message("$r1"));

    assertThat(s6RowsFor(S6_COUNSELLOR))
        .extracting(EventNotification::getEventType)
        .containsExactly("thread.reply.new");
  }

  /** Positive control: the only combination that silences a thread reply. */
  @Test
  void s6_activeViewOnSameRoomAndSameThread_suppressesForThatRecipientOnly() {
    s6OneToOneSession(100L, S6_ROOM_A);
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_A, "$root-1", true);

    // A third party (e.g. a supervisor posting without the supervisor flag) writes in the thread
    // and on the main timeline: the counsellor reading that thread gets nothing for room A, the
    // advice seeker, who has no active view, gets both entries.
    eventNotificationService.createThreadReplyNotificationFromRoom(
        S6_ROOM_A, S6_SUPERVISOR, "$root-1", s6Message("$r1"));
    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_SUPERVISOR, s6Message("$m1"));

    assertThat(s6RowsFor(S6_COUNSELLOR)).isEmpty();
    assertThat(s6RowsFor(S6_ASKER))
        .extracting(EventNotification::getEventType)
        .containsExactly("thread.reply.new", "message.new");
  }

  /**
   * The supervision side room (ADR-008) is stored on {@code session_supervisor.matrix_room_id}
   * (SessionSupervisorFacade#ensureSupervisionSideRoom), never on {@code session.matrix_room_id},
   * so the session lookup the message producers use does not resolve it: a side-room message
   * produces no Timeline entry for anybody, whether or not anyone has an active view.
   */
  @Test
  void s6_supervisionSideRoom_messagesAndThreadRepliesProduceNoTimelineEntry() {
    s6OneToOneSession(100L, S6_ROOM_A);
    when(sessionRepository.findByMatrixRoomId(S6_SIDE_ROOM)).thenReturn(Optional.empty());

    // Without any active view.
    eventNotificationService.createMessageNotificationFromRoom(
        S6_SIDE_ROOM, S6_SUPERVISOR, null, true, s6Message("$s1"));
    eventNotificationService.createMessageNotificationFromRoom(
        S6_SIDE_ROOM, S6_COUNSELLOR, null, false, s6Message("$s2"));
    eventNotificationService.createThreadReplyNotificationFromRoom(
        S6_SIDE_ROOM, S6_SUPERVISOR, null, "$s1", true, null, s6Message("$s3"));
    // And with the counsellor actively reading the main room.
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_A, null, true);
    eventNotificationService.createMessageNotificationFromRoom(
        S6_SIDE_ROOM, S6_SUPERVISOR, null, true, s6Message("$s4"));

    verify(sessionRepository, times(4)).findByMatrixRoomId(S6_SIDE_ROOM);
    assertThat(s6PersistedRows()).isEmpty();
  }

  @Test
  void s6_activeViewOnSupervisionSideRoom_doesNotSuppressMainRoomEntries() {
    s6OneToOneSession(100L, S6_ROOM_A);
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_SIDE_ROOM, null, true);

    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_ASKER, s6Message("$m1"));

    assertThat(s6RowsFor(S6_COUNSELLOR))
        .extracting(EventNotification::getEventType)
        .containsExactly("message.new");
  }

  /**
   * Legacy supervision without a side room: the supervisor writes in the main room with {@code
   * supervisorMessage=true}. The counsellor gets {@code message.new}, the advice seeker never does,
   * and only the counsellor's own view of that same room suppresses it.
   */
  @Test
  void s6_supervisorMessageInMainRoom_reachesCounsellorOnly_andIsSuppressedOnlyByThatRoom() {
    s6OneToOneSession(100L, S6_ROOM_A);

    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_B, null, true);
    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_SUPERVISOR, null, true, s6Message("$sv1"));
    eventNotificationService.updateActiveView(S6_COUNSELLOR, S6_ROOM_A, null, true);
    eventNotificationService.createMessageNotificationFromRoom(
        S6_ROOM_A, S6_SUPERVISOR, null, true, s6Message("$sv2"));

    assertThat(s6RowsFor(S6_COUNSELLOR))
        .extracting(EventNotification::getDeduplicationKey)
        .containsExactly("message.new:$sv1");
    assertThat(s6RowsFor(S6_ASKER)).isEmpty();
  }

  // --- team discussion (internal counsellor chat about an enquiry, US#473) ---

  private static final String S6_TEAM_SENDER = "consultant-sender";
  private static final String S6_COLLEAGUE_A = "consultant-a";
  private static final String S6_COLLEAGUE_B = "consultant-b";

  private TeamDiscussion s6Discussion;
  private TeamDiscussionParticipantRepository s6ParticipantRepository;

  /**
   * The real team-discussion fan-out wired to the real {@link EventNotificationService}, so the
   * active-view map under test is the one that gates {@code team.discussion.new}.
   */
  private TeamDiscussionNotificationService s6TeamDiscussionService(boolean firstNotified) {
    s6Discussion =
        TeamDiscussion.builder()
            .id(99L)
            .sessionId(200L)
            .matrixRoomId(S6_TEAM_ROOM)
            .status(TeamDiscussion.Status.OPEN)
            .firstNotified(firstNotified)
            .build();
    // The enquiry the team discusses: not yet accepted, with its own (main) room A.
    Session enquiry = new Session();
    enquiry.setId(200L);
    enquiry.setTenantId(7L);
    enquiry.setAgencyId(42L);
    enquiry.setMatrixRoomId(S6_ROOM_A);
    when(sessionRepository.findById(200L)).thenReturn(Optional.of(enquiry));

    TeamDiscussionRepository discussions = mock(TeamDiscussionRepository.class);
    when(discussions.findByMatrixRoomId(S6_TEAM_ROOM)).thenReturn(Optional.of(s6Discussion));
    s6ParticipantRepository = mock(TeamDiscussionParticipantRepository.class);
    NotificationRoomLevelRepository levels = mock(NotificationRoomLevelRepository.class);
    ConsultantAgencyRepository agencies = mock(ConsultantAgencyRepository.class);
    List<ConsultantAgency> circle = new ArrayList<>();
    for (String id : List.of(S6_TEAM_SENDER, S6_COLLEAGUE_A, S6_COLLEAGUE_B)) {
      Consultant consultant = new Consultant();
      consultant.setId(id);
      ConsultantAgency membership = new ConsultantAgency();
      membership.setConsultant(consultant);
      membership.setAgencyId(42L);
      circle.add(membership);
    }
    when(agencies.findByAgencyIdAndDeleteDateIsNull(42L)).thenReturn(circle);
    return new TeamDiscussionNotificationService(
        discussions,
        s6ParticipantRepository,
        levels,
        agencies,
        consultantRepository,
        sessionRepository,
        eventNotificationService,
        mock(
            de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService
                .class),
        // Team chat switched on, not continuing after acceptance.
        teamChatSwitchedOnGate());
  }

  @Test
  void s6_teamDiscussion_postCreatesTeamDiscussionNewForTheCircle_withoutAnyActiveView() {
    var teamService = s6TeamDiscussionService(false);

    teamService.createTeamDiscussionNotification(S6_TEAM_ROOM, S6_TEAM_SENDER, "Kim", null);

    assertThat(s6PersistedRows())
        .extracting(EventNotification::getRecipientUserId, EventNotification::getEventType)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(S6_COLLEAGUE_A, "team.discussion.new"),
            org.assertj.core.groups.Tuple.tuple(S6_COLLEAGUE_B, "team.discussion.new"));
  }

  @Test
  void s6_teamDiscussion_activeViewOnEnquiryRoomOrAnotherRoom_doesNotSuppress() {
    var teamService = s6TeamDiscussionService(false);
    eventNotificationService.updateActiveView(S6_COLLEAGUE_A, S6_ROOM_A, null, true);
    eventNotificationService.updateActiveView(S6_COLLEAGUE_B, S6_ROOM_B, "$root", true);

    teamService.createTeamDiscussionNotification(S6_TEAM_ROOM, S6_TEAM_SENDER, "Kim", null);

    assertThat(s6PersistedRows())
        .extracting(EventNotification::getRecipientUserId)
        .containsExactlyInAnyOrder(S6_COLLEAGUE_A, S6_COLLEAGUE_B);
  }

  /**
   * Positive control. Team-discussion suppression is room-level: a view of the team room, on its
   * main timeline or on any of its threads, suppresses {@code team.discussion.new} for that
   * colleague.
   */
  @Test
  void s6_teamDiscussion_activeViewOnTheTeamRoomItself_suppressesOnlyThatColleague() {
    var teamService = s6TeamDiscussionService(false);
    eventNotificationService.updateActiveView(S6_COLLEAGUE_A, S6_TEAM_ROOM, "$any-thread", true);

    teamService.createTeamDiscussionNotification(S6_TEAM_ROOM, S6_TEAM_SENDER, "Kim", null);

    assertThat(s6PersistedRows())
        .extracting(EventNotification::getRecipientUserId)
        .containsExactly(S6_COLLEAGUE_B);
  }

  @Test
  void s6_teamDiscussion_mentionCreatesAnEntryForTheMentionedColleague() {
    var teamService = s6TeamDiscussionService(true);
    // Later post: only participants (here just the sender) and mentioned colleagues are notified.
    when(s6ParticipantRepository.findByTeamDiscussionId(99L))
        .thenReturn(
            List.of(
                TeamDiscussionParticipant.builder()
                    .teamDiscussionId(99L)
                    .consultantId(S6_TEAM_SENDER)
                    .joinDate(LocalDateTime.now())
                    .build()));
    // The mentioned colleague is reading the enquiry's main room: not the team room.
    eventNotificationService.updateActiveView(S6_COLLEAGUE_B, S6_ROOM_A, null, true);

    teamService.createTeamDiscussionNotification(
        S6_TEAM_ROOM, S6_TEAM_SENDER, "Kim", List.of(S6_COLLEAGUE_B));

    assertThat(s6PersistedRows())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getRecipientUserId()).isEqualTo(S6_COLLEAGUE_B);
              assertThat(row.getEventType()).isEqualTo("team.discussion.new");
              assertThat(row.getParams()).contains("\"mentioned\":true");
            });
  }

  /** Team chat switched on; continuation after acceptance stays off (plain mock default). */
  private static de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionFeatureGate
      teamChatSwitchedOnGate() {
    var gate =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionFeatureGate.class);
    org.mockito.Mockito.when(gate.isEnabled(org.mockito.ArgumentMatchers.any())).thenReturn(true);
    return gate;
  }
}
