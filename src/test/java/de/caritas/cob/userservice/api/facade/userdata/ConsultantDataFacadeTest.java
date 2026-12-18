package de.caritas.cob.userservice.api.facade.userdata;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.ABSENCE_DTO;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ABSENCE_DTO_WITH_EMPTY_MESSAGE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ABSENCE_DTO_WITH_HTML_AND_JS;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ABSENCE_DTO_WITH_NULL_MESSAGE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MESSAGE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.AccountManager;
import de.caritas.cob.userservice.api.adapters.web.dto.AbsenceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantPublicName;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class ConsultantDataFacadeTest {

  private ConsultantDataFacade consultantDataFacade;
  @Mock private ConsultantService consultantService;
  @Mock private AccountManager accountManager;
  @Mock private UserDtoMapper userDtoMapper;

  @Mock private ChatRepository chats;

  @Mock private AbsenceAppointmentCancellation absenceAppointmentCancellation;

  @BeforeEach
  void setUp() {
    consultantDataFacade =
        new ConsultantDataFacade(
            consultantService,
            accountManager,
            userDtoMapper,
            new MembersOnlyChatAccess(chats, Mockito.mock(GroupChatParticipantRepository.class)),
            absenceAppointmentCancellation);
  }

  @Test
  public void updateConsultantAbsent_Should_UpdateAbsenceMessageAndIsAbsence() {
    when(consultantService.saveConsultant(Mockito.any(Consultant.class))).thenReturn(CONSULTANT);

    Consultant consultant = consultantDataFacade.updateConsultantAbsent(CONSULTANT, ABSENCE_DTO);

    assertEquals(consultant.getAbsenceMessage(), ABSENCE_DTO.getMessage());
    assertEquals(consultant.isAbsent(), ABSENCE_DTO.getAbsent());
  }

  @Test
  public void updateConsultantAbsent_Should_RemoveHtmlCodeAndJsFromMessageForXssProtection() {
    when(consultantService.saveConsultant(Mockito.any(Consultant.class))).thenReturn(CONSULTANT);

    Consultant consultant =
        consultantDataFacade.updateConsultantAbsent(CONSULTANT, ABSENCE_DTO_WITH_HTML_AND_JS);

    assertEquals(consultant.isAbsent(), ABSENCE_DTO_WITH_HTML_AND_JS.getAbsent());
    assertNotEquals(consultant.getAbsenceMessage(), ABSENCE_DTO_WITH_HTML_AND_JS.getMessage());
    assertEquals(MESSAGE, consultant.getAbsenceMessage());
  }

  @Test
  public void updateConsultantAbsent_Should_StoreThePlannedRange() {
    var consultant = new Consultant();
    var absence =
        new AbsenceDTO()
            .absent(true)
            .message("Im Urlaub")
            .start(LocalDate.of(2026, 12, 21))
            .end(LocalDate.of(2027, 1, 3));

    consultantDataFacade.updateConsultantAbsent(consultant, absence);

    ArgumentCaptor<Consultant> captor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(captor.capture());
    assertEquals(LocalDate.of(2026, 12, 21), captor.getValue().getAbsenceStart());
    assertEquals(LocalDate.of(2027, 1, 3), captor.getValue().getAbsenceEnd());
  }

  @Test
  public void updateConsultantAbsent_Should_ClearTheRange_WhenSwitchedOff() {
    var consultant = new Consultant();
    consultant.setAbsent(true);
    consultant.setAbsenceStart(LocalDate.of(2026, 12, 21));
    consultant.setAbsenceEnd(LocalDate.of(2027, 1, 3));

    consultantDataFacade.updateConsultantAbsent(
        consultant,
        new AbsenceDTO()
            .absent(false)
            .start(LocalDate.of(2026, 12, 21))
            .end(LocalDate.of(2027, 1, 3)));

    ArgumentCaptor<Consultant> captor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(captor.capture());
    assertNull(captor.getValue().getAbsenceStart());
    assertNull(captor.getValue().getAbsenceEnd());
  }

  /** ORISO-Frontend#2500: switching the absence on cancels the appointments in it. */
  @Test
  public void updateConsultantAbsent_Should_CancelTheAppointmentsInTheAbsence_WhenSwitchedOn() {
    var saved = new Consultant();
    when(consultantService.saveConsultant(Mockito.any(Consultant.class))).thenReturn(saved);
    var absence = new AbsenceDTO().absent(true);

    consultantDataFacade.updateConsultantAbsent(new Consultant(), absence);

    Mockito.verify(absenceAppointmentCancellation).onAbsenceSaved(saved);
  }

  @Test
  public void updateConsultantAbsent_Should_CancelNothing_WhenSwitchedOff() {
    var absence = new AbsenceDTO().absent(false);

    consultantDataFacade.updateConsultantAbsent(new Consultant(), absence);

    Mockito.verifyNoInteractions(absenceAppointmentCancellation);
  }

  @Test
  public void updateConsultantAbsent_Should_KeepTheAbsence_WhenCancellingFails() {
    var saved = new Consultant();
    when(consultantService.saveConsultant(Mockito.any(Consultant.class))).thenReturn(saved);
    when(absenceAppointmentCancellation.onAbsenceSaved(saved))
        .thenThrow(new IllegalStateException("db down"));
    var absence = new AbsenceDTO().absent(true);

    assertEquals(saved, consultantDataFacade.updateConsultantAbsent(new Consultant(), absence));
  }

  @Test
  public void updateConsultantAbsent_Should_Reject_AnEndBeforeTheStart() {
    var absence =
        new AbsenceDTO()
            .absent(true)
            .start(LocalDate.of(2027, 1, 3))
            .end(LocalDate.of(2026, 12, 21));

    assertThrows(
        BadRequestException.class,
        () -> consultantDataFacade.updateConsultantAbsent(new Consultant(), absence));
    Mockito.verifyNoInteractions(consultantService);
  }

  @Test
  public void
      updateConsultantAbsent_Should_SetAbsenceMessageToNull_WhenAbsenceMessageFromDtoIsEmpty() {
    consultantDataFacade.updateConsultantAbsent(CONSULTANT, ABSENCE_DTO_WITH_EMPTY_MESSAGE);

    ArgumentCaptor<Consultant> captor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(captor.capture());
    assertNull(captor.getValue().getAbsenceMessage());
  }

  @Test
  public void
      updateConsultantAbsent_Should_SetAbsenceMessageToNull_WhenAbsenceMessageFromDtoIsNull() {
    consultantDataFacade.updateConsultantAbsent(CONSULTANT, ABSENCE_DTO_WITH_NULL_MESSAGE);

    ArgumentCaptor<Consultant> captor = ArgumentCaptor.forClass(Consultant.class);
    verify(consultantService).saveConsultant(captor.capture());
    assertNull(captor.getValue().getAbsenceMessage());
  }

  @Test
  public void addConsultantDisplayNameToSessionList_GroupSession_Should_AddConsultantDisplayName() {

    List<GroupSessionResponseDTO> sessions = new ArrayList<>();
    sessions.add(new GroupSessionResponseDTO().consultant(new GroupSessionConsultantDTO()));

    GroupSessionListResponseDTO response = new GroupSessionListResponseDTO().sessions(sessions);

    var userName = RandomStringUtils.randomAlphanumeric(16);
    sessions.get(0).getConsultant().setUsername(userName);
    var displayName = RandomStringUtils.randomAlphanumeric(16);

    Map<String, Object> map = Map.of("displayName", displayName);
    when(userDtoMapper.displayNameOf(map)).thenReturn(displayName);
    when(accountManager.findConsultantByUsername(userName)).thenReturn(Optional.of(map));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertEquals(displayName, response.getSessions().get(0).getConsultant().getDisplayName());
  }

  @Test
  public void addConsultantDisplayNameToSessionList_UserSession_Should_AddConsultantDisplayName() {

    List<UserSessionResponseDTO> sessions = new ArrayList<>();
    sessions.add(new UserSessionResponseDTO().consultant(new SessionConsultantForUserDTO()));

    UserSessionListResponseDTO response = new UserSessionListResponseDTO().sessions(sessions);

    var userName = RandomStringUtils.randomAlphanumeric(16);
    sessions.get(0).getConsultant().setUsername(userName);
    var displayName = RandomStringUtils.randomAlphanumeric(16);

    Map<String, Object> map = Map.of("displayName", displayName);
    when(userDtoMapper.displayNameOf(map)).thenReturn(displayName);
    when(accountManager.findConsultantByUsername(userName)).thenReturn(Optional.of(map));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertEquals(displayName, response.getSessions().get(0).getConsultant().getDisplayName());
  }

  // ---------------------------------------------------------------------------
  // Extended coverage — 2026-07-03
  // ---------------------------------------------------------------------------

  // --- addConsultantDisplayNameToSessionList(GroupSessionListResponseDTO) ---

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_ReturnEarly_When_DtoIsNull() {
    consultantDataFacade.addConsultantDisplayNameToSessionList((GroupSessionListResponseDTO) null);

    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_ReturnEarly_When_SessionsIsNull() {
    GroupSessionListResponseDTO response = new GroupSessionListResponseDTO();

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_SkipSession_When_ConsultantIsNull() {
    GroupSessionResponseDTO session = new GroupSessionResponseDTO();
    GroupSessionListResponseDTO response =
        new GroupSessionListResponseDTO().sessions(List.of(session));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_SkipSession_When_ConsultantUsernameIsNull() {
    GroupSessionResponseDTO session = new GroupSessionResponseDTO();
    GroupSessionConsultantDTO consultant = new GroupSessionConsultantDTO();
    session.setConsultant(consultant);
    GroupSessionListResponseDTO response =
        new GroupSessionListResponseDTO().sessions(List.of(session));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    Mockito.verifyNoInteractions(accountManager);
  }

  /**
   * FE#2494 *4: the counsellor view of a session carries only the id; the team reader's banner
   * needs the public name, so the username is resolved by id and the display name follows.
   */
  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_ResolveUsernameById_When_OnlyIdIsKnown() {
    var session = new GroupSessionResponseDTO();
    var consultant = new GroupSessionConsultantDTO();
    consultant.setId("owner-1");
    consultant.setFirstName("Real");
    consultant.setLastName("Name");
    session.setConsultant(consultant);
    var response = new GroupSessionListResponseDTO().sessions(List.of(session));
    when(consultantService.publicNames(List.of("owner-1")))
        .thenReturn(
            Map.of("owner-1", new ConsultantPublicName("owner-1", "marge.public", "Marge S.")));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertEquals("marge.public", consultant.getUsername());
    assertEquals("Marge S.", consultant.getDisplayName());
  }

  /** CodeRabbit: rows of the same counsellor share one lookup. */
  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_ResolveEachCounsellorOnce() {
    var first = new GroupSessionConsultantDTO();
    first.setId("owner-1");
    var second = new GroupSessionConsultantDTO();
    second.setId("owner-1");
    var one = new GroupSessionResponseDTO();
    one.setConsultant(first);
    var two = new GroupSessionResponseDTO();
    two.setConsultant(second);
    when(consultantService.publicNames(List.of("owner-1")))
        .thenReturn(Map.of("owner-1", new ConsultantPublicName("owner-1", "marge.public", null)));

    consultantDataFacade.addConsultantDisplayNameToSessionList(
        new GroupSessionListResponseDTO().sessions(List.of(one, two)));

    verify(consultantService).publicNames(List.of("owner-1"));
    Mockito.verifyNoInteractions(accountManager);
    assertEquals("marge.public", second.getUsername());
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_LeaveNamesEmpty_When_IdIsUnknown() {
    var session = new GroupSessionResponseDTO();
    var consultant = new GroupSessionConsultantDTO();
    consultant.setId("gone");
    consultant.setFirstName("Real");
    consultant.setLastName("Name");
    session.setConsultant(consultant);
    var response = new GroupSessionListResponseDTO().sessions(List.of(session));
    when(consultantService.publicNames(List.of("gone"))).thenReturn(Map.of());

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertNull(consultant.getUsername(), "never the real name");
    assertNull(consultant.getDisplayName(), "never the real name");
    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_NotSetDisplayName_When_AccountManagerReturnsEmpty() {
    GroupSessionResponseDTO session = new GroupSessionResponseDTO();
    GroupSessionConsultantDTO consultant = new GroupSessionConsultantDTO();
    consultant.setUsername("someuser");
    session.setConsultant(consultant);
    GroupSessionListResponseDTO response =
        new GroupSessionListResponseDTO().sessions(List.of(session));
    when(accountManager.findConsultantByUsername("someuser")).thenReturn(Optional.empty());

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertNull(response.getSessions().get(0).getConsultant().getDisplayName());
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_GroupSession_Should_ContinueProcessing_When_AccountManagerThrows() {
    GroupSessionResponseDTO session = new GroupSessionResponseDTO();
    GroupSessionConsultantDTO consultant = new GroupSessionConsultantDTO();
    consultant.setUsername("someuser");
    session.setConsultant(consultant);
    GroupSessionListResponseDTO response =
        new GroupSessionListResponseDTO().sessions(List.of(session));
    when(accountManager.findConsultantByUsername("someuser"))
        .thenThrow(new RuntimeException("keycloak down"));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertNull(response.getSessions().get(0).getConsultant().getDisplayName());
  }

  // --- addConsultantDisplayNameToSessionList(UserSessionListResponseDTO) ---

  @Test
  public void
      addConsultantDisplayNameToSessionList_UserSession_Should_ReturnEarly_When_DtoIsNull() {
    consultantDataFacade.addConsultantDisplayNameToSessionList((UserSessionListResponseDTO) null);

    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_UserSession_Should_ReturnEarly_When_SessionsIsNull() {
    UserSessionListResponseDTO response = new UserSessionListResponseDTO();

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_UserSession_Should_ContinueProcessing_When_AccountManagerThrows() {
    UserSessionResponseDTO session = new UserSessionResponseDTO();
    SessionConsultantForUserDTO consultant = new SessionConsultantForUserDTO();
    consultant.setUsername("someuser");
    session.setConsultant(consultant);
    UserSessionListResponseDTO response =
        new UserSessionListResponseDTO().sessions(List.of(session));
    when(accountManager.findConsultantByUsername("someuser"))
        .thenThrow(new RuntimeException("keycloak down"));

    consultantDataFacade.addConsultantDisplayNameToSessionList(response);

    assertNull(response.getSessions().get(0).getConsultant().getDisplayName());
  }

  // --- addConsultantDisplayNameToSessionList(List<ConsultantSessionResponseDTO>) ---

  @Test
  public void
      addConsultantDisplayNameToSessionList_ConsultantSession_Should_SkipSession_When_ConsultantIsNull() {
    ConsultantSessionResponseDTO session = new ConsultantSessionResponseDTO();

    consultantDataFacade.addConsultantDisplayNameToSessionList(List.of(session));

    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_ConsultantSession_Should_NotSetDisplayName_When_AccountManagerReturnsEmpty() {
    ConsultantSessionResponseDTO session = new ConsultantSessionResponseDTO();
    SessionConsultantForConsultantDTO consultant = new SessionConsultantForConsultantDTO();
    consultant.setUsername("chatowner");
    session.setConsultant(consultant);
    when(accountManager.findConsultantByUsername("chatowner")).thenReturn(Optional.empty());

    consultantDataFacade.addConsultantDisplayNameToSessionList(List.of(session));

    assertNull(session.getConsultant().getDisplayName());
  }

  @Test
  public void
      addConsultantDisplayNameToSessionList_ConsultantSession_Should_ContinueProcessing_When_AccountManagerThrows() {
    ConsultantSessionResponseDTO session = new ConsultantSessionResponseDTO();
    SessionConsultantForConsultantDTO consultant = new SessionConsultantForConsultantDTO();
    consultant.setUsername("chatowner");
    session.setConsultant(consultant);
    when(accountManager.findConsultantByUsername("chatowner"))
        .thenThrow(new RuntimeException("service unavailable"));

    consultantDataFacade.addConsultantDisplayNameToSessionList(List.of(session));

    assertNull(session.getConsultant().getDisplayName());
  }

  @Test
  void askerNamesWithKnownIdsDoNotRetryEachUsername() {
    var rows =
        IntStream.range(0, 20)
            .mapToObj(
                i -> {
                  var consultant = new SessionConsultantForUserDTO();
                  consultant.setConsultantId("id-" + i);
                  consultant.setUsername("login-" + i);
                  return new UserSessionResponseDTO().consultant(consultant);
                })
            .toList();

    consultantDataFacade.addConsultantDisplayNameToSessionList(
        new UserSessionListResponseDTO().sessions(rows));

    Mockito.verifyNoInteractions(accountManager);
    verify(consultantService).publicNames(Mockito.argThat(ids -> ids.size() == 20));
  }

  @Test
  void distinctChatOwnersAreNeverQueriedOneUsernameAtATime() {
    var rows =
        IntStream.range(0, 1000)
            .mapToObj(
                i ->
                    new ConsultantSessionResponseDTO()
                        .consultant(
                            new SessionConsultantForConsultantDTO()
                                .id("id-" + i)
                                .username("owner-" + i)))
            .toList();

    consultantDataFacade.addConsultantDisplayNameToSessionList(rows);

    Mockito.verifyNoInteractions(accountManager);
    verify(consultantService).publicNames(Mockito.argThat(ids -> ids.size() == 1000));
  }

  @Test
  void aFailedNameBatchNeverRetriesEachRowOrResolvesAReusedUsername() {
    var rows =
        IntStream.range(0, 1000)
            .mapToObj(
                i ->
                    new ConsultantSessionResponseDTO()
                        .consultant(
                            new SessionConsultantForConsultantDTO().id("id").username("login")))
            .toList();
    when(consultantService.publicNames(List.of("id"))).thenThrow(new IllegalStateException());

    consultantDataFacade.addConsultantDisplayNameToSessionList(rows);

    verify(consultantService).publicNames(List.of("id"));
    Mockito.verifyNoInteractions(accountManager);
    rows.forEach(row -> assertNull(row.getConsultant().getDisplayName()));
  }

  @Test
  void aThousandChatsWithTheSameOwnerNeedOneNameLookupAndRefreshOnTheNextRequest() {
    var rows =
        IntStream.range(0, 1000)
            .mapToObj(
                i ->
                    new ConsultantSessionResponseDTO()
                        .consultant(new SessionConsultantForConsultantDTO().username("owner")))
            .toList();
    Map<String, Object> account = Map.of("displayName", "Public");
    when(accountManager.findConsultantByUsername("owner")).thenReturn(Optional.of(account));
    when(userDtoMapper.displayNameOf(account)).thenReturn("Public", "Updated");

    consultantDataFacade.addConsultantDisplayNameToSessionList(rows);

    verify(accountManager).findConsultantByUsername("owner");
    rows.forEach(row -> assertEquals("Public", row.getConsultant().getDisplayName()));
    consultantDataFacade.addConsultantDisplayNameToSessionList(rows);
    rows.forEach(row -> assertEquals("Updated", row.getConsultant().getDisplayName()));
  }

  @Test
  void oneUnavailableOwnerDoesNotPreventEnrichingTheNextOneOrCauseRetries() {
    var missing = new UserSessionResponseDTO().consultant(new SessionConsultantForUserDTO());
    missing.getConsultant().setUsername("missing");
    var found = new UserSessionResponseDTO().consultant(new SessionConsultantForUserDTO());
    found.getConsultant().setUsername("other");
    Map<String, Object> account = Map.of("displayName", "Public");
    when(accountManager.findConsultantByUsername("missing")).thenThrow(new IllegalStateException());
    when(accountManager.findConsultantByUsername("other")).thenReturn(Optional.of(account));
    when(userDtoMapper.displayNameOf(account)).thenReturn("Public");

    consultantDataFacade.addConsultantDisplayNameToSessionList(
        new UserSessionListResponseDTO().sessions(List.of(missing, missing, found)));

    verify(accountManager).findConsultantByUsername("missing");
    assertNull(missing.getConsultant().getDisplayName());
    assertEquals("Public", found.getConsultant().getDisplayName());
  }

  @Test
  void aNameResolvedThroughOneChatIsNotReusedAcrossAnotherChatGate() {
    var internal =
        new GroupSessionResponseDTO()
            .chat(new UserChatDTO())
            .consultant(new GroupSessionConsultantDTO());
    internal.getChat().setId(1L);
    internal.getConsultant().setUsername("owner");
    var ordinary =
        new GroupSessionResponseDTO()
            .chat(new UserChatDTO())
            .consultant(new GroupSessionConsultantDTO());
    ordinary.getChat().setId(2L);
    ordinary.getConsultant().setUsername("owner");
    Map<String, Object> account = Map.of("displayName", "Colleague");
    when(chats.findMembersOnlyIds(List.of(1L, 2L))).thenReturn(java.util.Set.of(1L));
    when(accountManager.findConsultantByUsername("owner"))
        .thenAnswer(
            call ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? Optional.of(account)
                    : Optional.empty());
    when(userDtoMapper.displayNameOf(account)).thenReturn("Colleague");

    consultantDataFacade.addConsultantDisplayNameToSessionList(
        new GroupSessionListResponseDTO().sessions(List.of(internal, ordinary)));

    assertEquals("Colleague", internal.getConsultant().getDisplayName());
    assertNull(ordinary.getConsultant().getDisplayName());
    verify(chats).findMembersOnlyIds(List.of(1L, 2L));
  }

  @Test
  void aSharedOwnerIdIsReadSeparatelyForRestrictedChatsAndOrdinarySessions() {
    var restricted =
        new GroupSessionResponseDTO()
            .consultant(new GroupSessionConsultantDTO())
            .chat(new UserChatDTO());
    restricted.getConsultant().setId("id");
    restricted.getChat().setId(99L);
    var ordinary = new GroupSessionResponseDTO().consultant(new GroupSessionConsultantDTO());
    ordinary.getConsultant().setId("id");
    when(chats.findMembersOnlyIds(List.of(99L))).thenReturn(java.util.Set.of(99L));
    when(consultantService.publicNames(List.of("id")))
        .thenAnswer(
            call ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? Map.of("id", new ConsultantPublicName("id", "alias", "Public"))
                    : Map.of());

    TenantContext.runIn(
        44L,
        () -> {
          consultantDataFacade.addConsultantDisplayNameToSessionList(
              new GroupSessionListResponseDTO().sessions(List.of(restricted, ordinary)));
          assertEquals(44L, TenantContext.getCurrentTenant());
        });
    assertEquals("alias", restricted.getConsultant().getUsername());
    assertEquals("Public", restricted.getConsultant().getDisplayName());
    assertNull(ordinary.getConsultant().getUsername());
    assertNull(ordinary.getConsultant().getDisplayName());
    verify(consultantService, Mockito.times(2)).publicNames(List.of("id"));
    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  void failureToDetermineChatScopeNeverBroadensANameRead() {
    var row =
        new GroupSessionResponseDTO()
            .consultant(new GroupSessionConsultantDTO())
            .chat(new UserChatDTO());
    row.getConsultant().setId("id");
    row.getChat().setId(99L);
    when(chats.findMembersOnlyIds(List.of(99L))).thenThrow(new IllegalStateException());

    consultantDataFacade.addConsultantDisplayNameToSessionList(
        new GroupSessionListResponseDTO().sessions(List.of(row)));

    assertNull(row.getConsultant().getDisplayName());
    Mockito.verifyNoInteractions(consultantService, accountManager);
  }
}
