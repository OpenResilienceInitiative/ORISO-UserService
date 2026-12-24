package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.notification.SupervisorAddedEmailNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;

@ExtendWith(MockitoExtension.class)
class SessionSupervisorControllerTest {

  @Mock private SessionSupervisorFacade sessionSupervisorFacade;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private UserAccountService userAccountService;
  @Mock private EventNotificationService eventNotificationService;
  @Mock private SupervisorAddedEmailNotificationService supervisorAddedEmailNotificationService;
  @Mock private SessionService sessionService;

  private SessionSupervisorController controller;

  @BeforeEach
  void setUp() {
    controller =
        new SessionSupervisorController(
            sessionSupervisorFacade,
            authenticatedUser,
            userAccountService,
            eventNotificationService,
            supervisorAddedEmailNotificationService,
            sessionService,
            new ConsultantDisplayNameResolver());
  }

  @Test
  void addSupervisor_happyPath_returnsCreatedAndDelegates() {
    // Business reason: adding a supervisor must persist and return created supervisor identity
    // data.
    var request = new SessionSupervisorController.AddSupervisorRequestDTO();
    request.setSupervisorConsultantId("sup-1");
    request.setNotes("observe");
    var current = consultant("current-1", "Current");
    var created = supervisor(15L, "sup-1", "added-by", "Display Name", "Full Name", user("u-1"));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.addSupervisor(55L, "sup-1", current, null, "observe"))
        .thenReturn(created);

    var response = controller.addSupervisor(55L, request);

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(15L, response.getBody().getId());
    assertEquals("sup-1", response.getBody().getSupervisorConsultantId());
    verify(sessionSupervisorFacade).addSupervisor(55L, "sup-1", current, null, "observe");
    verify(eventNotificationService)
        .createSupervisorAddedNotification(any(), eq("u-1"), eq("Display Name"));
    verify(eventNotificationService).createSupervisorAssignedNotification(any(), eq("sup-1"));
  }

  @Test
  void addSupervisor_consultantMissing_returnsForbidden() {
    // Business reason: only validated consultants may manage supervisors for a session.
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(null);
    var request = new SessionSupervisorController.AddSupervisorRequestDTO();
    request.setSupervisorConsultantId("sup-1");

    var response = controller.addSupervisor(55L, request);

    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    verify(sessionSupervisorFacade, never()).addSupervisor(any(), any(), any(), any(), any());
  }

  @Test
  void addSupervisor_optionalDataMissing_noThrowAndNoAdviceSeekerNotification() {
    // Business reason: notification side effects must not crash when optional user/session data is
    // absent.
    var request = new SessionSupervisorController.AddSupervisorRequestDTO();
    request.setSupervisorConsultantId("sup-1");
    var current = consultant("current-1", "Current");
    var created =
        supervisor(
            16L,
            "sup-1",
            "added-by",
            null,
            "Fallback Full Name",
            null /* session user intentionally null */);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.addSupervisor(56L, "sup-1", current, null, null))
        .thenReturn(created);

    var response = controller.addSupervisor(56L, request);

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    verify(eventNotificationService, never())
        .createSupervisorAddedNotification(any(), any(), any());
    // #1201: this used to assert on notifySupervisorAdded's `supervisorDisplayName`, a parameter
    // nothing ever read -- so it guarded nothing observable while looking like a privacy check.
    // The parameter is gone; what this test is actually about is that a session without a user
    // produces no advice-seeker notification and no crash. The real-name guarantee is pinned by
    // the two tests below, on the sink that is actually observable.
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorAdded(eq(null), any(Consultant.class), eq(77L), eq(null), eq("token"));
  }

  @Test
  void removeSupervisor_happyPath_returnsNoContentAndTriggersSideEffects() {
    // Business reason: removing a supervisor must trigger user-facing removal notification and
    // email.
    var current = consultant("current-1", "Current");
    var existing =
        supervisor(20L, "sup-2", "added-by", "Supervisor Display", "Supervisor Full", user("u-2"));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.getSupervisors(90L)).thenReturn(List.of(existing));
    when(sessionService.getSession(90L)).thenReturn(Optional.of(existing.getSession()));

    var response = controller.removeSupervisor(90L, 20L);

    assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    verify(sessionSupervisorFacade).removeSupervisor(90L, 20L, current);
    verify(eventNotificationService)
        .createSupervisorRemovedNotification(any(), eq("u-2"), eq("Supervisor Display"));
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorRemoved(
            any(User.class), any(Consultant.class), eq(77L), eq(null), eq("token"));
  }

  // ---- ORISO-Frontend#2494 *6: one swap call, the advice seeker told at most once ----

  private SessionSupervisorFacade.SupervisorReplacement replacement() {
    var client = user("u-9");
    var old = supervisor(30L, "sup-old", "added-by", "Mona S.", "Mona Full", client);
    var added = supervisor(31L, "sup-new", "added-by", "Blinky F.", "Blinky Full", client);
    added.setSession(old.getSession());
    added.setReplacesSessionSupervisorId(30L);
    return new SessionSupervisorFacade.SupervisorReplacement(added, old);
  }

  private SessionSupervisorController.ReplaceSupervisorRequestDTO replaceRequest(Boolean notify) {
    var request = new SessionSupervisorController.ReplaceSupervisorRequestDTO();
    request.setSupervisorConsultantId("sup-new");
    request.setNotes("Elternzeit");
    request.setNotifyClient(notify);
    return request;
  }

  @Test
  void validationAcceptsAllThreeReturnDecisionsAndRejectsOtherValues() {
    try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
      var validator = factory.getValidator();
      for (String value : java.util.List.of("take_back", "later", "keep_permanent")) {
        org.assertj.core.api.Assertions.assertThat(
                validator.validate(new SessionSupervisorController.ReturnAnswer(value)))
            .isEmpty();
      }
      for (String value : new String[] {null, "", "typo"}) {
        org.assertj.core.api.Assertions.assertThat(
                validator.validate(new SessionSupervisorController.ReturnAnswer(value)))
            .isNotEmpty();
      }
    }
  }

  @Test
  void takeBackNotifiesCounsellorAndStandInWithoutTellingTheClient() {
    var result = replacement();
    var caller = result.added().getSupervisorConsultant();
    result.added().getSession().setConsultant(consultant("owner", "Owner"));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(caller);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.answerReturn(77L, 30L, caller, "take_back"))
        .thenReturn(java.util.Optional.of(result));

    var response =
        controller.answerReturn(
            77L, 30L, new SessionSupervisorController.ReturnAnswer("take_back"));

    assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    verify(eventNotificationService)
        .createSupervisorReplacedNotification(any(), eq("owner"), eq("Mona S."), eq("Blinky F."));
    verify(eventNotificationService, never())
        .createSupervisorReplacedNotification(any(), eq("u-9"), any(), any());
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorRemoved(
            any(),
            eq(result.replaced().getSupervisorConsultant()),
            eq(77L),
            eq(null),
            eq("token"),
            eq(false));
  }

  @Test
  void replaceSupervisor_Should_returnTheNewSupervisor_andNotifyTheAdviceSeekerOnce() {
    var current = consultant("current-1", "Current");
    var replacement = replacement();
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.replaceSupervisor(
            77L, 30L, "sup-new", current, null, "Elternzeit", false))
        .thenReturn(replacement);

    var response = controller.replaceSupervisor(77L, 30L, replaceRequest(null));

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(31L, response.getBody().getId());
    assertEquals("sup-new", response.getBody().getSupervisorConsultantId());
    // Display names only towards the advice seeker (ADR-002 §2).
    verify(eventNotificationService)
        .createSupervisorReplacedNotification(any(), eq("u-9"), eq("Mona S."), eq("Blinky F."));
    verify(eventNotificationService, never())
        .createSupervisorRemovedNotification(any(), any(), any());
    verify(eventNotificationService, never())
        .createSupervisorAddedNotification(any(), any(), any());
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorRemoved(any(), any(), eq(77L), any(), eq("token"), eq(false));
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorAdded(any(), any(), eq(77L), any(), eq("token"), eq(true));
    verify(eventNotificationService).createSupervisorAssignedNotification(any(), eq("sup-new"));
  }

  @Test
  void replaceSupervisor_Should_tellTheAdviceSeekerNothing_whenTheCounsellorUnticksIt() {
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.replaceSupervisor(
            77L, 30L, "sup-new", current, null, "Elternzeit", false))
        .thenReturn(replacement());

    controller.replaceSupervisor(77L, 30L, replaceRequest(false));

    verify(eventNotificationService, never())
        .createSupervisorReplacedNotification(any(), any(), any(), any());
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorAdded(any(), any(), eq(77L), any(), eq("token"), eq(false));
    verify(supervisorAddedEmailNotificationService)
        .notifySupervisorRemoved(any(), any(), eq(77L), any(), eq("token"), eq(false));
    // The new supervisor is still told.
    verify(eventNotificationService).createSupervisorAssignedNotification(any(), eq("sup-new"));
  }

  @Test
  void replaceSupervisor_Should_beForbidden_withoutAValidatedConsultant() {
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(null);

    var response = controller.replaceSupervisor(77L, 30L, replaceRequest(true));

    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    verify(sessionSupervisorFacade, never())
        .replaceSupervisor(
            any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
  }

  // ADR-002 §2 / #1201: both supervisor entries are addressed to the advice seeker
  // (session.getUser()), so neither may name the colleague who joined or left their case.

  @Test
  void addSupervisor_Should_NotFallBackToTheRealName_When_TheSupervisorHasNoPseudonym() {
    var request = new SessionSupervisorController.AddSupervisorRequestDTO();
    request.setSupervisorConsultantId("sup-1");
    var current = consultant("current-1", "Current");
    var created = supervisorWithoutPseudonym(17L, user("u-1"));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.addSupervisor(57L, "sup-1", current, null, null))
        .thenReturn(created);

    controller.addSupervisor(57L, request);

    // ORISO-Frontend#2934 (Frank, 11 Dec): no login either. Without a public display name the
    // entry carries no name; the stored text falls back to "A supervisor".
    verify(eventNotificationService).createSupervisorAddedNotification(any(), eq("u-1"), isNull());
  }

  @Test
  void removeSupervisor_Should_NotFallBackToTheRealName_When_TheSupervisorHasNoPseudonym() {
    var current = consultant("current-1", "Current");
    var existing = supervisorWithoutPseudonym(21L, user("u-2"));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.getSupervisors(92L)).thenReturn(List.of(existing));
    when(sessionService.getSession(92L)).thenReturn(Optional.of(existing.getSession()));

    controller.removeSupervisor(92L, 21L);

    verify(eventNotificationService)
        .createSupervisorRemovedNotification(any(), eq("u-2"), isNull());
  }

  @Test
  void replaceSupervisor_Should_NameNoLoginToTheAdviceSeeker_When_TheSupervisorsHaveNoPseudonym() {
    var current = consultant("current-1", "Current");
    var replacement = replacement();
    replacement.replaced().getSupervisorConsultant().setDisplayName(null);
    replacement.replaced().getSupervisorConsultant().setUsername("mona.simpson_at_trail.ist");
    replacement.replaced().getSupervisorConsultant().setInternalDisplayName("Team-intern M.");
    replacement.added().getSupervisorConsultant().setDisplayName(null);
    replacement.added().getSupervisorConsultant().setUsername("beraterin1");
    replacement.added().getSupervisorConsultant().setInternalDisplayName("Team-intern B.");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.replaceSupervisor(
            77L, 30L, "sup-new", current, null, "Elternzeit", false))
        .thenReturn(replacement);

    controller.replaceSupervisor(77L, 30L, replaceRequest(null));

    verify(eventNotificationService)
        .createSupervisorReplacedNotification(any(), eq("u-9"), isNull(), isNull());
  }

  /** A supervisor with a real name and no stored pseudonym — the fallback case that leaked. */
  private SessionSupervisor supervisorWithoutPseudonym(Long id, User sessionOwner) {
    var supervisor = supervisor(id, "sup-1", "added-by", null, "unused", sessionOwner);
    supervisor.getSupervisorConsultant().setDisplayName(null);
    // Colleagues may know them by an internal name; the advice seeker must not see it either.
    supervisor.getSupervisorConsultant().setInternalDisplayName("Team-intern S.");
    supervisor.getSupervisorConsultant().setUsername("beraterin1");
    return supervisor;
  }

  @Test
  void removeSupervisor_nonExistingSupervisor_returnsNoContentWithoutEmail() {
    // Business reason: removing an already-absent supervisor should be idempotent and not send
    // ghost emails.
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(sessionSupervisorFacade.getSupervisors(91L)).thenReturn(List.of());
    when(sessionService.getSession(91L)).thenReturn(Optional.empty());

    var response = controller.removeSupervisor(91L, 999L);

    assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    verify(sessionSupervisorFacade).removeSupervisor(91L, 999L, current);
    verify(supervisorAddedEmailNotificationService, never())
        .notifySupervisorRemoved(any(), any(), any(), any(), any());
  }

  @Test
  void getSupervisors_happyPath_mapsAllFields() {
    // Business reason: supervisor list response must preserve all DTO fields for frontend
    // rendering.
    var first = supervisor(30L, "sup-3", "added-by-3", "Display Three", "Full Three", user("u-3"));
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(sessionSupervisorFacade.getSupervisors(77L, current)).thenReturn(List.of(first));

    var response = controller.getSupervisors(77L);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(1, response.getBody().size());
    var dto = response.getBody().get(0);
    assertEquals(30L, dto.getId());
    assertEquals(77L, dto.getSessionId());
    assertEquals("sup-3", dto.getSupervisorConsultantId());
    assertEquals("Display Three", dto.getSupervisorUsername());
    assertEquals("rc-sup-3", dto.getSupervisorMatrixUserId());
    assertEquals("added-by-3", dto.getAddedByConsultantId());
    assertEquals("room-77", dto.getMatrixRoomId());
    assertEquals("note-30", dto.getNotes());
  }

  /** ORISO-Frontend#2974: the account that added them is deleted, and the case has no owner. */
  @Test
  void getSupervisors_addedByADeletedAccount_leavesAddedByNull() {
    var first = supervisor(33L, "sup-6", "added-by-6", "Display Six", "Full Six", user("u-6"));
    first.setAddedByConsultant(null);
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(sessionSupervisorFacade.getSupervisors(81L, current)).thenReturn(List.of(first));

    var response = controller.getSupervisors(81L);

    assertNull(response.getBody().get(0).getAddedByConsultantId());
    assertEquals("sup-6", response.getBody().get(0).getSupervisorConsultantId());
  }

  @Test
  void getSupervisors_supervisorWithoutMatrixAccount_leavesMatrixUserIdNull() {
    var first = supervisor(31L, "sup-4", "added-by-4", "Display Four", "Full Four", user("u-4"));
    first.getSupervisorConsultant().setMatrixUserId(null);
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(sessionSupervisorFacade.getSupervisors(79L, current)).thenReturn(List.of(first));

    var response = controller.getSupervisors(79L);

    assertNull(response.getBody().get(0).getSupervisorMatrixUserId());
  }

  @Test
  void getSupervisors_blankMatrixAccount_leavesMatrixUserIdNull() {
    var first = supervisor(32L, "sup-5", "added-by-5", "Display Five", "Full Five", user("u-5"));
    first.getSupervisorConsultant().setMatrixUserId("  ");
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(sessionSupervisorFacade.getSupervisors(80L, current)).thenReturn(List.of(first));

    var response = controller.getSupervisors(80L);

    assertNull(response.getBody().get(0).getSupervisorMatrixUserId());
  }

  @Test
  void getSupervisors_emptyList_returnsEmptyArrayNotNull() {
    // Business reason: frontend expects stable empty arrays instead of null for list endpoints.
    var current = consultant("current-1", "Current");
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(current);
    when(sessionSupervisorFacade.getSupervisors(78L, current)).thenReturn(List.of());

    var response = controller.getSupervisors(78L);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(0, response.getBody().size());
  }

  @Test
  void getSupervisors_returnsForbidden_whenConsultantCannotBeResolved() {
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(null);

    var response = controller.getSupervisors(81L);

    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    verify(sessionSupervisorFacade, never()).getSupervisors(any(), any());
  }

  @Test
  void setSupervisionOptedOut_delegates_when_callerOwnsSession() {
    // Business reason: only the session's own ratsuchende may toggle their supervision opt-out.
    var owner = user("owner-1");
    var session = sessionOwnedBy(70L, owner);
    var request = new SessionSupervisorController.SupervisionOptOutDTO();
    request.setOptedOut(true);
    when(userAccountService.retrieveValidatedUser()).thenReturn(owner);
    when(sessionService.getSession(70L)).thenReturn(Optional.of(session));

    var response = controller.setSupervisionOptedOut(70L, request);

    assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    verify(sessionSupervisorFacade).setSupervisionOptedOut(70L, true);
  }

  @Test
  void setSupervisionOptedOut_returnsForbidden_when_callerIsNotSessionOwner() {
    var caller = user("intruder-1");
    var session = sessionOwnedBy(71L, user("owner-1"));
    var request = new SessionSupervisorController.SupervisionOptOutDTO();
    request.setOptedOut(true);
    when(userAccountService.retrieveValidatedUser()).thenReturn(caller);
    when(sessionService.getSession(71L)).thenReturn(Optional.of(session));

    var response = controller.setSupervisionOptedOut(71L, request);

    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    verify(sessionSupervisorFacade, never())
        .setSupervisionOptedOut(any(), org.mockito.ArgumentMatchers.anyBoolean());
  }

  @Test
  void controllerMethods_doNotDeclarePreAuthorizeAnnotation() throws Exception {
    // Business reason: test explicitly documents current security annotation state for future
    // hardening.
    Method add =
        SessionSupervisorController.class.getMethod(
            "addSupervisor", Long.class, SessionSupervisorController.AddSupervisorRequestDTO.class);
    Method remove =
        SessionSupervisorController.class.getMethod("removeSupervisor", Long.class, Long.class);
    assertNull(add.getAnnotation(PreAuthorize.class));
    assertNull(remove.getAnnotation(PreAuthorize.class));
  }

  private SessionSupervisor supervisor(
      Long id,
      String supervisorId,
      String addedById,
      String displayName,
      String fullName,
      User user) {
    var session =
        Session.builder()
            .id(77L)
            .user(user)
            .consultingTypeId(1)
            .registrationType(Session.RegistrationType.REGISTERED)
            .postcode("12345")
            .status(Session.SessionStatus.IN_PROGRESS)
            .teamSession(false)
            .matrixRoomId("room-77")
            .build();
    var supervisor = consultant(supervisorId, displayName != null ? displayName : fullName);
    supervisor.setDisplayName(displayName);
    // Unmistakably different from every pseudonym in this class, so an assertion that the real
    // name is absent cannot pass by accident on a shared word.
    supervisor.setFirstName("Angela");
    supervisor.setLastName("Musterfrau");
    var addedBy = consultant(addedById, "Adder");
    return SessionSupervisor.builder()
        .id(id)
        .session(session)
        .supervisorConsultant(supervisor)
        .addedByConsultant(addedBy)
        .addedDate(LocalDateTime.now())
        .isActive(true)
        .matrixRoomId("room-77")
        .notes("note-" + id)
        .build();
  }

  private Session sessionOwnedBy(Long id, User owner) {
    return Session.builder()
        .id(id)
        .user(owner)
        .consultingTypeId(1)
        .registrationType(Session.RegistrationType.REGISTERED)
        .postcode("12345")
        .status(Session.SessionStatus.IN_PROGRESS)
        .teamSession(false)
        .build();
  }

  private Consultant consultant(String id, String username) {
    return Consultant.builder()
        .id(id)
        .matrixUserId("rc-" + id)
        .username(username)
        .firstName("First")
        .lastName("Last")
        .email(id + "@example.org")
        .build();
  }

  private User user(String userId) {
    return User.builder()
        .userId(userId)
        .username("user-" + userId)
        .email(userId + "@example.org")
        .languageFormal(false)
        .build();
  }
}
