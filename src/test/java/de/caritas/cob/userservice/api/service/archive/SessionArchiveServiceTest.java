package de.caritas.cob.userservice.api.service.archive;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.AccountManager;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class SessionArchiveServiceTest {

  @InjectMocks SessionArchiveService sessionArchiveService;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock SessionRepository sessionRepository;

  @Mock
  @SuppressWarnings("unused")
  AuthenticatedUser authenticatedUser;

  @Mock SessionArchiveValidator sessionArchiveValidator;

  @Mock
  @SuppressWarnings("unused")
  ConsultantAgencyService consultantAgencyService;

  @Mock
  @SuppressWarnings("unused")
  AccountManager accountManager;

  @Mock
  de.caritas.cob.userservice.api.service.furthercounselling.TopicDuplicateService
      topicDuplicateService;

  @Mock
  de.caritas.cob.userservice.api.conversation.facade.FinishAnonymousConversationFacade
      finishAnonymousConversationFacade;

  @Mock
  de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService liveChatAccountClaims;

  @Mock de.caritas.cob.userservice.api.port.out.UserRepository userRepository;

  @Mock
  @SuppressWarnings("unused")
  org.springframework.transaction.PlatformTransactionManager transactionManager;

  /** The advice seeker's locked row: as stored, no account deletion; a test that cares stubs it. */
  @org.junit.jupiter.api.BeforeEach
  void lockedAdviceSeekerRowsExist() {
    Mockito.lenient()
        .when(userRepository.lockFresh(Mockito.anyString()))
        .thenAnswer(
            invocation -> {
              var seeker = new User();
              seeker.setUserId(invocation.getArgument(0));
              return Optional.of(seeker);
            });
  }

  @Test
  public void archiveSession_Should_ThrowNotFoundException_WhenSessionIsNotFound() {
    assertThrows(
        NotFoundException.class,
        () -> {
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.empty());

          sessionArchiveService.archiveSession(SESSION_ID);
        });
  }

  @Test
  public void
      archiveSession_Should_ThrowConflictException_WhenSessionShouldBeArchivedAndIsNotInProgress() {
    assertThrows(
        ConflictException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(session.isAdvised(any())).thenReturn(true);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
          doThrow(new ConflictException("Conflict"))
              .when(sessionArchiveValidator)
              .isValidForArchiving(session);

          sessionArchiveService.archiveSession(SESSION_ID);
          verify(session, times(0)).setStatus(SessionStatus.IN_ARCHIVE);
        });
  }

  @Test
  public void
      archiveSession_Should_ThrowForbiddenException_WhenConsultantHasaNoAuthorizationForTheSession() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

          sessionArchiveService.archiveSession(SESSION_ID);

          verify(session, times(0)).setStatus(SessionStatus.IN_ARCHIVE);
        });
  }

  @Test
  public void archiveAndDearchive_Should_AskToStopTheChat_ForTheSessionOfAMembersOnlyChat() {
    Session session = Mockito.mock(Session.class);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);

    for (Runnable change :
        java.util.List.<Runnable>of(
            () -> sessionArchiveService.archiveSession(SESSION_ID),
            () -> sessionArchiveService.dearchiveSession(SESSION_ID))) {
      var refused =
          assertThrows(
              de.caritas.cob.userservice.api.exception.httpresponses
                  .CustomValidationHttpStatusException.class,
              change::run);
      org.junit.jupiter.api.Assertions.assertEquals(
          org.springframework.http.HttpStatus.CONFLICT, refused.getHttpStatus());
      org.junit.jupiter.api.Assertions.assertEquals(
          "MEMBERS_ONLY_CHAT_STOP_REQUIRED", refused.getCustomHttpHeaders().getFirst("X-Reason"));
    }
    verify(session, times(0)).setStatus(any());
    verify(sessionRepository, times(0)).save(any());
  }

  @Test
  public void archiveSession_Should_RefuseANonParticipantOfAMembersOnlyChatWith403() {
    Session session = Mockito.mock(Session.class);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(membersOnlyChatAccess.excludes(
            any(Session.class), org.mockito.ArgumentMatchers.<String>any()))
        .thenReturn(true);

    assertThrows(ForbiddenException.class, () -> sessionArchiveService.archiveSession(SESSION_ID));
  }

  @Test
  public void archiveSession_Should_ChangeStatusOfSession_WhenConsultantHasPermission() {

    Session session = Mockito.mock(Session.class);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.archiveSession(SESSION_ID);

    verify(session, times(1)).setStatus(SessionStatus.IN_ARCHIVE);
  }

  @Test
  public void
      archiveSession_Should_ThrowForbiddenException_WhenUserHasNoAuthorizationForTheSession() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

          sessionArchiveService.archiveSession(SESSION_ID);

          verify(session, times(0)).setStatus(SessionStatus.IN_ARCHIVE);
        });
  }

  @Test
  public void archiveSession_Should_ChangeStatusOfSession_WhenUserHasPermission() {

    Session session = Mockito.mock(Session.class);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.archiveSession(SESSION_ID);

    verify(session, times(1)).setStatus(SessionStatus.IN_ARCHIVE);
  }

  @Test
  public void archiveSession_Should_AcceptALiveChatTheGuestAlreadyEnded_WithoutAnyChange() {
    // The guest ended or deleted the chat first; it is in the archive by itself. A counsellor's
    // page that still shows it running must not get an error for archiving it.
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.DONE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.archiveSession(SESSION_ID);

    verify(session, times(0)).setStatus(any());
    verify(sessionRepository, times(0)).save(any());
    verifyNoInteractions(sessionArchiveValidator);
  }

  /**
   * Codex on #1879: a legacy guest (REGISTERED with the live-chat postcode, no stamped modality) is
   * a running Live Chat. Ending it saves the session, whose default stamp would call it
   * counselling; archiving stamps it as a Live Chat first, so it stays one in the archive and when
   * restored.
   */
  @Test
  public void archiveSession_Should_NotEndARegisteredAskerWithTheGuestPostcode() {
    // Review on #1879: invite-link askers are registered accounts stored with postcode 00000.
    // Ending would disable their login, so without a Live Chat modality they are archived the
    // ordinary way and nothing is ended.
    Session session = new Session();
    session.setId(SESSION_ID);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");
    session.setConversationType(null);
    Session spied = Mockito.spy(session);
    when(spied.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(spied));

    sessionArchiveService.archiveSession(SESSION_ID);

    verifyNoInteractions(finishAnonymousConversationFacade);
    verify(spied).setStatus(SessionStatus.IN_ARCHIVE);
    assertThat(spied.getConversationType()).isNull();
  }

  @Test
  public void dearchiveSession_Should_ReopenARegisteredAskerWithTheGuestPostcode() {
    // The same row comes back the ordinary way (IN_PROGRESS), not as an ended Live Chat.
    Session session = new Session();
    session.setId(SESSION_ID);
    session.setStatus(SessionStatus.IN_ARCHIVE);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");
    Session spied = Mockito.spy(session);
    when(spied.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(spied));

    sessionArchiveService.dearchiveSession(SESSION_ID);

    verifyNoInteractions(liveChatAccountClaims);
    verify(spied).setStatus(SessionStatus.IN_PROGRESS);
  }

  @Test
  public void archiveSession_Should_EndARunningLiveChatForTheGuestAndMoveItToTheArchive() {
    // Product decision Dec 2026: archiving a running live chat ends it for the guest as well.
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_PROGRESS);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.getId()).thenReturn(SESSION_ID);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.archiveSession(SESSION_ID);

    var order = Mockito.inOrder(finishAnonymousConversationFacade, session, sessionRepository);
    order.verify(finishAnonymousConversationFacade).finishBeforeArchive(session);
    order.verify(session).setStatus(SessionStatus.IN_ARCHIVE);
    order.verify(sessionRepository).save(session);
    verifyNoInteractions(sessionArchiveValidator);
  }

  @Test
  public void archiveSession_Should_NotArchiveARunningLiveChatThatChangedHandsWhileItEnded() {
    // A handover committed between the first check and the reload: the stored row belongs to
    // another counsellor now, and the caller must not archive it.
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_PROGRESS);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.getId()).thenReturn(SESSION_ID);
    when(session.isAdvised(any())).thenReturn(true);
    Session handedOver = Mockito.mock(Session.class);
    when(sessionRepository.findById(SESSION_ID))
        .thenReturn(Optional.of(session))
        .thenReturn(Optional.of(session))
        .thenReturn(Optional.of(handedOver));

    assertThrows(ForbiddenException.class, () -> sessionArchiveService.archiveSession(SESSION_ID));

    verify(handedOver, times(0)).setStatus(any());
    verify(sessionRepository, times(0)).save(any());
  }

  @Test
  public void archiveSession_Should_NotEndTheLiveChatOfSomebodyElse() {
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_PROGRESS);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    assertThrows(ForbiddenException.class, () -> sessionArchiveService.archiveSession(SESSION_ID));

    verifyNoInteractions(finishAnonymousConversationFacade);
    verify(session, times(0)).setStatus(any());
  }

  @Test
  public void archiveSession_Should_NotEndAnythingForAnOrdinaryConversation() {
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_PROGRESS);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.archiveSession(SESSION_ID);

    verifyNoInteractions(finishAnonymousConversationFacade);
    verify(session).setStatus(SessionStatus.IN_ARCHIVE);
  }

  @Test
  public void dearchiveSession_Should_BringALiveChatBackAsEnded() {
    // Product decision Dec 2026: the guest is gone; back to "running" would stop the clean-up.
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_ARCHIVE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.isAdvised(any())).thenReturn(true);
    User guest = new User();
    guest.setUserId("guest");
    when(session.getUser()).thenReturn(guest);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.dearchiveSession(SESSION_ID);

    verify(liveChatAccountClaims)
        .restoreArchivedLiveChat(Mockito.eq(SESSION_ID), Mockito.eq("guest"), any());
    verify(session, times(0)).setStatus(SessionStatus.IN_PROGRESS);
    verifyNoInteractions(sessionArchiveValidator);
  }

  /**
   * CodeRabbit on #1879: a handover can commit between the first check and the restore. The restore
   * checks the caller again against the row it locked, so the former counsellor is refused.
   */
  @Test
  public void dearchiveSession_Should_CheckTheCallerAgainstTheLockedRow_When_RestoringALiveChat() {
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_ARCHIVE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.isAdvised(any())).thenReturn(true);
    User guest = new User();
    guest.setUserId("guest");
    when(session.getUser()).thenReturn(guest);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    Session handedOver = Mockito.mock(Session.class);
    when(handedOver.getId()).thenReturn(SESSION_ID);
    @SuppressWarnings("unchecked")
    org.mockito.ArgumentCaptor<java.util.function.Consumer<Session>> recheck =
        org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);

    sessionArchiveService.dearchiveSession(SESSION_ID);

    verify(liveChatAccountClaims)
        .restoreArchivedLiveChat(Mockito.eq(SESSION_ID), Mockito.eq("guest"), recheck.capture());
    assertThrows(ForbiddenException.class, () -> recheck.getValue().accept(handedOver));
  }

  @Test
  public void dearchiveSession_Should_LeaveAnEndedLiveChatAsItIs() {
    // An ended Live Chat shows in the archive by itself; restoring it has nothing to do (no 409).
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.DONE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.dearchiveSession(SESSION_ID);

    verify(session, times(0)).setStatus(any());
    verifyNoInteractions(sessionArchiveValidator, liveChatAccountClaims);
  }

  @Test
  public void dearchiveSession_Should_RefuseTheTechnicalSessionOfAMembersOnlyChat() {
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_ARCHIVE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException
            .class,
        () -> sessionArchiveService.dearchiveSession(SESSION_ID));

    verifyNoInteractions(liveChatAccountClaims);
  }

  @Test
  public void dearchiveSession_Should_RefuseALiveChatOfSomebodyElse() {
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.IN_ARCHIVE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    assertThrows(
        ForbiddenException.class, () -> sessionArchiveService.dearchiveSession(SESSION_ID));

    verify(session, times(0)).setStatus(any());
  }

  @Test
  public void archiveSession_Should_StillRefuseAnEndedLiveChatOfSomebodyElse() {
    Session session = Mockito.mock(Session.class);
    when(session.getStatus()).thenReturn(SessionStatus.DONE);
    when(session.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    assertThrows(ForbiddenException.class, () -> sessionArchiveService.archiveSession(SESSION_ID));
  }

  @Test
  public void archiveSession_Should_ReachTheAcceptedLiveChatOfAnotherTenant() {
    // #774: the chat keeps the guest's tenant; the counsellor's tenant does not find it.
    Session session = Mockito.mock(Session.class);
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");
    when(session.getRegistrationType()).thenReturn(Session.RegistrationType.ANONYMOUS);
    when(session.isAdvisedBy("counsellor-id")).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(session));

    sessionArchiveService.archiveSession(SESSION_ID);

    verify(session).setStatus(SessionStatus.IN_ARCHIVE);
    verify(sessionRepository).save(session);
  }

  @Test
  public void archiveSession_Should_NotReachARegisteredSessionOfAnotherTenant() {
    Session session = Mockito.mock(Session.class);
    when(session.getRegistrationType()).thenReturn(Session.RegistrationType.REGISTERED);
    when(sessionRepository.findById(SESSION_ID))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(session));

    assertThrows(NotFoundException.class, () -> sessionArchiveService.archiveSession(SESSION_ID));

    verify(session, times(0)).setStatus(any());
  }

  @Test
  public void archiveSession_Should_NotReachTheLiveChatOfAnotherCounsellorInAnotherTenant() {
    Session session = Mockito.mock(Session.class);
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");
    when(session.getRegistrationType()).thenReturn(Session.RegistrationType.ANONYMOUS);
    when(session.isAdvisedBy("counsellor-id")).thenReturn(false);
    when(sessionRepository.findById(SESSION_ID))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(session));

    assertThrows(NotFoundException.class, () -> sessionArchiveService.archiveSession(SESSION_ID));

    verify(session, times(0)).setStatus(any());
  }

  @Test
  public void dearchiveSession_Should_ThrowNotFoundException_WhenSessionIsNotFound() {
    assertThrows(
        NotFoundException.class,
        () -> {
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.empty());
          sessionArchiveService.dearchiveSession(SESSION_ID);
        });
  }

  @Test
  public void
      dearchiveSession_Should_ThrowConflictException_WhenSessionShouldBeReactivatedAndIsAlreadyInProgress() {
    assertThrows(
        ConflictException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(session.isAdvised(any())).thenReturn(true);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
          doThrow(new ConflictException("Conflict"))
              .when(sessionArchiveValidator)
              .isValidForDearchiving(session);

          sessionArchiveService.dearchiveSession(SESSION_ID);

          verify(session, times(0)).setStatus(SessionStatus.IN_PROGRESS);
        });
  }

  @Test
  public void
      dearchiveSession_Should_ThrowForbiddenException_WhenConsultantHasNoAuthorizationForTheSession() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

          sessionArchiveService.dearchiveSession(SESSION_ID);

          verify(session, times(0)).setStatus(SessionStatus.IN_PROGRESS);
        });
  }

  @Test
  public void
      dearchiveSession_Should_ThrowForbiddenException_WhenSessionIsNotTeamSessionAndConsultantNotAssigned() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

          sessionArchiveService.dearchiveSession(SESSION_ID);

          verify(session, times(1)).setStatus(SessionStatus.IN_ARCHIVE);
        });
  }

  @Test
  public void dearchiveSession_Should_ThrowForbiddenException_WhenNoConsultantOrUserRole() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

          sessionArchiveService.dearchiveSession(SESSION_ID);

          verify(session, times(0)).setStatus(SessionStatus.IN_PROGRESS);
        });
  }

  @Test
  public void dearchiveSession_Should_ChangeStatusOfSession_WhenConsultantHasPermission() {
    Session session = Mockito.mock(Session.class);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.dearchiveSession(SESSION_ID);

    verify(session, times(1)).setStatus(SessionStatus.IN_PROGRESS);
  }

  @Test
  public void
      dearchiveSession_Should_ThrowForbiddenException_WhenUserHasNoAuthorizationForTheSession() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Session session = Mockito.mock(Session.class);
          when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

          sessionArchiveService.dearchiveSession(SESSION_ID);

          verify(session, times(1)).setStatus(SessionStatus.IN_ARCHIVE);
        });
  }

  @Test
  public void dearchiveSession_Should_ChangeStatusOfSession_WhenUserHasPermission() {

    Session session = Mockito.mock(Session.class);
    when(session.isAdvised(any())).thenReturn(true);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));

    sessionArchiveService.dearchiveSession(SESSION_ID);

    verify(session, times(1)).setStatus(SessionStatus.IN_PROGRESS);
  }

  // FE#1876 S6: ending a same-topic duplicate

  private Session acceptedSession(long id, String askerId) {
    var asker = new User();
    asker.setUserId(askerId);
    var session = new Session();
    session.setId(id);
    session.setUser(asker);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setMainTopicId(3L);
    session.setPostcode("79098");
    return session;
  }

  @Test
  public void endTopicDuplicate_Should_ArchiveAndNoticeTheOlderRoom() {
    var newer = acceptedSession(SESSION_ID, "asker");
    var older = acceptedSession(1L, "asker");
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(newer));
    when(authenticatedUser.getUserId()).thenReturn("asker");
    when(topicDuplicateService.olderActiveSameTopicSessions(newer))
        .thenReturn(java.util.List.of(older));

    sessionArchiveService.endTopicDuplicate(SESSION_ID);

    assertThat(newer.getStatus()).isEqualTo(SessionStatus.IN_ARCHIVE);
    verify(sessionRepository).save(newer);
    verify(topicDuplicateService).notifyDuplicateEnded(java.util.List.of(older), 3L);
  }

  @Test
  public void endTopicDuplicate_Should_BeForbidden_ForSomebodyElse() {
    var newer = acceptedSession(SESSION_ID, "asker");
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(newer));
    when(authenticatedUser.getUserId()).thenReturn("another-asker");

    assertThrows(
        ForbiddenException.class, () -> sessionArchiveService.endTopicDuplicate(SESSION_ID));
    verify(sessionRepository, times(0)).save(any());
  }

  @Test
  public void endTopicDuplicate_Should_Conflict_WhenThereIsNoOlderSameTopicSession() {
    var only = acceptedSession(SESSION_ID, "asker");
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(only));
    when(authenticatedUser.getUserId()).thenReturn("asker");
    when(topicDuplicateService.olderActiveSameTopicSessions(only)).thenReturn(java.util.List.of());

    assertThrows(
        ConflictException.class, () -> sessionArchiveService.endTopicDuplicate(SESSION_ID));
    verify(sessionRepository, times(0)).save(any());
  }

  @Test
  public void endTopicDuplicate_Should_Conflict_WhenTheSessionIsNotInProgress() {
    var archived = acceptedSession(SESSION_ID, "asker");
    archived.setStatus(SessionStatus.IN_ARCHIVE);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(archived));
    when(authenticatedUser.getUserId()).thenReturn("asker");

    assertThrows(
        ConflictException.class, () -> sessionArchiveService.endTopicDuplicate(SESSION_ID));
  }

  @Test
  public void archiveSession_Should_NoticeTheOlderRoom_WhenACounsellorArchivesTheNewerDuplicate() {
    var newer = acceptedSession(SESSION_ID, "asker");
    var older = acceptedSession(1L, "asker");
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(newer));
    when(authenticatedUser.getUserId()).thenReturn("counsellor");
    var counsellor = new de.caritas.cob.userservice.api.model.Consultant();
    counsellor.setId("counsellor");
    newer.setConsultant(counsellor);
    when(topicDuplicateService.olderActiveSameTopicSessions(newer))
        .thenReturn(java.util.List.of(older));

    sessionArchiveService.archiveSession(SESSION_ID);

    verify(topicDuplicateService).notifyDuplicateEnded(java.util.List.of(older), 3L);
  }

  @Test
  public void archiveSession_Should_SendNoDuplicateNotice_ForAnOrdinarySession() {
    var only = acceptedSession(SESSION_ID, "asker");
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(only));
    when(authenticatedUser.getUserId()).thenReturn("asker");
    when(topicDuplicateService.olderActiveSameTopicSessions(only)).thenReturn(java.util.List.of());

    sessionArchiveService.archiveSession(SESSION_ID);

    verify(topicDuplicateService, times(0)).notifyDuplicateEnded(any(), anyLong());
  }

  @Test
  public void archiveSession_Should_SkipTheTopicLookup_WhenTheSessionHasNoTopic() {
    var only = acceptedSession(SESSION_ID, "asker");
    only.setMainTopicId(null);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(only));
    when(authenticatedUser.getUserId()).thenReturn("asker");

    sessionArchiveService.archiveSession(SESSION_ID);

    verifyNoInteractions(topicDuplicateService);
  }

  // ---- ORISO-Frontend#2974, ADR-049 D3: who may take a conversation back out of the archive ----

  @Mock PendingSessionDeletionService pendingSessionDeletionService;

  private Session archivedSession(boolean deletionPending, boolean accountDeleted) {
    var user = new de.caritas.cob.userservice.api.model.User();
    user.setUserId("asker");
    if (accountDeleted) {
      user.setDeleteDate(java.time.LocalDateTime.now());
    }
    var counsellor = new de.caritas.cob.userservice.api.model.Consultant();
    counsellor.setId("counsellor-id");
    var session = new Session();
    session.setId(41L);
    session.setUser(user);
    session.setConsultant(counsellor);
    session.setStatus(Session.SessionStatus.IN_ARCHIVE);
    if (deletionPending) {
      session.setDeletionDueAt(java.time.LocalDateTime.now().plusDays(1));
      session.setDeletionRequestedBy(
          de.caritas.cob.userservice.api.model.SessionDeletionRequester.ADVICE_SEEKER);
      session.setStatusBeforeDeletion(Session.SessionStatus.IN_PROGRESS);
    }
    org.mockito.Mockito.lenient()
        .when(sessionRepository.findById(41L))
        .thenReturn(java.util.Optional.of(session));
    org.mockito.Mockito.lenient()
        .when(userRepository.lockFresh("asker"))
        .thenReturn(java.util.Optional.of(user));
    return session;
  }

  /** An account deletion that committed after the chat was read, seen only on the locked row. */
  private void accountDeletedSinceTheFirstRead() {
    var lockedSeeker = new User();
    lockedSeeker.setUserId("asker");
    lockedSeeker.setDeleteDate(java.time.LocalDateTime.now());
    when(userRepository.lockFresh("asker")).thenReturn(Optional.of(lockedSeeker));
  }

  /** Review on #1936: the restore re-reads the account deletion on the advice seeker's lock. */
  @Test
  public void dearchiveSession_Should_RefuseTheRestore_When_TheLockedRowShowsAnAccountDeletion() {
    var session = archivedSession(false, false);
    accountDeletedSinceTheFirstRead();
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");

    var thrown =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionArchiveService.dearchiveSession(41L));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(HttpStatusExceptionReason.ACCOUNT_DELETED.name());
    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessionRepository, never()).save(any());
  }

  /**
   * Review on #1936: a renewed link does not reopen a chat whose account deletion just committed.
   */
  @Test
  public void reopenBySystem_Should_LeaveTheChatInTheArchive_When_TheLockedRowShowsADeletion() {
    var session = archivedSession(false, false);
    accountDeletedSinceTheFirstRead();

    sessionArchiveService.reopenBySystem(session);

    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessionRepository, never()).save(any());
  }

  /** ORISO-Frontend#3066: the account of the advice seeker may be another Träger's. */
  @Test
  public void reopenBySystem_Should_FindTheAccountOfAnotherTenant() {
    var session = archivedSession(false, false);
    var seeker = session.getUser();
    when(userRepository.lockFresh("asker"))
        .thenAnswer(
            call ->
                de.caritas.cob.userservice.api.tenant.TenantContext.TECHNICAL_TENANT_ID.equals(
                        de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant())
                    ? Optional.of(seeker)
                    : Optional.empty());
    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(8L);
    try {
      sessionArchiveService.reopenBySystem(session);
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }

    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_PROGRESS);
  }

  /**
   * CodeRabbit on #1941: an advice seeker row that is gone since the first read counts as a deleted
   * account; the restore is refused and nothing is saved.
   */
  @Test
  public void dearchiveSession_Should_RefuseTheRestore_When_TheLockedAccountRowIsGone() {
    var session = archivedSession(false, false);
    when(userRepository.lockFresh("asker")).thenReturn(Optional.empty());
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");

    var thrown =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionArchiveService.dearchiveSession(41L));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(HttpStatusExceptionReason.ACCOUNT_DELETED.name());
    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessionRepository, never()).save(any());
  }

  /** CodeRabbit on #1941: a renewed link does not reopen a chat whose account row is gone. */
  @Test
  public void reopenBySystem_Should_LeaveTheChatInTheArchive_When_TheLockedAccountRowIsGone() {
    var session = archivedSession(false, false);
    when(userRepository.lockFresh("asker")).thenReturn(Optional.empty());

    sessionArchiveService.reopenBySystem(session);

    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessionRepository, never()).save(any());
  }

  @Test
  public void dearchiveSession_Should_UndoTheDeletion_When_TheAdviceSeekerWhoDeletedItAsks() {
    var session = archivedSession(true, false);
    when(authenticatedUser.getUserId()).thenReturn("asker");

    sessionArchiveService.dearchiveSession(41L);

    verify(pendingSessionDeletionService).undoByAdviceSeeker(session, "asker");
    verify(sessionRepository, never()).save(any());
  }

  @Test
  public void dearchiveSession_Should_RefuseTheCounsellor_When_TheAdviceSeekerDeletedTheChat() {
    archivedSession(true, false);
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");

    var thrown =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionArchiveService.dearchiveSession(41L));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(HttpStatusExceptionReason.SESSION_DELETION_PENDING.name());
    verify(pendingSessionDeletionService, never()).undoByAdviceSeeker(any(), any());
    verify(sessionRepository, never()).save(any());
  }

  @Test
  public void dearchiveSession_Should_RefuseEveryone_When_TheAdviceSeekersAccountIsDeleted() {
    archivedSession(false, true);
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");

    var thrown =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionArchiveService.dearchiveSession(41L));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(HttpStatusExceptionReason.ACCOUNT_DELETED.name());
    verify(sessionRepository, never()).save(any());
  }

  /** Account deletion wins over a pending chat deletion: the reason is the same for everyone. */
  @Test
  public void dearchiveSession_Should_SayAccountDeleted_When_TheChatIsAlsoPendingDeletion() {
    archivedSession(true, true);
    when(authenticatedUser.getUserId()).thenReturn("counsellor-id");

    var thrown =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionArchiveService.dearchiveSession(41L));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(HttpStatusExceptionReason.ACCOUNT_DELETED.name());
    verify(pendingSessionDeletionService, never()).undoByAdviceSeeker(any(), any());
    verify(sessionRepository, never()).save(any());
  }

  @Test
  public void dearchiveSession_Should_RefuseTheAdviceSeeker_When_TheirAccountIsDeleted() {
    archivedSession(true, true);
    when(authenticatedUser.getUserId()).thenReturn("asker");

    var thrown =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionArchiveService.dearchiveSession(41L));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(HttpStatusExceptionReason.ACCOUNT_DELETED.name());
    verify(pendingSessionDeletionService, never()).undoByAdviceSeeker(any(), any());
  }

  /** A renewed direct link must not bring back a chat the advice seeker deleted (ADR-049 D3). */
  @Test
  public void reopenBySystem_Should_LeaveAChatTheAdviceSeekerDeletedInTheArchive() {
    var session = archivedSession(true, false);

    sessionArchiveService.reopenBySystem(session);

    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessionRepository, never()).save(any());
  }

  /**
   * Renewing a direct link, or switching it on again, must not bring back a chat whose advice
   * seeker deleted their account; a person's restore is refused there with ACCOUNT_DELETED.
   */
  @Test
  public void reopenBySystem_Should_LeaveTheChatInTheArchive_When_TheAccountIsDeleted() {
    var session = archivedSession(false, true);

    sessionArchiveService.reopenBySystem(session);

    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessionRepository, never()).save(any());
  }

  @Test
  public void reopenBySystem_Should_ReopenAnArchivedChat_When_NothingIsDeleted() {
    var session = archivedSession(false, false);

    sessionArchiveService.reopenBySystem(session);

    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_PROGRESS);
    verify(sessionRepository).save(session);
  }
}
