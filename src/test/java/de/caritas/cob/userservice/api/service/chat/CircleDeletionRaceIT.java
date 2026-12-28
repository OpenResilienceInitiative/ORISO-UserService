package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.facade.JoinAndLeaveChatFacade;
import de.caritas.cob.userservice.api.facade.StopChatFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import java.time.LocalDateTime;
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

  @MockitoSpyBean private GroupChatMatrixCleanupService cleanup;
  @MockitoBean private GroupModeratorPowerService moderatorPower;
  @MockitoBean private GroupChatMembershipService membership;
  @MockitoBean private MatrixChatShutdownService shutdown;
  @MockitoBean private ChatPermissionVerifier chatPermissions;

  private Chat circle;
  private Consultant owner;
  private Consultant member;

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
      default -> throw new IllegalArgumentException(operation);
    }
  }

  private void deletionCommitsBeforeTheOwnerLock() {
    var deletion = new TransactionTemplate(transactions);
    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    doAnswer(
            invocation -> {
              deletion.executeWithoutResult(
                  status ->
                      chats.markDeletionPending(circle.getId(), LocalDateTime.now().plusDays(14)));
              return invocation.callRealMethod();
            })
        .when((GroupChatMatrixCleanupService) AopTestUtils.getUltimateTargetObject(cleanup))
        .lockOwner(any());
  }

  private Set<String> roles() {
    return participants.findBySeriesId(circle.getId()).stream()
        .map(participation -> participation.getConsultantId() + ":" + participation.getRole())
        .collect(Collectors.toSet());
  }

  private Chat circle(int repeatCount, int occurrence) {
    var start = LocalDateTime.now().withNano(0);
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
                .active(true)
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
