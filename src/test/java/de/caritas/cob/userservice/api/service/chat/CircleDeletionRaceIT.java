package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.facade.AssignChatFacade;
import de.caritas.cob.userservice.api.facade.GroupInviteRegistration;
import de.caritas.cob.userservice.api.facade.JoinAndLeaveChatFacade;
import de.caritas.cob.userservice.api.facade.StartChatFacade;
import de.caritas.cob.userservice.api.facade.StopChatFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallBindingService;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentMailQueue;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ORISO-Frontend#2730: a request reads the circle, its owner's deletion commits, and only then does
 * the request get the owner lock. It must see the deletion and leave the circle as it is: everybody
 * keeps reading it in the archive. Runs the real services against the database; only Matrix is
 * replaced.
 */
@SpringBootTest
@ActiveProfiles("testing")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CircleDeletionRaceIT {

  @Autowired private GroupChatRoleService roleService;
  @Autowired private StopChatFacade stopChat;
  @Autowired private JoinAndLeaveChatFacade joinAndLeave;
  @Autowired private ChatRepository chats;
  @Autowired private ConsultantRepository consultants;
  @Autowired private GroupChatParticipantRepository participants;
  @Autowired private PlatformTransactionManager transactions;

  @Autowired private ChatService chatService;
  @Autowired private MatrixCallBindingService callBindings;
  @Autowired private MatrixCallBindingRepository bindings;
  @Autowired private StartChatFacade startChat;
  @Autowired private AssignChatFacade assignChat;
  @Autowired private GroupInviteRegistration inviteRegistration;
  @Autowired private UserRepository users;
  @Autowired private UserChatRepository userChats;
  @Autowired private ChatOccurrenceCommandService occurrences;
  @Autowired private ChatOccurrenceExceptionRepository occurrenceExceptions;

  @MockitoSpyBean private GroupChatMatrixCleanupService cleanup;
  @MockitoSpyBean private GroupAppointmentMailQueue appointmentMails;
  @MockitoBean private GroupCounsellingDpaPolicy dpaPolicy;
  @MockitoBean private GroupModeratorPowerService moderatorPower;
  @MockitoBean private GroupChatMembershipService membership;
  @MockitoBean private MatrixChatShutdownService shutdown;
  @MockitoBean private ChatPermissionVerifier chatPermissions;

  private Chat circle;
  private Consultant owner;
  private Consultant member;
  private boolean deletionCommitted;

  @BeforeEach
  void setUp() {
    var users =
        StreamSupport.stream(consultants.findAll().spliterator(), false)
            .filter(user -> user.getDeleteDate() == null)
            .filter(user -> user.getMatrixUserId() != null && !user.getMatrixUserId().isBlank())
            .limit(2)
            .toList();
    assertThat(users).hasSize(2);
    owner = users.get(0);
    member = users.get(1);
    when(membership.resolveMatrixRoomId(any(Chat.class))).thenReturn("!deletion-race:matrix.test");
  }

  @AfterEach
  void cleanUp() {
    if (circle != null) {
      participants.findBySeriesId(circle.getId()).forEach(participants::delete);
      chats
          .findById(circle.getId())
          .ifPresent(chat -> userChats.deleteAll(userChats.findByChat(chat)));
      chats.findById(circle.getId()).ifPresent(chats::delete);
    }
  }

  @ParameterizedTest(name = "{0}, repeatCount {1}")
  @CsvSource({
    "change, 1",
    "change, 3",
    "transfer, 1",
    "transfer, 3",
    "remove, 1",
    "remove, 3",
    "leave, 1",
    "leave, 3",
    "stop, 1",
    "stop, 3"
  })
  void aDeletionThatCommitsBeforeTheLockWins(String operation, int repeatCount) {
    circle = circle(repeatCount, 0);
    assertDeletionWins(operation);
  }

  /** The last date of a series ends like a single circle: the stop shuts its room down. */
  @ParameterizedTest
  @CsvSource({"leave", "stop"})
  void aDeletionAlsoWinsOnTheLastDateOfASeries(String operation) {
    circle = circle(3, 2);
    assertDeletionWins(operation);
  }

  /**
   * A circle that is not running can be edited, opened or have single dates changed. None of it may
   * bring a deleted circle back or announce its cancelled dates again.
   */
  @ParameterizedTest(name = "{0}, repeatCount {1}")
  @CsvSource({
    "edit, 1",
    "edit, 3",
    "start, 1",
    "start, 3",
    "skip, 1",
    "skip, 3",
    "override, 1",
    "override, 3",
    "assign, 1",
    "assign, 3",
    "register, 1",
    "register, 3"
  })
  void aDeletionWinsWhileTheCircleIsNotRunning(String operation, int repeatCount) {
    circle = circle(repeatCount, 0, false, LocalDateTime.now().withNano(0).plusDays(7));

    assertDeletionWins(operation);

    var kept = chats.findById(circle.getId()).orElseThrow();
    assertThat(kept.isActive()).isFalse();
    assertThat(kept.getTopic()).isEqualTo("Deletion race circle");
    assertThat(userChats.findByChat(kept)).isEmpty();
    assertThat(occurrenceExceptions.findBySeries_Id(circle.getId())).isEmpty();
    verifyNoInteractions(
        (GroupAppointmentMailQueue) AopTestUtils.getUltimateTargetObject(appointmentMails));
  }

  private void assertDeletionWins(String operation) {
    var roles = roles();
    deletionCommitsBeforeTheOwnerLock();

    assertThatThrownBy(() -> run(operation))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            refusal ->
                assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
                    .isEqualTo("GROUP_CHAT_DELETION_PENDING"));

    var kept = chats.findById(circle.getId()).orElseThrow();
    assertThat(kept.isDeletionPending()).isTrue();
    assertThat(kept.getChatOwner().getId()).isEqualTo(owner.getId());
    assertThat(roles()).isEqualTo(roles);
    verify(membership, never()).removeParticipantFromRoom(any(), anyString());
    verifyNoInteractions(shutdown);
  }

  private void run(String operation) {
    var id = circle.getId();
    switch (operation) {
      case "change" ->
          roleService.changeRole(id, owner.getId(), member.getId(), ParticipantRole.PARTICIPANT);
      case "transfer" -> roleService.transferPrimaryOwnership(id, owner.getId(), member.getId());
      case "remove" -> roleService.removeParticipant(id, owner.getId(), member.getId());
      case "leave" -> {
        var caller = new AuthenticatedUser();
        caller.setUserId(member.getId());
        caller.setUsername(member.getUsername());
        caller.setRoles(Set.of("consultant"));
        joinAndLeave.leaveChat(id, caller);
      }
      case "stop" ->
          stopChat.stopChat(chats.findByIdWithPermissionRelations(id).orElseThrow(), owner);
      case "edit" -> {
        var caller = new AuthenticatedUser();
        caller.setUserId(owner.getId());
        // No consultantIds: the roster reconciliation, which has its own check, does nothing.
        chatService.updateChat(
            id,
            ChatDTO.builder()
                .topic("Edited topic")
                .startDate(LocalDate.now().plusDays(8))
                .startTime(LocalTime.NOON)
                .duration(60)
                .repeatCount(circle.getRepeatCount())
                .build(),
            caller);
      }
      case "start" -> {
        var observed = chats.findByIdWithPermissionRelations(id).orElseThrow();
        commitDeletion();
        startChat.startChat(observed, owner);
      }
      case "assign" -> {
        var caller = new AuthenticatedUser();
        caller.setUserId(asker().getUserId());
        // The policy call is the last step before the person is added.
        doAnswer(
                invocation -> {
                  commitDeletion();
                  return null;
                })
            .when(dpaPolicy)
            .requireNewAdviceSeeker(any(), any());
        assignChat.assignChat(circle.getMatrixRoomId(), caller);
      }
      case "register" -> {
        // Registration resolves the circle long before the new account joins it.
        var observed = chats.findByIdWithPermissionRelations(id).orElseThrow();
        commitDeletion();
        inviteRegistration.join(observed, asker());
      }
      case "skip" -> occurrences.skip(id, owner.getId(), circle.occurrenceStart(0));
      case "override" ->
          occurrences.override(
              id,
              owner.getId(),
              circle.occurrenceStart(0),
              circle.occurrenceStart(0).plusHours(2),
              null,
              null,
              null);
      default -> throw new IllegalArgumentException(operation);
    }
  }

  /**
   * The deletion commits right before the request's first lock: the owner lock, or, in a path that
   * never takes it, the lock of the appointment mails.
   */
  private void deletionCommitsBeforeTheOwnerLock() {
    doAnswer(
            invocation -> {
              commitDeletion();
              return invocation.callRealMethod();
            })
        .when((GroupChatMatrixCleanupService) AopTestUtils.getUltimateTargetObject(cleanup))
        .lockOwner(any());
    doAnswer(
            invocation -> {
              commitDeletion();
              return invocation.callRealMethod();
            })
        .when((GroupAppointmentMailQueue) AopTestUtils.getUltimateTargetObject(appointmentMails))
        .seedOccurrence(any(), anyInt(), any(), any());
  }

  /** The call was looked up in Matrix while the owner deleted the circle: it is not bound. */
  @org.junit.jupiter.api.Test
  void noCallIsBoundToACircleDeletedMeanwhile() {
    circle = circle(1, 0);
    assertThat(callBindings.register(call("before"))).isTrue();

    commitDeletion();

    assertThat(callBindings.register(call("after"))).isFalse();
    var transaction = new TransactionTemplate(transactions);
    assertThat(
            transaction.<Boolean>execute(
                status -> callBindings.registerWhileSourceLocked(call("locked"))))
        .isFalse();
    assertThat(bindings.findRunningIds("!deletion-race:matrix.test")).hasSize(1);
    bindings.deleteAll(bindings.findAllById(bindings.findRunningIds("!deletion-race:matrix.test")));
  }

  private MatrixCallBinding call(String id) {
    return MatrixCallBinding.builder()
        .sourceRoomId("!deletion-race:matrix.test")
        .callId(id)
        .mediaRoomId("!media-" + id + ":matrix.test")
        .callerMatrixId(owner.getMatrixUserId())
        .chatId(circle.getId())
        .tenantId(1L)
        .invitedAt(1L)
        .inviteExpiresAt(2L)
        .invitedMatrixIds(Set.of())
        .build();
  }

  private User asker() {
    return StreamSupport.stream(users.findAll().spliterator(), false)
        .filter(user -> user.getDeleteDate() == null)
        .findFirst()
        .orElseThrow();
  }

  private void commitDeletion() {
    if (deletionCommitted) return;
    deletionCommitted = true;
    var deletion = new TransactionTemplate(transactions);
    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    deletion.executeWithoutResult(
        status -> chats.markDeletionPending(circle.getId(), LocalDateTime.now().plusDays(14)));
  }

  private Set<String> roles() {
    return participants.findBySeriesId(circle.getId()).stream()
        .map(participation -> participation.getConsultantId() + ":" + participation.getRole())
        .collect(Collectors.toSet());
  }

  private Chat circle(int repeatCount, int occurrence) {
    return circle(repeatCount, occurrence, true, LocalDateTime.now().withNano(0));
  }

  private Chat circle(int repeatCount, int occurrence, boolean active, LocalDateTime start) {
    var saved =
        chats.save(
            Chat.builder()
                .topic("Deletion race circle")
                .consultingTypeId(1)
                .initialStartDate(start)
                .startDate(start)
                .duration(60)
                .repetitive(repeatCount > 1)
                .repeatCount(repeatCount)
                .currentOccurrenceIndex(occurrence)
                .chatInterval(repeatCount > 1 ? Chat.ChatInterval.WEEKLY : null)
                .conversationType(ConversationType.SELF_HELP)
                .matrixRoomId("!deletion-race:matrix.test")
                .chatOwner(owner)
                .active(active)
                .createDate(start)
                .updateDate(start)
                .build());
    participants.save(participation(saved, owner, ParticipantRole.OWNER));
    participants.save(participation(saved, member, ParticipantRole.CO_MODERATOR));
    return saved;
  }

  private static GroupChatParticipant participation(
      Chat chat, Consultant consultant, ParticipantRole role) {
    return GroupChatParticipant.builder()
        .chatId(chat.getId())
        .seriesId(chat.getId())
        .consultantId(consultant.getId())
        .role(role)
        .build();
  }
}
