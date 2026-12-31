package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver;
import de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseWithSelfLeave;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A members-only room starts with its creator as the only member at the owner's level (100) and
 * without the technical admin. Whoever leaves it as the last one at that level hands it on first.
 * The homeserver is a stateful double that refuses what Synapse refuses.
 */
class MembersOnlyRoomOwnershipTest {

  private static final String CREATOR = FakeSynapseHomeserver.mxid("creator");
  private static final String OWNER = FakeSynapseHomeserver.mxid("owner");
  private static final String MEMBER = FakeSynapseHomeserver.mxid("member");

  private final FakeSynapseHomeserver homeserver = new FakeSynapseHomeserver();
  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final GroupChatParticipantRepository participants =
      mock(GroupChatParticipantRepository.class);
  private final ChatRepository chats = mock(ChatRepository.class);
  private final List<GroupChatParticipant> roster = new ArrayList<>();
  private final Chat chat = mock(Chat.class);
  private final Consultant creator = consultant("creator", CREATOR);
  private final Consultant owner = consultant("owner", OWNER);
  private final Consultant member = consultant("member", MEMBER);

  private MembersOnlyRevocation revocation;
  private GroupChatRoleService roles;
  private String room;

  @BeforeEach
  void aPrivateRoomOfTheCreatorWithAColleague() {
    var gateway = new FakeSynapseWithSelfLeave(homeserver).gateway();
    var membership =
        new GroupChatMembershipService(
            gateway,
            consultants,
            mock(UserRepository.class),
            mock(MatrixIdentifierRedactor.class),
            mock(ConsultantDisplayNameResolver.class));
    revocation =
        new MembersOnlyRevocation(
            mock(SessionRepository.class),
            consultants,
            participants,
            mock(SessionSupervisorRepository.class),
            membership,
            chats,
            mock(ChatMatrixRoomRepository.class),
            mock(MatrixChatShutdownService.class),
            mock(GroupModeratorPowerService.class),
            mock(CallIdentityErasure.class),
            mock(TeamDiscussionRoomCleanupService.class),
            mock(TechnicalSessionHome.class),
            gateway);
    roles =
        new GroupChatRoleService(
            participants,
            chats,
            consultants,
            membership,
            revocation,
            mock(GroupChatMatrixCleanupService.class),
            mock(EntityManager.class),
            mock(GroupModeratorPowerService.class),
            mock(TechnicalSessionHome.class));

    room = homeserver.createRoom(CREATOR);
    homeserver.member(room, OWNER, 50).member(room, MEMBER, 50);
    when(chat.getId()).thenReturn(5L);
    when(chat.isMembersOnly()).thenReturn(true);
    when(chat.getMatrixRoomId()).thenReturn(room);
    when(chat.getChatOwner()).thenReturn(owner);
    when(chats.findById(5L)).thenReturn(Optional.of(chat));
    // Ownership was transferred: the creator co-moderates and still holds the room's level.
    var former = participant(1L, "creator", ParticipantRole.CO_MODERATOR);
    participant(2L, "member", ParticipantRole.CO_MODERATOR);
    participant(3L, "owner", ParticipantRole.OWNER);
    when(participants.findByConsultantId("creator")).thenReturn(List.of(former));
    when(participants.findBySeriesId(5L)).thenReturn(roster);
    when(participants.findBySeriesIdForUpdate(5L)).thenReturn(roster);
  }

  @Test
  void aDeletedCreatorHandsTheRoomToTheOwnerBeforeLeaving() {
    revocation.revokeAllAccessOf(creator);

    assertHandedToTheOwner();
  }

  @Test
  void aCreatorWhoLeavesHandsTheRoomToTheOwnerFirst() {
    roles.leaveSeries(chat, creator);

    assertHandedToTheOwner();
  }

  @Test
  void aRemovedCreatorHandsTheRoomToTheOwnerFirst() {
    roles.removeParticipant(5L, "owner", "creator");

    assertHandedToTheOwner();
  }

  @Test
  void nobodyLeavesWhileTheRoomCannotBeHandedOnAndARepeatSucceeds() {
    homeserver.powerLevelWritesFailFor(CREATOR);

    assertThatThrownBy(() -> roles.leaveSeries(chat, creator))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    assertThatThrownBy(() -> revocation.revokeAllAccessOf(creator))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    assertThatThrownBy(() -> roles.removeParticipant(5L, "owner", "creator"))
        .isInstanceOf(CustomValidationHttpStatusException.class);

    assertThat(homeserver.isMember(room, CREATOR)).isTrue();
    assertThat(homeserver.powerOf(room, OWNER)).isEqualTo(50);

    homeserver.powerLevelWritesFailFor(null);
    revocation.revokeAllAccessOf(creator);

    assertHandedToTheOwner();
  }

  @Test
  void aColleagueWhoNeverJoinedIsBroughtInWhenNobodyElseIsThere() {
    homeserver.memberLeaves(room, OWNER).memberLeaves(room, MEMBER);

    revocation.revokeAllAccessOf(creator);

    assertHandedToTheOwner();
    assertThat(homeserver.isMember(room, OWNER)).isTrue();
  }

  @Test
  void aRoomSomebodyElseAlreadyOwnsIsNotWritten() {
    homeserver.member(room, MEMBER, 100);

    revocation.revokeAllAccessOf(creator);

    assertThat(homeserver.powerOf(room, OWNER)).isEqualTo(50);
    assertThat(homeserver.isMember(room, CREATOR)).isFalse();
  }

  private void assertHandedToTheOwner() {
    assertThat(homeserver.powerOf(room, OWNER)).isEqualTo(100);
    assertThat(homeserver.powerOf(room, MEMBER)).isEqualTo(50);
    assertThat(homeserver.isMember(room, CREATOR)).isFalse();
    assertThat(homeserver.members(room)).doesNotContain(FakeSynapseHomeserver.adminMxid());
  }

  private GroupChatParticipant participant(Long id, String consultantId, ParticipantRole role) {
    var participant = new GroupChatParticipant();
    participant.setId(id);
    participant.setSeriesId(5L);
    participant.setConsultantId(consultantId);
    participant.setRole(role);
    roster.add(participant);
    return participant;
  }

  private Consultant consultant(String id, String matrixUserId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setMatrixUserId(matrixUserId);
    when(consultants.findById(id)).thenReturn(Optional.of(consultant));
    when(consultants.findByIdAndDeleteDateIsNull(id)).thenReturn(Optional.of(consultant));
    return consultant;
  }
}
