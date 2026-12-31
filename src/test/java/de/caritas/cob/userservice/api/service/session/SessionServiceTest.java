package de.caritas.cob.userservice.api.service.session;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AGENCY_DTO_LIST;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AGENCY_DTO_SUCHT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AGENCY_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_ROLES;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_WITH_AGENCY;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_WITH_AGENCY_2;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_ID_SUCHT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_SETTINGS_SUCHT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ENQUIRY_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ENQUIRY_ID_2;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.IS_TEAM_SESSION;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MATRIX_ROOM_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MATRIX_USER_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.POSTCODE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USERNAME;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ROLES;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_WITH_MATRIX_ID;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.CoreMatchers.everyItem;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionSupervisionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.testHelper.TestConstants;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;

@ExtendWith(MockitoExtension.class)
class SessionServiceTest {

  public static final long AGENCY_3 = 3L;
  private final Consultant CONSULTANT =
      Consultant.builder()
          .id(CONSULTANT_ID)
          .matrixUserId(MATRIX_USER_ID)
          .username("consultant")
          .firstName("first name")
          .lastName("last name")
          .email("consultant@cob.de")
          .absent(false)
          .teamConsultant(false)
          .languageFormal(false)
          .createDate(nowInUtc())
          .encourage2fa(true)
          .magicLinkLoginEnabled(true)
          .notifyEnquiriesRepeating(true)
          .notifyNewChatMessageFromAdviceSeeker(true)
          .status(ConsultantStatus.CREATED)
          .walkThroughEnabled(false)
          .languageCode(LanguageCode.de)
          .notificationsEnabled(false)
          .build();
  private final User USER = new User(USER_ID, null, "username", "name@domain.de", false);
  private final Session SESSION = TestConstants.SESSION;

  private final Session SESSION_2 =
      Session.builder()
          .id(ENQUIRY_ID_2)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .registrationType(REGISTERED)
          .postcode("99999")
          .status(SessionStatus.NEW)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(false)
          .build();

  private final Session SESSION_WITH_CONSULTANT =
      Session.builder()
          .id(ENQUIRY_ID)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .consultant(CONSULTANT)
          .registrationType(REGISTERED)
          .postcode("99999")
          .status(SessionStatus.NEW)
          .languageCode(LanguageCode.de)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(false)
          .build();

  private final Session ACCEPTED_SESSION =
      Session.builder()
          .id(ENQUIRY_ID)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .consultant(CONSULTANT)
          .registrationType(REGISTERED)
          .agencyId(1L)
          .postcode("99999")
          .status(SessionStatus.NEW)
          .languageCode(LanguageCode.de)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(false)
          .build();

  private final ConsultantAgency CONSULTANT_AGENCY_1 =
      new ConsultantAgency(1L, CONSULTANT, 1L, nowInUtc(), nowInUtc(), nowInUtc(), null, null);
  private final Set<ConsultantAgency> CONSULTANT_AGENCY_SET = new HashSet<>();
  private final List<Session> SESSION_LIST_WITH_CONSULTANT = singletonList(SESSION_WITH_CONSULTANT);
  private final UserDTO USER_DTO =
      new UserDTO(
          USERNAME,
          POSTCODE,
          AGENCY_ID,
          "XXX",
          null,
          "x@y.de",
          null,
          null,
          null,
          CONSULTING_TYPE_ID_SUCHT + "",
          "",
          true,
          false,
          false,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null);

  private SessionService sessionService;
  @Mock private ConsultantSessionTopicEnrichmentService sessionTopicEnrichmentService;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock private SessionRepository sessionRepository;
  @Mock private ConsultantTopicRepository consultantTopicRepository;
  @Mock private GroupChatParticipantRepository groupChatParticipantRepository;
  @Mock private SessionSupervisorRepository sessionSupervisorRepository;
  @Mock private SessionSupervisionMarkerService supervisionMarkerService;

  @Mock
  private de.caritas.cob.userservice.api.service.enquiry.EnquiryRejectionPendingReadAccess
      rejectionReadAccess;

  @Mock private SessionOwnershipService sessionOwnershipService;

  @Mock
  private de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository
      directInvitationMembers;

  @Mock
  private de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService
      liveChatAccountClaims;

  @Mock
  private de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart
      archivedBeforeCleanupStart;

  @Mock private de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods liveChatPeriods;

  @Mock private AgencyService agencyService;
  @Mock private ConsultantService consultantService;
  @Mock private ConsultingTypeManager consultingTypeManager;
  @Mock UserService userService;

  private final EasyRandom easyRandom = new EasyRandom();

  @BeforeEach
  public void setUp() {
    sessionService =
        new SessionService(
            sessionRepository,
            consultantTopicRepository,
            new ConsultantSessionReadAccess(
                membersOnlyChatAccess,
                groupChatParticipantRepository,
                sessionSupervisorRepository,
                consultantTopicRepository,
                agencyService,
                rejectionReadAccess),
            agencyService,
            consultantService,
            userService,
            consultingTypeManager,
            sessionTopicEnrichmentService,
            supervisionMarkerService,
            sessionOwnershipService,
            membersOnlyChatAccess,
            de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted(),
            directInvitationMembers,
            liveChatAccountClaims,
            archivedBeforeCleanupStart,
            liveChatPeriods);
    org.mockito.Mockito.lenient()
        .when(liveChatPeriods.deletion())
        .thenReturn(
            new de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule(
                de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline.always(
                    java.time.Duration.ofHours(48)),
                java.time.LocalDateTime.of(2026, 12, 5, 12, 0)));

    CONSULTANT_AGENCY_SET.add(CONSULTANT_AGENCY_1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = Session.RegistrationType.class,
      names = {"ANONYMOUS", "REGISTERED"})
  void assignmentPreservesConversationTypeFallback(Session.RegistrationType registration) {
    Session target = new Session();
    target.setRegistrationType(registration);
    sessionService.updateConsultantAndStatusForSession(
        target, null, Session.SessionStatus.IN_PROGRESS);
    org.assertj.core.api.Assertions.assertThat(target.getConversationType())
        .isEqualTo(
            registration == Session.RegistrationType.ANONYMOUS
                ? de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT
                : de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    verify(sessionOwnershipService)
        .updateOwnerAndStatus(target, null, Session.SessionStatus.IN_PROGRESS);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void archivePagesBreakTimeTiesBySessionId(boolean team) {
    var agency = new ConsultantAgency();
    agency.setAgencyId(566L);
    var viewer = createConsultantWithAgencies(agency);
    var a = archiveCandidate(1L, SessionStatus.IN_ARCHIVE, ConversationType.AGENCY_COUNSELLING, 2);
    var b = archiveCandidate(2L, SessionStatus.IN_ARCHIVE, ConversationType.AGENCY_COUNSELLING, 2);
    var newest =
        archiveCandidate(3L, SessionStatus.IN_ARCHIVE, ConversationType.AGENCY_COUNSELLING, 1);
    a.setUpdateDate(b.getUpdateDate());
    List<ConsultantSessionResponseDTO> result;
    if (team) {
      when(sessionRepository
              .findByAgencyIdInAndConsultantNotAndStatusAndTeamSessionIsTrueOrderByUpdateDateDesc(
                  List.of(566L), viewer, SessionStatus.IN_ARCHIVE))
          .thenReturn(List.of(newest, b, a));
      result = sessionService.getArchivedTeamSessionsForConsultant(viewer);
    } else {
      when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
              viewer, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
          .thenReturn(List.of(newest, b, a));
      result = sessionService.getArchivedSessionsForConsultant(viewer);
    }
    assertThat(result).extracting(row -> row.getSession().getId()).containsExactly(3L, 1L, 2L);
  }

  @Test
  void getArchivedSessionsForConsultant_Should_holdFinishedLiveChatsToo_newestFirst() {
    // Staging demo, Dec 2026: a finished live chat goes to the counsellor's archive by itself,
    // next to the conversations they archived; a finished counselling case does not.
    Consultant consultant = mock(Consultant.class);
    var archived = archiveCandidate(1L, SessionStatus.IN_ARCHIVE, null, 3);
    var finishedLiveChat = archiveCandidate(2L, SessionStatus.DONE, ConversationType.LIVE_CHAT, 2);
    var finishedCase =
        archiveCandidate(3L, SessionStatus.DONE, ConversationType.AGENCY_COUNSELLING, 1);
    when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
        .thenReturn(List.of(finishedCase, finishedLiveChat, archived));

    var ids =
        sessionService.getArchivedSessionsForConsultant(consultant).stream()
            .map(dto -> dto.getSession().getId())
            .toList();

    assertThat(ids).containsExactly(2L, 1L);
  }

  @Test
  void getArchivedSessionsForConsultant_Should_ClassifyLegacyLiveChatsByRegistration() {
    Consultant consultant = mock(Consultant.class);
    var anonymous = archiveCandidate(1L, SessionStatus.DONE, null, 1);
    anonymous.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    var legacyGuest = archiveCandidate(2L, SessionStatus.DONE, null, 2);
    legacyGuest.setPostcode("00000");
    var registered = archiveCandidate(3L, SessionStatus.DONE, null, 3);
    var explicitlyCounselling =
        archiveCandidate(4L, SessionStatus.DONE, ConversationType.AGENCY_COUNSELLING, 4);
    explicitlyCounselling.setPostcode("00000");
    when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
        .thenReturn(List.of(anonymous, legacyGuest, registered, explicitlyCounselling));

    var ids =
        sessionService.getArchivedSessionsForConsultant(consultant).stream()
            .map(dto -> dto.getSession().getId())
            .toList();

    assertThat(ids).containsExactly(1L, 2L);
  }

  @Test
  void getArchivedSessionsForConsultant_Should_tellByWhenALiveChatIsRemoved() {
    // Product decision Dec 2026: an archived or ended Live Chat stays readable in the archive
    // until the anonymous clean-up (at most 48 hours after its status change).
    Consultant consultant = mock(Consultant.class);
    var archivedLiveChat =
        archiveCandidate(1L, SessionStatus.IN_ARCHIVE, ConversationType.LIVE_CHAT, 1);
    archivedLiveChat.setUpdateDate(java.time.LocalDateTime.of(2026, 12, 4, 14, 20, 5));
    var endedLiveChat = archiveCandidate(2L, SessionStatus.DONE, ConversationType.LIVE_CHAT, 2);
    endedLiveChat.setUpdateDate(java.time.LocalDateTime.of(2026, 12, 4, 13, 0, 0));
    var archivedCase =
        archiveCandidate(3L, SessionStatus.IN_ARCHIVE, ConversationType.AGENCY_COUNSELLING, 3);
    when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
        .thenReturn(List.of(archivedLiveChat, endedLiveChat, archivedCase));

    var dates =
        sessionService.getArchivedSessionsForConsultant(consultant).stream()
            .collect(
                Collectors.toMap(
                    dto -> dto.getSession().getId(),
                    dto -> String.valueOf(dto.getSession().getLiveChatDeletionDate())));

    assertThat(dates)
        .containsEntry(1L, "2026-12-06T14:20:05Z")
        .containsEntry(2L, "2026-12-06T13:00:00Z")
        .containsEntry(3L, "null");
  }

  @Test
  void getArchivedSessionsForConsultant_Should_promiseNoDeletionForAChatArchivedBeforeTheCleanup() {
    // #2856: a Live Chat archived before the deploy stays, so it shows no deletion date.
    Consultant consultant = mock(Consultant.class);
    var oldArchived = archiveCandidate(1L, SessionStatus.IN_ARCHIVE, ConversationType.LIVE_CHAT, 1);
    oldArchived.setUpdateDate(java.time.LocalDateTime.of(2026, 12, 1, 10, 0));
    var guest = new de.caritas.cob.userservice.api.model.User();
    guest.setUserId("old-guest");
    guest.setUsername("enc.guest");
    oldArchived.setUser(guest);
    when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
        .thenReturn(List.of(oldArchived));
    when(archivedBeforeCleanupStart.guestsKept(java.util.Set.of("old-guest")))
        .thenReturn(java.util.Set.of("old-guest"));

    var archive = sessionService.getArchivedSessionsForConsultant(consultant);

    assertThat(archive).hasSize(1);
    assertThat(archive.get(0).getSession().getLiveChatDeletionDate()).isNull();
  }

  @Test
  void getArchivedSessionsForConsultant_Should_holdTheLiveChatsOfAnotherTenantTheyAccepted() {
    // #774: an accepted Live Chat keeps the guest's tenant; the archive reads it across tenants,
    // as the active list does. Registered sessions of another tenant stay out.
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn("counsellor-id");
    var own = archiveCandidate(1L, SessionStatus.IN_ARCHIVE, null, 3);
    var otherTenantLiveChat =
        archiveCandidate(2L, SessionStatus.IN_ARCHIVE, ConversationType.LIVE_CHAT, 1);
    otherTenantLiveChat.setConsultant(consultant);
    var otherTenantRegistered = archiveCandidate(3L, SessionStatus.IN_ARCHIVE, null, 2);
    otherTenantRegistered.setConsultant(consultant);
    when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
        .thenAnswer(
            invocation ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? List.of(own, otherTenantLiveChat, otherTenantRegistered)
                    : List.of(own));
    TenantContext.setCurrentTenant(1L);
    try {
      var ids =
          sessionService.getArchivedSessionsForConsultant(consultant).stream()
              .map(dto -> dto.getSession().getId())
              .toList();

      assertThat(ids).containsExactly(2L, 1L);
      assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void getArchivedSessionsForConsultant_Should_promiseNoDeletionWhileAGuestIsKeepingTheirAccount() {
    // A conversion in progress is skipped by the clean-up: no date may be shown.
    Consultant consultant = mock(Consultant.class);
    var kept = archiveCandidate(1L, SessionStatus.IN_ARCHIVE, ConversationType.LIVE_CHAT, 1);
    kept.setUser(guestNamed("kept-guest"));
    var guest = archiveCandidate(2L, SessionStatus.IN_ARCHIVE, ConversationType.LIVE_CHAT, 2);
    guest.setUser(guestNamed("guest"));
    when(sessionRepository.findByConsultantAndStatusInOrderByUpdateDateDesc(
            consultant, List.of(SessionStatus.IN_ARCHIVE, SessionStatus.DONE)))
        .thenReturn(List.of(kept, guest));
    when(liveChatAccountClaims.accountsTheCleanUpKeeps(java.util.Set.of("kept-guest", "guest")))
        .thenReturn(java.util.Set.of("kept-guest"));

    var dates =
        sessionService.getArchivedSessionsForConsultant(consultant).stream()
            .collect(
                Collectors.toMap(
                    dto -> dto.getSession().getId(),
                    dto -> String.valueOf(dto.getSession().getLiveChatDeletionDate())));

    assertThat(dates).containsEntry(1L, "null");
    assertThat(dates.get(2L)).isNotEqualTo("null");
  }

  private static User guestNamed(String userId) {
    var user = new User();
    user.setUserId(userId);
    user.setUsername("enc.guest");
    return user;
  }

  private static Session archiveCandidate(
      long id, SessionStatus status, ConversationType type, int minutesAgo) {
    var session =
        Session.builder()
            .id(id)
            .registrationType(
                type == ConversationType.LIVE_CHAT
                    ? Session.RegistrationType.ANONYMOUS
                    : Session.RegistrationType.REGISTERED)
            .postcode("12345")
            .languageCode(LanguageCode.de)
            .status(status)
            .teamSession(false)
            .build();
    session.setConversationType(type);
    session.setUpdateDate(java.time.LocalDateTime.now().minusMinutes(minutesAgo));
    return session;
  }

  @Test
  void getSession_Should_ReturnSession_WhenGetSessionIsSuccessful() {

    Optional<Session> session = Optional.of(SESSION);

    when(sessionRepository.findById(ENQUIRY_ID)).thenReturn(session);

    Optional<Session> result = sessionService.getSession(ENQUIRY_ID);

    assertTrue(result.isPresent());
    assertEquals(SESSION, result.get());
  }

  @Test
  void getSessionForUpdate_Should_ReturnLockedSession() {
    when(sessionRepository.findByIdForUpdate(ENQUIRY_ID)).thenReturn(Optional.of(SESSION));

    Optional<Session> result = sessionService.getSessionForUpdate(ENQUIRY_ID);

    assertTrue(result.isPresent());
    assertEquals(SESSION, result.get());
    verify(sessionRepository).findByIdForUpdate(ENQUIRY_ID);
  }

  @Test
  void updateConsultantAndStatusForSession_Should_SaveSession() {

    sessionService.updateConsultantAndStatusForSession(SESSION, CONSULTANT, SessionStatus.NEW);
    verify(sessionOwnershipService).updateOwnerAndStatus(SESSION, CONSULTANT, SessionStatus.NEW);
  }

  @Test
  void deleteSession_Should_DeleteSession() {

    sessionService.deleteSession(SESSION);
    verify(sessionRepository, times(1)).delete(SESSION);
  }

  @Test
  void initializeSession_Should_ReturnSession() {
    when(sessionRepository.save(any())).thenReturn(SESSION);
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    Session expectedSession =
        sessionService.initializeSession(USER, USER_DTO, IS_TEAM_SESSION, null);

    assertEquals(expectedSession, SESSION);
  }

  @Test
  void initializeSession_WithTopics_Should_SaveSessionBeforeCreatingSessionTopics() {
    USER_DTO.setTopicIds(List.of(1L, 2L));
    when(sessionRepository.save(any(Session.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    Session savedSession = sessionService.initializeSession(USER, USER_DTO, IS_TEAM_SESSION, null);

    verify(sessionRepository, times(2)).save(any(Session.class));
    assertThat(savedSession.getSessionTopics()).hasSize(2);
    assertThat(savedSession.getSessionTopics())
        .allMatch(topic -> topic.getSession() == savedSession);
  }

  /** #1797: no moment exists in which the stored case has no model. */
  @Test
  void initializeSession_Should_CarryTheCaseSharingModelInTheFirstSave() {
    var savedModels = new ArrayList<CaseSharingModel>();
    when(sessionRepository.save(any(Session.class)))
        .thenAnswer(
            invocation -> {
              Session saved = invocation.getArgument(0);
              savedModels.add(saved.getCaseSharingModel());
              return saved;
            });
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    sessionService.initializeSession(USER, USER_DTO, false, CaseSharingModel.NONE);

    assertThat(savedModels.getFirst()).isEqualTo(CaseSharingModel.NONE);
  }

  /**
   * ORISO-UserService#1050: whether a conversation is anonymous-style is stated when it is created.
   * A guest is; a conversation routed to its counsellor by a link or booking never is, whatever
   * postcode it carries; an enquiry is only when the request asks for it.
   */
  @Test
  void theAnonymousStyleMark_Should_BeSetOnCreation_AndNeverForADirectlyAssignedConversation() {
    when(sessionRepository.save(any(Session.class))).thenAnswer(i -> i.getArgument(0));
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);
    var asked = new UserDTO();
    asked.setPostcode("10965");
    asked.setAnonymousStyle(true);
    asked.setConsultingType("0");
    // The asked postcode alone asks for nothing.
    var ordinary = new UserDTO();
    ordinary.setPostcode("00000");
    ordinary.setConsultingType("0");

    assertThat(
            sessionService
                .initializeDirectSession(mock(Consultant.class), USER, asked, false)
                .isAnonymousStyle())
        .isFalse();
    assertThat(sessionService.initializeSession(USER, ordinary, false, null).isAnonymousStyle())
        .isFalse();
    assertThat(sessionService.initializeSession(USER, asked, false, null).isAnonymousStyle())
        .isTrue();
    assertThat(
            sessionService
                .initializeSession(
                    USER, ordinary, false, Session.RegistrationType.ANONYMOUS, SessionStatus.NEW)
                .isAnonymousStyle())
        .isTrue();
  }

  /** FE#2494 *4 (Codex): the write-once model must already be in the very first insert. */
  @Test
  void initializeDirectSession_Should_InsertTheCaseSharingModelWithTheFirstSave() {
    var firstSaveModels = new java.util.ArrayList<CaseSharingModel>();
    when(sessionRepository.save(any(Session.class)))
        .thenAnswer(
            invocation -> {
              Session persisted = invocation.getArgument(0);
              firstSaveModels.add(persisted.getCaseSharingModel());
              return persisted;
            });
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    var session =
        sessionService.initializeDirectSession(
            mock(Consultant.class), USER, USER_DTO, true, CaseSharingModel.TEAM_COUNSELLING);

    assertThat(firstSaveModels.getFirst()).isEqualTo(CaseSharingModel.TEAM_COUNSELLING);
    assertThat(session.getCaseSharingModel()).isEqualTo(CaseSharingModel.TEAM_COUNSELLING);
  }

  /**
   * FE#2710 (Codex P1 on #1843): a counsellor-link or booking session is directly assigned. Its
   * department room, the background backfill and the leaver revocations recognise it by this flag,
   * so the flag must be persisted before the room is provisioned.
   */
  @Test
  void initializeDirectSession_Should_PersistTheSessionAsDirectlyAssigned() {
    var savedFlags = new java.util.ArrayList<Boolean>();
    when(sessionRepository.save(any(Session.class)))
        .thenAnswer(
            invocation -> {
              Session persisted = invocation.getArgument(0);
              savedFlags.add(persisted.getIsConsultantDirectlySet());
              return persisted;
            });
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    var session =
        sessionService.initializeDirectSession(
            mock(Consultant.class), USER, USER_DTO, false, CaseSharingModel.NONE);

    assertThat(session.getIsConsultantDirectlySet()).isTrue();
    assertThat(savedFlags.getLast()).isTrue();
  }

  @Test
  void initializeSession_Should_NotMarkAnEnquiryAsDirectlyAssigned() {
    when(sessionRepository.save(any(Session.class))).thenAnswer(i -> i.getArgument(0));
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    var session = sessionService.initializeSession(USER, USER_DTO, false, null);

    assertThat(session.getIsConsultantDirectlySet()).isFalse();
  }

  @Test
  void initializeSession_Should_PersistCurrentTenant() {
    TenantContext.setCurrentTenant(83L);
    when(sessionRepository.save(any(Session.class)))
        .thenAnswer(
            invocation -> {
              Session persistedSession = invocation.getArgument(0);
              assertEquals(83L, persistedSession.getTenantId());
              return persistedSession;
            });
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    try {
      Session savedSession =
          sessionService.initializeSession(USER, USER_DTO, IS_TEAM_SESSION, null);

      assertEquals(83L, savedSession.getTenantId());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void initializeSession_TeamSession_Should_ReturnSession() {
    when(sessionRepository.save(any())).thenReturn(SESSION);
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    Session expectedSession =
        sessionService.initializeSession(USER, USER_DTO, IS_TEAM_SESSION, null);

    assertEquals(expectedSession, SESSION);
  }

  @Test
  void getSessionsForUserId_Should_ThrowInternalServerErrorException_OnAgencyServiceHelperError() {
    List<Session> sessions = new ArrayList<>();
    sessions.add(ACCEPTED_SESSION);

    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(sessions);
    when(agencyService.getAgencies(any())).thenThrow(new InternalServerErrorException(""));

    try {
      sessionService.getSessionsForUserId(USER_ID);
      fail("Expected exception: InternalServerErrorException");
    } catch (InternalServerErrorException serviceException) {
      // As expected
    }
  }

  @Test
  void getSessionsForUser_Should_ReturnListOfUserSessionResponseDTO_When_ProvidedWithValidUserId() {

    List<Session> sessions = new ArrayList<>();
    sessions.add(ACCEPTED_SESSION);

    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(sessions);
    when(agencyService.getAgencies(any())).thenReturn(AGENCY_DTO_LIST);

    assertThat(
        sessionService.getSessionsForUserId(USER_ID),
        everyItem(instanceOf(UserSessionResponseDTO.class)));
  }

  @Test
  void getSessionsForUserId_Should_CarryTheConsultantsChosenAvatar() {
    // #1047: the advice seeker's session payload has to name the avatar the counsellor chose.
    Consultant withAvatar = ACCEPTED_SESSION.getConsultant();
    withAvatar.setAvatarKind(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.ICON);
    withAvatar.setAvatarId("motif-24");
    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(List.of(ACCEPTED_SESSION));
    when(agencyService.getAgencies(any())).thenReturn(AGENCY_DTO_LIST);

    var result = sessionService.getSessionsForUserId(USER_ID);

    assertEquals("ICON", result.get(0).getConsultant().getAvatarKind());
    assertEquals("motif-24", result.get(0).getConsultant().getAvatarId());
  }

  @Test
  void getSessionsForUserId_Should_LeaveTheAvatarNull_When_TheConsultantMadeNoChoice() {
    Consultant withoutAvatar = ACCEPTED_SESSION.getConsultant();
    withoutAvatar.setAvatarKind(null);
    withoutAvatar.setAvatarId(null);
    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(List.of(ACCEPTED_SESSION));
    when(agencyService.getAgencies(any())).thenReturn(AGENCY_DTO_LIST);

    var result = sessionService.getSessionsForUserId(USER_ID);

    assertNull(result.get(0).getConsultant().getAvatarKind());
    assertNull(result.get(0).getConsultant().getAvatarId());
  }

  @Test
  void getSessionsForUser_Should_ReturnListOfSessionsForUser() {

    List<Session> sessions = new ArrayList<>();
    sessions.add(SESSION);
    sessions.add(SESSION_2);

    when(sessionRepository.findByUser(USER)).thenReturn(sessions);

    List<Session> result = sessionService.getSessionsForUser(USER);

    assertEquals(sessions, result);
  }

  @Test
  void findSessionsByUser_Should_ReturnSessionsWithSessionData_When_ProvidedWithUser() {

    List<Session> sessions = new ArrayList<>();
    sessions.add(SESSION);
    sessions.add(SESSION_2);

    when(sessionRepository.findByUserWithSessionData(USER)).thenReturn(sessions);

    List<Session> result = sessionService.findSessionsByUser(USER);

    assertEquals(sessions, result);
    verify(sessionRepository, never()).findByUser(USER);
  }

  @Test
  void findSessionsByUser_Should_ReturnEmptyList_When_UserIsNull() {

    List<Session> result = sessionService.findSessionsByUser(null);

    assertEquals(List.of(), result);
    verifyNoInteractions(sessionRepository);
  }

  @Test
  void getSessionsForUserByConsultingType_Should_ReturnListOfSessionsForUser() {

    List<Session> sessions = new ArrayList<>();
    sessions.add(SESSION);
    sessions.add(SESSION_2);

    when(sessionRepository.findByUserAndConsultingTypeId(USER, CONSULTING_TYPE_ID_SUCHT))
        .thenReturn(sessions);

    List<Session> result =
        sessionService.getSessionsForUserByConsultingTypeId(USER, CONSULTING_TYPE_ID_SUCHT);

    assertEquals(sessions, result);
    assertThat(result.get(0), instanceOf(Session.class));
  }

  @Test
  void getSessionByGroupIdAndUser_Should_ReturnSession_WhenAskerIsSessionOwner() {
    Session session = easyRandom.nextObject(Session.class);
    session.getUser().setUserId(USER_ID);
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.of(session));

    Session result =
        sessionService.getSessionByMatrixRoomIdAndUser(MATRIX_ROOM_ID, USER_ID, USER_ROLES);

    assertThat(result, instanceOf(Session.class));
  }

  @Test
  void getSessionByGroupIdAndUser_Should_ReturnSession_WhenConsultantIsAssignedToSession() {
    Session session = easyRandom.nextObject(Session.class);
    session.getConsultant().setId(USER_ID);
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.of(session));
    when(consultantService.getConsultant(anyString()))
        .thenReturn(Optional.of(session.getConsultant()));

    Session result =
        sessionService.getSessionByMatrixRoomIdAndUser(MATRIX_ROOM_ID, USER_ID, CONSULTANT_ROLES);

    assertThat(result, instanceOf(Session.class));
  }

  @Test
  void getSessionByGroupIdAndUser_Should_ReturnSession_WhenConsultantIsAssignedToAgencyOfSession() {
    Session session = easyRandom.nextObject(Session.class);
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.of(session));
    when(consultantService.getConsultant(anyString()))
        .thenReturn(Optional.of(session.getConsultant()));
    session.setAgencyId(AGENCY_ID);
    session
        .getConsultant()
        .getConsultantAgencies()
        .forEach(consultantAgency -> consultantAgency.setAgencyId(AGENCY_ID));

    Session result =
        sessionService.getSessionByMatrixRoomIdAndUser(MATRIX_ROOM_ID, USER_ID, CONSULTANT_ROLES);

    assertThat(result, instanceOf(Session.class));
  }

  @Test
  void getSessionByGroupIdAndUser_Should_ThrowNotFoundException_When_SessionDoesNotExist() {
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class,
        () ->
            sessionService.getSessionByMatrixRoomIdAndUser(
                MATRIX_ROOM_ID, USER_ID, CONSULTANT_ROLES));
  }

  @Test
  void getSessionByGroupIdAndUser_Should_ThrowForbiddenException_When_AskerIsNotOwnerOfSession() {
    Session session = easyRandom.nextObject(Session.class);
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.of(session));

    assertThrows(
        ForbiddenException.class,
        () -> sessionService.getSessionByMatrixRoomIdAndUser(MATRIX_ROOM_ID, USER_ID, USER_ROLES));
  }

  @Test
  void
      getSessionByGroupIdAndUser_Should_ThrowForbiddenException_When_ConsultantIsNotAssignedToSessionOrToSessionsAgency() {
    Session session = easyRandom.nextObject(Session.class);
    session.getConsultant().setId("notDirectlyAssignedId");
    Consultant consultant = easyRandom.nextObject(Consultant.class);
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.of(session));
    when(consultantService.getConsultant(anyString())).thenReturn(Optional.of(consultant));

    assertThrows(
        ForbiddenException.class,
        () ->
            sessionService.getSessionByMatrixRoomIdAndUser(
                MATRIX_ROOM_ID, USER_ID, CONSULTANT_ROLES));
  }

  @Test
  void getSessionByGroupIdAndUser_Should_ThrowForbiddenException_When_NotAskerOrConsultantRole() {
    var session = easyRandom.nextObject(Session.class);
    when(sessionRepository.findByMatrixRoomId(any())).thenReturn(Optional.of(session));

    var roles = new HashSet<>(singletonList("no-role"));
    assertThrows(
        ForbiddenException.class,
        () -> sessionService.getSessionByMatrixRoomIdAndUser(MATRIX_ROOM_ID, USER_ID, roles));
  }

  // saveSession — ADR-006 modality default (teamSession != INTERNAL_GROUP)

  @Test
  void saveSession_Should_DefaultTeamAgencySessionToAgencyCounselling_NotInternalGroup() {
    // A "Team-Beratungsstelle" 1:1 case: teamSession=true means every counsellor of the agency
    // may see it. It is NOT an internal group chat — those stamp their type explicitly.
    Session session = easyRandom.nextObject(Session.class);
    session.setTeamSession(true);
    session.setRegistrationType(REGISTERED);
    session.setConversationType(null);
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertEquals(ConversationType.AGENCY_COUNSELLING, session.getConversationType());
  }

  @Test
  void saveSession_Should_DefaultAnonymousTeamAgencySessionToLiveChat() {
    Session session = easyRandom.nextObject(Session.class);
    session.setTeamSession(true);
    session.setRegistrationType(ANONYMOUS);
    session.setConversationType(null);
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertEquals(ConversationType.LIVE_CHAT, session.getConversationType());
  }

  @Test
  void saveSession_Should_KeepAnExplicitConversationType() {
    Session session = easyRandom.nextObject(Session.class);
    session.setTeamSession(true);
    session.setRegistrationType(REGISTERED);
    session.setConversationType(ConversationType.INTERNAL_GROUP);
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertEquals(ConversationType.INTERNAL_GROUP, session.getConversationType());
  }

  @Test
  void saveSession_Should_DefaultRegisteredSingleSessionToAgencyCounselling() {
    Session session = easyRandom.nextObject(Session.class);
    session.setTeamSession(false);
    session.setRegistrationType(REGISTERED);
    session.setConversationType(null);
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertEquals(ConversationType.AGENCY_COUNSELLING, session.getConversationType());
  }

  @Test
  void fetchSessionForConsultant_Should_CarryTheSupervisionMarkerForTheRequester() {
    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY);
    session.setUser(USER_WITH_MATRIX_ID);
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
    var marker = new SessionSupervisionDTO().supervisedByMe(true);
    when(supervisionMarkerService.buildFor(session, CONSULTANT_WITH_AGENCY)).thenReturn(marker);

    ConsultantSessionDTO result =
        sessionService.fetchSessionForConsultant(session.getId(), CONSULTANT_WITH_AGENCY);

    assertEquals(marker, result.getSupervision());
  }

  @Test
  void fetchSessionForConsultant_Should_ThrowNotFoundException_When_SessionIsNotFound() {

    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class,
        () -> sessionService.fetchSessionForConsultant(SESSION_ID, CONSULTANT));
  }

  @Test
  void fetchSessionForConsultant_Should_Return_ValidConsultantSessionDTO() {

    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY);
    session.setUser(USER_WITH_MATRIX_ID);
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));

    ConsultantSessionDTO result =
        sessionService.fetchSessionForConsultant(session.getId(), CONSULTANT_WITH_AGENCY);

    assertEquals(session.getId(), result.getId());
    assertEquals(session.isTeamSession(), result.getIsTeamSession());
    assertEquals(session.getAgencyId(), result.getAgencyId());
    assertEquals(session.getConsultant().getId(), result.getConsultantId());
    assertEquals(session.getConsultant().getMatrixUserId(), result.getConsultantMatrixUserId());
    assertEquals(session.getUser().getUserId(), result.getAskerId());
    assertEquals(session.getUser().getMatrixUserId(), result.getAskerMatrixUserId());
    assertEquals(session.getPostcode(), result.getPostcode());
    assertEquals(session.getStatus().getValue(), result.getStatus().intValue());
    assertEquals(session.getMatrixRoomId(), result.getMatrixRoomId());
    assertEquals(session.getConsultingTypeId(), result.getConsultingType().intValue());
    assertEquals(session.getUserAge(), result.getAge());
    assertEquals(session.getUserGender(), result.getGender());
    assertEquals(session.getCounsellingRelation(), result.getCounsellingRelation());
    assertEquals(session.getReferer(), result.getReferer());
  }

  @Test
  void fetchSessionForConsultant_Should_AlwaysCallSessionTopicEnrichmentService() {

    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY);
    session.setUser(USER_WITH_MATRIX_ID);
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));

    sessionService.fetchSessionForConsultant(session.getId(), CONSULTANT_WITH_AGENCY);

    verify(sessionTopicEnrichmentService)
        .enrichSessionWithMainTopicData(Mockito.any(ConsultantSessionDTO.class));
    verify(sessionTopicEnrichmentService)
        .enrichSessionWithTopicsData(Mockito.any(ConsultantSessionDTO.class));
  }

  @Test
  void fetchSessionForConsultant_Should_ThrowForbiddenException_When_NoPermission() {

    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY_2);
    session.setUser(USER_WITH_MATRIX_ID);
    session.setTeamSession(true);
    session.setAgencyId(AGENCY_3);
    Long sessionId = session.getId();
    when(sessionRepository.findById(sessionId)).thenReturn(Optional.of(session));

    assertThrows(
        ForbiddenException.class,
        () -> sessionService.fetchSessionForConsultant(sessionId, CONSULTANT_WITH_AGENCY));
  }

  @Test
  void fetchSessionForConsultant_DoesNotExposeNonTeamMetadataToUnassignedOfferRecipient() {
    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY_2);
    session.setUser(USER_WITH_MATRIX_ID);
    session.setTeamSession(false);
    session.setAgencyId(
        CONSULTANT_WITH_AGENCY.getConsultantAgencies().iterator().next().getAgencyId());
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));

    assertThrows(
        ForbiddenException.class,
        () -> sessionService.fetchSessionForConsultant(session.getId(), CONSULTANT_WITH_AGENCY));
  }

  @Test
  void fetchSessionForConsultant_Should_Return_ConsultantSessionDTO_WhenConsultantIsAssigned() {

    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY);
    session.setUser(USER_WITH_MATRIX_ID);
    session.setAgencyId(
        CONSULTANT_WITH_AGENCY.getConsultantAgencies().iterator().next().getAgencyId());
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));

    assertNotNull(
        sessionService.fetchSessionForConsultant(session.getId(), CONSULTANT_WITH_AGENCY));
  }

  @Test
  void
      fetchSessionForConsultant_Should_Return_ConsultantSessionDTO_WhenConsultantIsNotAssignedButInAgency() {

    Session session = easyRandom.nextObject(Session.class);
    session.setConsultant(CONSULTANT_WITH_AGENCY_2);
    session.setUser(USER_WITH_MATRIX_ID);
    session.setTeamSession(true);
    session.setAgencyId(
        CONSULTANT_WITH_AGENCY.getConsultantAgencies().iterator().next().getAgencyId());
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));

    assertNotNull(
        sessionService.fetchSessionForConsultant(session.getId(), CONSULTANT_WITH_AGENCY));
  }

  @Test
  void
      getSessionsForUser_Should_ReturnListOfUserSessionResponseDTOWithoutAgency_When_sessionHasNoAgencyAssigned() {
    Session session = easyRandom.nextObject(Session.class);
    session.setAgencyId(null);
    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(singletonList(session));

    List<UserSessionResponseDTO> sessionsForUserId = sessionService.getSessionsForUserId(USER_ID);

    assertNull(sessionsForUserId.iterator().next().getAgency());
  }

  @Test
  void getSessionsForUser_Should_ReturnTheAskersOwnSessionAlias_When_sessionHasDisplayName() {
    // #2175: the asker must be able to see the name a counsellor sees in this conversation.
    Session session = easyRandom.nextObject(Session.class);
    session.setSessionData(
        new ArrayList<>(
            List.of(
                new de.caritas.cob.userservice.api.model.SessionData(
                    session,
                    de.caritas.cob.userservice.api.model.SessionData.SessionDataType.REGISTRATION,
                    "displayName",
                    "Blauer Falke"),
                new de.caritas.cob.userservice.api.model.SessionData(
                    session,
                    de.caritas.cob.userservice.api.model.SessionData.SessionDataType.REGISTRATION,
                    "age",
                    "17"))));
    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(singletonList(session));

    var user = sessionService.getSessionsForUserId(USER_ID).get(0).getUser();

    assertEquals("Blauer Falke", user.getDisplayName());
    assertEquals(session.getUser().getUserId(), user.getId());
    assertEquals(
        new de.caritas.cob.userservice.api.helper.UsernameTranscoder()
            .decodeUsername(session.getUser().getUsername()),
        user.getUsername());
    // Only the alias is added; registration data stays out of the asker list.
    assertNull(user.getSessionData());
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments>
      sessionsWithoutAlias() {
    return java.util.stream.Stream.of(
        org.junit.jupiter.params.provider.Arguments.of("no session data", null, false),
        org.junit.jupiter.params.provider.Arguments.of("empty session data", null, true),
        org.junit.jupiter.params.provider.Arguments.of("null alias value", null, null),
        org.junit.jupiter.params.provider.Arguments.of("blank alias value", "   ", null));
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
  @org.junit.jupiter.params.provider.MethodSource("sessionsWithoutAlias")
  void getSessionsForUser_Should_ReturnNoAlias_When_sessionHasNoUsableDisplayName(
      String caseName, String aliasValue, Boolean emptyList) {
    Session session = easyRandom.nextObject(Session.class);
    if (Boolean.FALSE.equals(emptyList)) {
      session.setSessionData(null);
    } else if (Boolean.TRUE.equals(emptyList)) {
      session.setSessionData(new ArrayList<>());
    } else {
      session.setSessionData(
          new ArrayList<>(
              List.of(
                  new de.caritas.cob.userservice.api.model.SessionData(
                      session,
                      de.caritas.cob.userservice.api.model.SessionData.SessionDataType.REGISTRATION,
                      "displayName",
                      aliasValue))));
    }
    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(singletonList(session));

    var user = sessionService.getSessionsForUserId(USER_ID).get(0).getUser();

    assertNull(user.getDisplayName());
    assertEquals(session.getUser().getUserId(), user.getId());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void directListsResolveEachAccessRuleOncePerBatch(boolean byRoom) {
    var agency = new ConsultantAgency();
    agency.setAgencyId(4711L);
    var viewer = createConsultantWithAgencies(agency);
    var sessions = new ArrayList<Session>();
    var ids = new HashSet<Long>();
    var rooms = new HashSet<String>();
    for (long id = 1; id <= 20; id++) {
      var enquiry = giveAllowedSessionWithID(id, null);
      enquiry.setMainTopicId(42L);
      enquiry.setMatrixRoomId("room-" + id);
      sessions.add(enquiry);
      ids.add(id);
      rooms.add(enquiry.getMatrixRoomId());
    }
    when(agencyService.getAgencies(List.of(4711L))).thenReturn(AGENCY_DTO_LIST);
    var roles = Set.of(UserRole.CONSULTANT.getValue());
    List<ConsultantSessionResponseDTO> result;
    if (byRoom) {
      when(sessionRepository.findByMatrixRoomIdIn(rooms)).thenReturn(sessions);
      result = sessionService.getAllowedSessionsByConsultantAndRoomIds(viewer, rooms, roles);
    } else {
      when(sessionRepository.findListDetailsByIds(ids)).thenReturn(sessions);
      result = sessionService.getSessionsByIds(viewer, ids, roles);
    }
    assertThat(result)
        .extracting(row -> row.getSession().getId())
        .containsExactlyInAnyOrderElementsOf(ids);
    verify(agencyService).getAgencies(List.of(4711L));
    verify(consultantTopicRepository).findTopicIdsByConsultantId(viewer.getId());
    verify(sessionSupervisorRepository, never())
        .findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(any(), anyString());
    verify(groupChatParticipantRepository, never())
        .existsByChatIdAndConsultantId(any(), anyString());
  }

  @Test
  void aDirectListRechecksMembershipAndSupervisionBeforeEachRead() {
    var viewer = createConsultantWithAgencies();
    var assigned = giveAllowedSessionWithID(1L, viewer);
    var supervised = giveAllowedSessionWithID(2L, null);
    var restricted = giveAllowedSessionWithID(3L, viewer);
    var member = giveAllowedSessionWithID(4L, null);
    var rejected = giveAllowedSessionWithID(5L, viewer);
    var rows = List.of(assigned, supervised, restricted, member, rejected);
    rows.forEach(row -> row.setStatus(SessionStatus.IN_PROGRESS));
    rejected.setStatus(SessionStatus.REJECTED);
    var ids = Set.of(1L, 2L, 3L, 4L, 5L);
    var roles = Set.of(UserRole.CONSULTANT.getValue());
    when(sessionRepository.findListDetailsByIds(ids)).thenReturn(rows);
    when(membersOnlyChatAccess.membersOnlySessionIds(rows)).thenReturn(Set.of(3L, 4L));
    when(groupChatParticipantRepository.findMemberSessionIds(eq(viewer.getId()), any()))
        .thenReturn(List.of(4L))
        .thenReturn(List.of());
    when(sessionSupervisorRepository.findSupervisedSessionIds(eq(viewer.getId()), any()))
        .thenReturn(List.of(2L, 3L, 5L))
        .thenReturn(List.of());
    when(rejectionReadAccess.canRead(rejected, viewer)).thenReturn(false).thenReturn(true);
    assertThat(sessionService.getSessionsByIds(viewer, ids, roles))
        .extracting(row -> row.getSession().getId())
        .containsExactly(1L, 2L, 4L);
    assertThat(sessionService.getSessionsByIds(viewer, ids, roles))
        .extracting(row -> row.getSession().getId())
        .containsExactly(1L, 5L);
    verify(groupChatParticipantRepository, times(2))
        .findMemberSessionIds(eq(viewer.getId()), any());
    verify(sessionSupervisorRepository, times(2))
        .findSupervisedSessionIds(eq(viewer.getId()), any());
    verifyNoInteractions(agencyService, consultantTopicRepository);
  }

  @Test
  void theCrossTenantIdFallbackChecksOnlyPrivateMembershipsInOneRead() {
    var viewer = createConsultantWithAgencies();
    var allowed = giveAllowedSessionWithID(11L, null);
    var removed = giveAllowedSessionWithID(12L, viewer);
    var unrelated = giveAllowedSessionWithID(13L, null);
    var rows = List.of(allowed, removed, unrelated);
    var ids = Set.of(11L, 12L, 13L);
    when(sessionRepository.findListDetailsByIds(ids)).thenReturn(rows);
    when(membersOnlyChatAccess.membersOnlySessionIds(rows)).thenReturn(Set.of(11L, 12L));
    when(groupChatParticipantRepository.findMemberSessionIds(eq(viewer.getId()), any()))
        .thenReturn(List.of(11L));

    var result = sessionService.getDirectlyAssignedSessionsByIdsCrossTenant(viewer, ids);
    assertThat(result).extracting(row -> row.getSession().getId()).containsExactly(11L);
    verify(groupChatParticipantRepository).findMemberSessionIds(eq(viewer.getId()), any());
    verifyNoInteractions(consultantTopicRepository, agencyService);
  }

  @Test
  void directRoomReadsAllowTheAssignedAdvisorAcrossTenantsWithoutGrantingTheWholeAgency() {
    var agency = new ConsultantAgency();
    agency.setAgencyId(4711L);
    var viewer = createConsultantWithAgencies(agency);
    var known = giveAllowedSessionWithID(11L, viewer);
    var assigned = giveAllowedSessionWithID(22L, viewer);
    known.setMatrixRoomId("!local");
    known.setTenantId(1L);
    assigned.setMatrixRoomId("!accepted");
    assigned.setTenantId(2L);
    assigned.setStatus(SessionStatus.IN_PROGRESS);
    var rooms = Set.of("!local", "!accepted", "!foreign");
    when(sessionRepository.findByMatrixRoomIdIn(rooms)).thenReturn(List.of(known));
    when(sessionRepository.findCrossTenantRoomsForConsultant(
            Set.of("!accepted", "!foreign"), viewer.getId(), ANONYMOUS))
        .thenAnswer(
            call -> {
              assertTrue(TenantContext.isTechnicalOrSuperAdminContext());
              return List.of(assigned);
            });

    TenantContext.runIn(
        1L,
        () -> {
          var result =
              sessionService.getAllowedSessionsByConsultantAndRoomIds(
                  viewer, rooms, Set.of(UserRole.CONSULTANT.getValue()));
          assertThat(result).extracting(row -> row.getSession().getId()).containsExactly(11L, 22L);
          assertEquals(1L, TenantContext.getCurrentTenant());
        });
  }

  @Test
  void
      getAllowedSessionsByConsultantAndGroupIds_should_find_new_anonymous_enquiry_if_consultant_may_advise_consulting_type() {
    Session anonymousEnquiry =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    when(sessionRepository.findByMatrixRoomIdIn(singleton("matrixRoomId")))
        .thenReturn(singletonList(anonymousEnquiry));
    when(agencyService.getAgencies(singletonList(4711L))).thenReturn(AGENCY_DTO_LIST);
    ConsultantAgency agency = new ConsultantAgency();
    agency.setAgencyId(4711L);
    var consultant = createConsultantWithAgencies(agency);

    var sessionResponse =
        sessionService.getAllowedSessionsByConsultantAndRoomIds(
            consultant, singleton("matrixRoomId"), singleton(UserRole.CONSULTANT.getValue()));

    assertEquals(1, sessionResponse.size());
  }

  @Test
  void
      getAllowedSessionsByConsultantAndGroupIds_should_only_return_the_sessions_the_consultant_can_see() {
    // given
    List<Session> sessions = new ArrayList<>();
    ConsultantAgency agency = new ConsultantAgency();
    agency.setAgencyId(4711L);
    var consultant = createConsultantWithAgencies(agency);
    var allowedSession = giveAllowedSessionWithID(1L, consultant);
    sessions.add(giveAllowedSessionWithID(2L, null));
    sessions.add(allowedSession);
    when(sessionRepository.findByMatrixRoomIdIn(singleton("matrixRoomId"))).thenReturn(sessions);
    // when
    var sessionResponse =
        sessionService.getAllowedSessionsByConsultantAndRoomIds(
            consultant, singleton("matrixRoomId"), singleton(UserRole.CONSULTANT.getValue()));
    // then
    assertThat(sessionResponse).hasSize(1);
    assertThat(sessionResponse.get(0).getSession().getId()).isEqualTo(allowedSession.getId());
  }

  @Test
  void
      getSessionsByIds_should_find_new_anonymous_enquiry_if_consultant_may_advise_consulting_type() {
    Session anonymousEnquiry =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    when(sessionRepository.findListDetailsByIds(singleton(anonymousEnquiry.getId())))
        .thenReturn(singletonList(anonymousEnquiry));
    when(agencyService.getAgencies(singletonList(4711L))).thenReturn(AGENCY_DTO_LIST);
    ConsultantAgency agency = new ConsultantAgency();
    agency.setAgencyId(4711L);
    var consultant = createConsultantWithAgencies(agency);

    var sessionResponse =
        sessionService.getSessionsByIds(
            consultant,
            singleton(anonymousEnquiry.getId()),
            singleton(UserRole.CONSULTANT.getValue()));

    assertEquals(1, sessionResponse.size());
  }

  @Test
  void getSessionsByIds_should_not_find_registered_other_agency_session_by_topic_only() {
    Session registeredSession = easyRandom.nextObject(Session.class);
    registeredSession.setId(SESSION_ID);
    registeredSession.setAgencyId(275L);
    registeredSession.setConsultant(null);
    registeredSession.setMainTopicId(42L);
    registeredSession.setPostcode(POSTCODE);
    registeredSession.setRegistrationType(REGISTERED);
    registeredSession.setStatus(SessionStatus.NEW);

    ConsultantAgency agency = new ConsultantAgency();
    agency.setAgencyId(4711L);
    var consultant = createConsultantWithAgencies(agency);

    when(sessionRepository.findListDetailsByIds(singleton(SESSION_ID)))
        .thenReturn(singletonList(registeredSession));

    var sessionResponse =
        sessionService.getSessionsByIds(
            consultant, singleton(SESSION_ID), singleton(UserRole.CONSULTANT.getValue()));

    assertThat(sessionResponse).isEmpty();
  }

  @Test
  void getSessionsByUserAndGroupIds_should_find_session_for_anonymous_user_of_session() {
    Session anonymousEnquiry =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    anonymousEnquiry.setUser(USER);
    when(sessionRepository.findByMatrixRoomIdIn(singleton("matrixRoomId")))
        .thenReturn(singletonList(anonymousEnquiry));

    var sessionResponse = getSessionsByUserAndRoomIds(USER_ID);

    assertEquals(1, sessionResponse.size());
  }

  @Test
  void getSessionsByUserAndGroupIds_should_fail_if_user_is_not_owner_of_session() {
    Session anonymousEnquiry =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    anonymousEnquiry.setUser(USER);
    when(sessionRepository.findByMatrixRoomIdIn(singleton("matrixRoomId")))
        .thenReturn(singletonList(anonymousEnquiry));

    assertThrows(ForbiddenException.class, () -> getSessionsByUserAndRoomIds("someOtherId"));
  }

  private List<UserSessionResponseDTO> getSessionsByUserAndRoomIds(String someOtherId) {
    return sessionService.getSessionsByUserAndRoomIds(
        someOtherId, singleton("matrixRoomId"), singleton(UserRole.ANONYMOUS.getValue()));
  }

  @Test
  void getSessionsByUserAndSessionIds_should_find_session_for_anonymous_user_of_session() {
    Session anonymousEnquiry =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    anonymousEnquiry.setUser(USER);
    when(sessionRepository.findListDetailsByIds(singleton(anonymousEnquiry.getId())))
        .thenReturn(singletonList(anonymousEnquiry));

    var sessionResponse = getSomeUserId(USER_ID, anonymousEnquiry);

    assertEquals(1, sessionResponse.size());
  }

  @Test
  void getSessionsByUserAndSessionIds_should_fail_if_user_is_not_owner_of_session() {
    Session anonymousEnquiry =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    anonymousEnquiry.setUser(USER);
    when(sessionRepository.findListDetailsByIds(singleton(anonymousEnquiry.getId())))
        .thenReturn(singletonList(anonymousEnquiry));

    assertThrows(ForbiddenException.class, () -> getSomeUserId("someUserId", anonymousEnquiry));
  }

  private List<UserSessionResponseDTO> getSomeUserId(String someUserId, Session anonymousEnquiry) {
    return sessionService.getSessionsByUserAndSessionIds(
        someUserId, singleton(anonymousEnquiry.getId()), singleton(UserRole.ANONYMOUS.getValue()));
  }

  private Session giveAllowedSessionWithID(Long id, Consultant consultant) {
    Session allowedSession =
        createAnonymousNewEnquiryWithConsultingType(AGENCY_DTO_SUCHT.getConsultingType());
    allowedSession.setId(id);
    allowedSession.setConsultant(consultant);
    return allowedSession;
  }

  private Session createAnonymousNewEnquiryWithConsultingType(int consultingTypeId) {
    var session = easyRandom.nextObject(Session.class);
    session.setAgencyId(null);
    session.setTeamSession(false);
    session.setConsultant(null);
    session.setConsultingTypeId(consultingTypeId);
    session.setStatus(SessionStatus.NEW);
    session.setRegistrationType(ANONYMOUS);
    return session;
  }

  Consultant createConsultantWithAgencies(ConsultantAgency... agencies) {
    return Consultant.builder()
        .id(CONSULTANT_ID)
        .matrixUserId(MATRIX_USER_ID)
        .username("consultant")
        .firstName("first name")
        .lastName("last name")
        .email("consultant@cob.de")
        .absent(false)
        .teamConsultant(false)
        .languageFormal(false)
        .consultantAgencies(Set.of(agencies))
        .createDate(nowInUtc())
        .encourage2fa(true)
        .magicLinkLoginEnabled(true)
        .notifyEnquiriesRepeating(true)
        .notifyNewChatMessageFromAdviceSeeker(true)
        .status(ConsultantStatus.CREATED)
        .walkThroughEnabled(false)
        .languageCode(LanguageCode.de)
        .notificationsEnabled(false)
        .build();
  }

  // assertUserHasAccess

  @Test
  void assertUserHasAccess_Should_ThrowNotFoundException_When_SessionDoesNotExist() {
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.empty());
    AuthenticatedUser authenticatedUser = mock(AuthenticatedUser.class);

    assertThrows(
        NotFoundException.class,
        () -> sessionService.assertUserHasAccess(SESSION_ID, authenticatedUser));
  }

  @Test
  void assertUserHasAccess_Should_ReturnSession_When_UserIsOwner() {
    Session session = easyRandom.nextObject(Session.class);
    session.getUser().setUserId(USER_ID);
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
    AuthenticatedUser authenticatedUser = mock(AuthenticatedUser.class);
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(authenticatedUser.getRoles()).thenReturn(USER_ROLES);

    Session result = sessionService.assertUserHasAccess(session.getId(), authenticatedUser);

    assertThat(result).isEqualTo(session);
  }

  @Test
  void assertUserHasAccess_Should_ThrowForbiddenException_When_UserIsNotOwner() {
    Session session = easyRandom.nextObject(Session.class);
    when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
    AuthenticatedUser authenticatedUser = mock(AuthenticatedUser.class);
    when(authenticatedUser.getUserId()).thenReturn("some-other-user");
    when(authenticatedUser.getRoles()).thenReturn(USER_ROLES);

    assertThrows(
        ForbiddenException.class,
        () -> sessionService.assertUserHasAccess(session.getId(), authenticatedUser));
  }

  // isAnonymousStyleRegistration

  @Test
  void isAnonymousStyleRegistration_Should_ReturnFalse_When_SessionIsNull() {
    assertThat(sessionService.isAnonymousStyleRegistration(null)).isFalse();
  }

  @Test
  void isAnonymousStyleRegistration_Should_FollowTheStoredMark_AndNeverThePostcode() {
    // ORISO-UserService#1050: finishing such a conversation may deactivate the account behind it.
    var ordinary =
        Session.builder()
            .registrationType(Session.RegistrationType.REGISTERED)
            .status(SessionStatus.NEW)
            .postcode("00000")
            .build();
    var marked =
        Session.builder()
            .registrationType(Session.RegistrationType.REGISTERED)
            .status(SessionStatus.NEW)
            .postcode("10965")
            .anonymousStyle(true)
            .build();

    assertThat(sessionService.isAnonymousStyleRegistration(ordinary)).isFalse();
    assertThat(sessionService.isAnonymousStyleRegistration(marked)).isTrue();
  }

  @Test
  void isAnonymousStyleRegistration_Should_ReturnFalse_When_OnlyTheUsernameLooksAnonymous() {
    // ORISO-UserService#1697: stored registration facts decide, never the User-ID text.
    Session session = easyRandom.nextObject(Session.class);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setAnonymousStyle(false);
    session.setPostcode("12345");
    session.getUser().setUsername("Anonymous-abc123");

    assertThat(sessionService.isAnonymousStyleRegistration(session)).isFalse();
  }

  @Test
  void isAnonymousStyleRegistration_Should_ReturnTrue_When_AnimalGuestIsRegisteredAsAnonymous() {
    Session session = easyRandom.nextObject(Session.class);
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    session.setPostcode("12345");
    session.getUser().setUsername("katze_sam_4821");

    assertThat(sessionService.isAnonymousStyleRegistration(session)).isTrue();
  }

  @Test
  void isAnonymousStyleRegistration_Should_ReturnFalse_When_NormalRegisteredSession() {
    Session session = easyRandom.nextObject(Session.class);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setAnonymousStyle(false);
    session.setPostcode("12345");
    session.getUser().setUsername("regular-user");

    assertThat(sessionService.isAnonymousStyleRegistration(session)).isFalse();
  }

  // getSessionsForUserId — Forbidden from agency service returns empty list

  @Test
  void
      getSessionsForUserId_Should_ReturnSessionWithNullAgency_When_AgencyServiceReturnsForbidden() {
    Session session = easyRandom.nextObject(Session.class);
    session.setAgencyId(1L);
    when(sessionRepository.findByUserUserId(USER_ID)).thenReturn(List.of(session));
    when(agencyService.getAgencies(any()))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", null, null, null));

    List<UserSessionResponseDTO> result = sessionService.getSessionsForUserId(USER_ID);

    // 403 from agency service is swallowed; sessions still returned, agency field is null
    assertThat(result).hasSize(1);
    assertThat(result.get(0).getAgency()).isNull();
  }

  // getVisibleAnonymousLiveChatEnquiriesByIds — #774 open-path fallback

  @Test
  void
      getVisibleAnonymousLiveChatEnquiriesByIds_Should_ReturnEnquiry_When_ConsultantHasMatchingTopic() {
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn(CONSULTANT_ID);
    when(consultantTopicRepository.findTopicIdsByConsultantId(CONSULTANT_ID))
        .thenReturn(List.of(42L));

    Session liveChatEnquiry = easyRandom.nextObject(Session.class);
    liveChatEnquiry.setMainTopicId(42L);
    liveChatEnquiry.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    liveChatEnquiry.setStatus(SessionStatus.NEW);
    liveChatEnquiry.setConsultant(null);
    liveChatEnquiry.getUser().setDataPrivacyConfirmation(nowInUtc());

    when(sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
            eq(Set.of(103507L)),
            eq(Set.of(42L)),
            eq(SessionStatus.NEW),
            eq(Session.RegistrationType.ANONYMOUS)))
        .thenReturn(List.of(liveChatEnquiry));

    List<ConsultantSessionResponseDTO> result =
        sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(consultant, Set.of(103507L));

    assertThat(result).hasSize(1);
  }

  @Test
  void openingManyLiveChatEntriesBoundsEachLookupAndChecksTheAssignedTopicsOnce() {
    when(consultantTopicRepository.findTopicIdsByConsultantId(CONSULTANT_ID))
        .thenReturn(List.of(42L));
    var requested =
        LongStream.rangeClosed(1, 401).boxed().collect(Collectors.toCollection(LinkedHashSet::new));
    var eligible = Set.of(1L, 200L, 201L, 400L, 401L);
    when(sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
            any(), eq(Set.of(42L)), eq(SessionStatus.NEW), eq(ANONYMOUS)))
        .thenAnswer(
            call -> {
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              Set<Long> batch = call.getArgument(0);
              return batch.stream()
                  .filter(eligible::contains)
                  .map(id -> giveAllowedSessionWithID(id, null))
                  .toList();
            });

    assertThat(sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(CONSULTANT, requested))
        .extracting(row -> row.getSession().getId())
        .containsExactlyInAnyOrderElementsOf(eligible);

    verify(consultantTopicRepository).findTopicIdsByConsultantId(CONSULTANT_ID);
    ArgumentCaptor<Set<Long>> batches = ArgumentCaptor.captor();
    verify(sessionRepository, times(3))
        .findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
            batches.capture(), eq(Set.of(42L)), eq(SessionStatus.NEW), eq(ANONYMOUS));
    assertThat(batches.getAllValues()).extracting(Set::size).containsExactly(200, 200, 1);
    assertThat(batches.getAllValues())
        .flatExtracting(ids -> ids)
        .containsExactlyInAnyOrderElementsOf(requested);
  }

  @Test
  void aFailedSecondLiveChatBatchRestoresTheCallerAndReturnsNoPartialList() {
    var requested = LongStream.rangeClosed(1, 201).boxed().collect(Collectors.toSet());
    var failure = new DataRetrievalFailureException("unavailable");
    when(consultantTopicRepository.findTopicIdsByConsultantId(CONSULTANT_ID))
        .thenReturn(List.of(42L));
    when(sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
            any(), eq(Set.of(42L)), eq(SessionStatus.NEW), eq(ANONYMOUS)))
        .thenReturn(List.of(giveAllowedSessionWithID(1L, null)))
        .thenThrow(failure);

    TenantContext.runIn(
        11L,
        () -> {
          var caller = TenantContext.getCurrentTenantData();
          assertThat(
                  assertThrows(
                      DataRetrievalFailureException.class,
                      () ->
                          sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(
                              CONSULTANT, requested)))
              .isSameAs(failure);
          assertThat(TenantContext.getCurrentTenantData()).isSameAs(caller);
          assertThat(TenantContext.getCurrentTenant()).isEqualTo(11L);
        });
  }

  @Test
  void getVisibleAnonymousLiveChatEnquiriesByIds_Should_RunReadOnlyTransactional()
      throws Exception {
    Method method =
        SessionService.class.getMethod(
            "getVisibleAnonymousLiveChatEnquiriesByIds", Consultant.class, Set.class);

    Transactional transactional = method.getAnnotation(Transactional.class);

    assertNotNull(transactional);
    assertTrue(transactional.readOnly());
  }

  @Test
  void
      getDirectlyAssignedSessionsByIdsCrossTenant_Should_ReturnSession_When_ConsultantIsAssignedAdvisor() {
    Consultant consultant = mock(Consultant.class);

    // Only the directly-assigned advisor may resolve a cross-tenant session this way.
    Session spied = org.mockito.Mockito.spy(easyRandom.nextObject(Session.class));
    when(sessionRepository.findListDetailsByIds(Set.of(103510L))).thenReturn(List.of(spied));
    org.mockito.Mockito.doReturn(true).when(spied).isAdvisedBy(consultant);

    List<ConsultantSessionResponseDTO> result =
        sessionService.getDirectlyAssignedSessionsByIdsCrossTenant(consultant, Set.of(103510L));

    assertThat(result).hasSize(1);
  }

  @Test
  void getDirectlyAssignedSessionsByIdsCrossTenant_Should_RunReadOnlyTransactional()
      throws Exception {
    Method method =
        SessionService.class.getMethod(
            "getDirectlyAssignedSessionsByIdsCrossTenant", Consultant.class, Set.class);

    Transactional transactional = method.getAnnotation(Transactional.class);

    assertNotNull(transactional);
    assertTrue(transactional.readOnly());
  }

  @Test
  void
      getDirectlyAssignedSessionsByIdsCrossTenant_Should_ReturnEmpty_When_ConsultantIsNotAssigned() {
    Consultant consultant = mock(Consultant.class);
    Session spied = org.mockito.Mockito.spy(easyRandom.nextObject(Session.class));
    when(sessionRepository.findListDetailsByIds(Set.of(103510L))).thenReturn(List.of(spied));
    org.mockito.Mockito.doReturn(false).when(spied).isAdvisedBy(consultant);

    List<ConsultantSessionResponseDTO> result =
        sessionService.getDirectlyAssignedSessionsByIdsCrossTenant(consultant, Set.of(103510L));

    assertThat(result).isEmpty();
  }

  @Test
  void
      getVisibleAnonymousLiveChatEnquiriesByIds_Should_ReturnEmptyAndNotQuery_When_ConsultantHasNoTopics() {
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn(CONSULTANT_ID);
    when(consultantTopicRepository.findTopicIdsByConsultantId(CONSULTANT_ID)).thenReturn(List.of());

    List<ConsultantSessionResponseDTO> result =
        sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(consultant, Set.of(103507L));

    assertThat(result).isEmpty();
    verify(sessionRepository, never())
        .findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(any(), any(), any(), any());
  }

  @Test
  void getVisibleAnonymousLiveChatEnquiriesByIds_Should_ReturnEmpty_When_NoSessionIdsGiven() {
    Consultant consultant = mock(Consultant.class);

    List<ConsultantSessionResponseDTO> result =
        sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(consultant, Set.of());

    assertThat(result).isEmpty();
    verifyNoInteractions(consultantTopicRepository);
  }

  // findSessionByConsultantAndUserAndConsultingType — null guard paths

  @Test
  void findSessionByConsultantAndUserAndConsultingType_Should_ReturnEmpty_When_ConsultantIsNull() {
    Optional<Session> result =
        sessionService.findSessionByConsultantAndUserAndConsultingType(null, USER, 1);

    assertThat(result).isEmpty();
    verifyNoInteractions(sessionRepository);
  }

  @Test
  void findSessionByConsultantAndUserAndConsultingType_Should_ReturnEmpty_When_UserIsNull() {
    Optional<Session> result =
        sessionService.findSessionByConsultantAndUserAndConsultingType(CONSULTANT, null, 1);

    assertThat(result).isEmpty();
    verifyNoInteractions(sessionRepository);
  }

  @Test
  void saveSessionShouldDefaultRegisteredCounsellingToAgencyCounselling() {
    var session =
        Session.builder()
            .registrationType(REGISTERED)
            .postcode("10115")
            .status(SessionStatus.NEW)
            .teamSession(false)
            .build();
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertThat(session.getConversationType())
        .isEqualTo(de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
  }

  @Test
  void saveSessionShouldDefaultAnonymousSessionsToLiveChat() {
    var session =
        Session.builder()
            .registrationType(ANONYMOUS)
            .postcode("00000")
            .status(SessionStatus.NEW)
            .teamSession(false)
            .build();
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertThat(session.getConversationType())
        .isEqualTo(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
  }

  @Test
  void saveSessionShouldPreserveAnExplicitModalityOverConflictingLegacyFields() {
    var session =
        Session.builder()
            .registrationType(ANONYMOUS)
            .postcode("00000")
            .status(SessionStatus.NEW)
            .teamSession(true)
            .conversationType(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP)
            .build();
    when(sessionRepository.save(session)).thenReturn(session);

    sessionService.saveSession(session);

    assertThat(session.getConversationType())
        .isEqualTo(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
  }

  private static Session enquiry(Long tenantId, Consultant consultant) {
    var user = new User();
    user.setUserId("asker");
    var session = new Session();
    session.setId(7L);
    session.setTenantId(tenantId);
    session.setAgencyId(3L);
    session.setUser(user);
    session.setMatrixRoomId("!room:example");
    session.setConsultant(consultant);
    session.setStatus(SessionStatus.INITIAL);
    return session;
  }

  @Test
  void finalizeEnquiryRefusesASessionThatNoLongerExists() {
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class,
        () -> sessionService.finalizeEnquiry(enquiry(1L, null), "de", "!room:example"));
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void finalizeEnquiryRefusesARejectedSession() {
    var current = enquiry(1L, null);
    current.setStatus(SessionStatus.REJECTED);
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(current));

    assertThrows(
        ConflictException.class,
        () -> sessionService.finalizeEnquiry(enquiry(1L, null), "de", "!room:example"));
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void finalizeEnquiryRefusesAnEnquiryThatWasAlreadySent() {
    var current = enquiry(1L, null);
    current.setEnquiryMessageDate(java.time.LocalDateTime.now());
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(current));

    assertThrows(
        ConflictException.class,
        () -> sessionService.finalizeEnquiry(enquiry(1L, null), "de", "!room:example"));
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void finalizeEnquiryRefusesASessionOfAnotherTenant() {
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(enquiry(2L, null)));

    assertThrows(
        ConflictException.class,
        () -> sessionService.finalizeEnquiry(enquiry(1L, null), "de", "!room:example"));
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void finalizeEnquiryMakesAnUnassignedEnquiryNew() {
    var current = enquiry(1L, null);
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(current));
    when(sessionRepository.save(current)).thenReturn(current);

    var saved = sessionService.finalizeEnquiry(enquiry(1L, null), "de", "!room:example");

    assertThat(saved.getStatus()).isEqualTo(SessionStatus.NEW);
    assertThat(saved.getEnquiryMessageDate()).isNotNull();
  }

  @Test
  void finalizeEnquiryPutsAnAssignedEnquiryInProgress() {
    var consultant = new Consultant();
    var current = enquiry(1L, consultant);
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(current));
    when(sessionRepository.save(current)).thenReturn(current);

    var saved = sessionService.finalizeEnquiry(enquiry(1L, consultant), "de", "!room:example");

    assertThat(saved.getStatus()).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(saved.getEnquiryMessageDate()).isNotNull();
  }

  @Test
  void finalizeEnquiryRecordsTheFirstMessageOnTheAccountBeforeLockingTheSession() {
    var current = enquiry(1L, null);
    when(sessionRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(current));
    when(sessionRepository.save(current)).thenReturn(current);

    var saved = sessionService.finalizeEnquiry(enquiry(1L, null), "de", "!room:example");

    // ORISO-Frontend#1605: account first, session second, the lock order of the deletion job.
    var order = org.mockito.Mockito.inOrder(sessionRepository);
    order
        .verify(sessionRepository)
        .recordFirstMessageOfUser("asker", saved.getEnquiryMessageDate());
    order.verify(sessionRepository).findByIdForUpdate(7L);
  }
}
