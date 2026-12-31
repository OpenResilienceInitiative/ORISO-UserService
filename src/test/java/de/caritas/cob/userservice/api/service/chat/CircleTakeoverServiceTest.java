package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService.GroupOwner;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** ORISO-Frontend#2974: a circle and its dates move to a colleague before the account goes. */
@ExtendWith(MockitoExtension.class)
class CircleTakeoverServiceTest {

  private static final String ROOM = "!now:matrix";
  private static final String NEXT_ROOM = "!next:matrix";
  private static final String NEW_MXID = "@new:matrix";

  @Mock ChatRepository chats;
  @Mock ConsultantRepository consultants;
  @Mock GroupChatParticipantRepository participants;
  @Mock GroupChatMembershipService membership;
  @Mock GroupChatMatrixCleanupService cleanup;
  @Mock AgencySilentMembershipService accounts;
  @Mock GroupCounsellingDpaPolicy dpa;
  @Mock ChatMatrixRoomHistory rooms;
  @Mock MatrixSynapseService synapse;
  @Mock ChatMatrixRoomRepository roomRecords;
  @InjectMocks CircleTakeoverService service;

  private final Consultant leaving = consultant("leaving", "@old:matrix");
  private final Consultant newOwner = consultant("new", NEW_MXID);
  private final java.util.Map<String, Integer> levels = new java.util.HashMap<>();
  private Chat circle;

  @BeforeEach
  void setUp() {
    circle =
        Chat.builder()
            .id(7L)
            .topic("Circle")
            .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
            .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
            .conversationType(ConversationType.SELF_HELP)
            .chatOwner(leaving)
            .build();
    circle.setMatrixRoomId(ROOM);
    TransactionSynchronizationManager.initSynchronization();
    lenient().when(chats.findByIdForUpdate(7L)).thenReturn(Optional.of(circle));
    lenient().when(consultants.findById("new")).thenReturn(Optional.of(newOwner));
    lenient().when(accounts.ensureMatrixAccount(newOwner)).thenReturn(NEW_MXID);
    lenient().when(rooms.preparedNextRoom(circle)).thenReturn(Optional.empty());
    lenient().when(membership.isMemberInRoom(anyString(), any())).thenReturn(Optional.of(true));
    lenient().when(membership.ensureOwnerCanInvite(any(), any())).thenReturn(true);
    lenient()
        .when(synapse.makeRoomAdmin(any(), any()))
        .thenAnswer(
            call -> {
              levels.put(call.getArgument(0), 100);
              return true;
            });
    lenient()
        .when(synapse.memberPowerLevel(any(), any()))
        .thenAnswer(call -> Optional.of(levels.getOrDefault(call.<String>getArgument(0), 0)));
  }

  @AfterEach
  void tearDown() {
    TransactionSynchronizationManager.clearSynchronization();
  }

  @Test
  void aNewcomerJoinsTheRoomOfThisAndOfThePreparedNextDate_withAJournal() {
    when(rooms.preparedNextRoom(circle)).thenReturn(Optional.of(NEXT_ROOM));
    when(membership.isMemberInRoom(anyString(), any())).thenReturn(Optional.of(false));
    var owner = new GroupOwner(7L, "leaving", 3L);
    when(cleanup.recordOwnerJoin(owner, "new", ROOM, NEW_MXID, 0)).thenReturn(1L);
    when(cleanup.recordOwnerJoin(owner, "new", NEXT_ROOM, NEW_MXID, 0)).thenReturn(2L);

    service.takeOver(7L, leaving, "new");

    assertThat(circle.getChatOwner()).isSameAs(newOwner);
    for (var room : List.of(ROOM, NEXT_ROOM)) {
      var order = inOrder(cleanup, synapse, membership, chats);
      order.verify(cleanup).recordOwnerJoin(owner, "new", room, NEW_MXID, 0);
      order.verify(synapse).makeRoomAdmin(room, NEW_MXID);
      order.verify(membership).ensureOwnerCanInvite(room, NEW_MXID);
      order.verify(chats).save(circle);
    }
    verify(cleanup).clear(1L);
    verify(cleanup).clear(2L);
    verify(dpa).requireAuthorizedEnrolments(circle, List.of(NEW_MXID));
  }

  /** The AVV is checked against the Träger whose circle it becomes (ORISO-Frontend#3066). */
  @Test
  void acrossTraeger_theAvvCheckSeesTheNewOwnersCircle() {
    newOwner.setTenantId(4L);
    var ownerAtTheCheck = new java.util.concurrent.atomic.AtomicReference<Consultant>();
    org.mockito.Mockito.doAnswer(
            call -> {
              ownerAtTheCheck.set(call.<Chat>getArgument(0).getChatOwner());
              return null;
            })
        .when(dpa)
        .requireAuthorizedEnrolments(circle, List.of(NEW_MXID));

    service.takeOver(7L, leaving, "new");

    assertThat(ownerAtTheCheck.get()).isSameAs(newOwner);
  }

  /** The real room history refuses a circle whose rooms are recorded for another Träger. */
  @Test
  void acrossTraeger_theRoomHistoryMovesWithTheCircle() {
    newOwner.setTenantId(4L);
    var records =
        List.of(
            new ChatMatrixRoom(ROOM, circle, 0, 3L), new ChatMatrixRoom(NEXT_ROOM, circle, 1, 3L));
    when(roomRecords.findBySeries_IdOrderByOccurrenceIndexAsc(7L)).thenReturn(records);
    when(roomRecords.findById(NEXT_ROOM)).thenReturn(Optional.of(records.get(1)));
    when(chats.findByMatrixRoomIdIn(any()))
        .thenAnswer(
            call ->
                call.<java.util.Collection<String>>getArgument(0).contains(ROOM)
                    ? List.of(circle)
                    : List.of());
    var history = new ChatMatrixRoomHistory(chats, roomRecords);

    new CircleTakeoverService(
            chats,
            consultants,
            participants,
            membership,
            cleanup,
            accounts,
            dpa,
            history,
            synapse,
            roomRecords)
        .takeOver(7L, leaving, "new");

    assertThat(records).extracting(ChatMatrixRoom::getOwnerTenantId).containsExactly(4L, 4L);
    assertThat(history.context(NEXT_ROOM).orElseThrow().roomIds()).contains(ROOM, NEXT_ROOM);
  }

  /** Matrix does not roll back: what the member held before is written down before it is raised. */
  @Test
  void theLevelAMemberHeldBefore_isJournaledBeforeItIsRaised() {
    levels.put(ROOM, 50);
    var owner = new GroupOwner(7L, "leaving", 3L);
    when(cleanup.recordRaise(owner, "new", ROOM, NEW_MXID, 50)).thenReturn(4L);

    service.takeOver(7L, leaving, "new");

    var order = inOrder(cleanup, synapse, membership, chats);
    order.verify(cleanup).recordRaise(owner, "new", ROOM, NEW_MXID, 50);
    order.verify(synapse).makeRoomAdmin(ROOM, NEW_MXID);
    order.verify(membership).ensureOwnerCanInvite(ROOM, NEW_MXID);
    order.verify(chats).save(circle);
    order.verify(cleanup).clear(4L);
  }

  @Test
  void nobodyIsRaised_whenTheirLevelBeforeIsUnknown() {
    when(synapse.memberPowerLevel(ROOM, NEW_MXID)).thenReturn(Optional.empty());

    assertFails();
    verify(synapse, never()).makeRoomAdmin(any(), any());
    verify(membership, never()).ensureOwnerCanInvite(any(), any());
  }

  @Test
  void theFormerOwnerLeavesTheRoomsOnlyOnceTheTakeoverHasCommitted() {
    service.takeOver(7L, leaving, "new");

    verify(membership, never()).removeMemberFromRoom(anyString(), anyString());
    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    verify(membership).removeMemberFromRoom(ROOM, "@old:matrix");
  }

  @Test
  void theNewOwnerStays_whenBothShareAMatrixAccount() {
    leaving.setMatrixUserId(NEW_MXID);

    service.takeOver(7L, leaving, "new");

    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);
    verify(membership, never()).removeMemberFromRoom(anyString(), anyString());
  }

  @Test
  void aCoModeratorBecomesOwner_andTheFormerOwnerLeavesTheRoster() {
    var former = participant("leaving", ParticipantRole.OWNER);
    var coModerator = participant("new", ParticipantRole.CO_MODERATOR);
    when(participants.findBySeriesIdForUpdate(7L)).thenReturn(List.of(former, coModerator));

    service.takeOver(7L, leaving, "new");

    assertThat(coModerator.getRole()).isEqualTo(ParticipantRole.OWNER);
    verify(participants).save(coModerator);
    verify(participants).delete(former);
    verify(dpa, never()).requireAuthorizedEnrolments(any(), any());
  }

  /** Its row still names the side room the account's deletion makes them leave. */
  @Test
  void inAPrivateTeamChat_theFormerOwnersRowIsLeftToTheDeletionOfTheAccount() {
    circle.setConversationType(ConversationType.INTERNAL_GROUP);
    circle.setMembersOnly(true);
    var former = participant("leaving", ParticipantRole.OWNER);
    var member = participant("new", ParticipantRole.PARTICIPANT);
    when(participants.findBySeriesIdForUpdate(7L)).thenReturn(List.of(former, member));

    assertThat(service.takeOver(7L, leaving, "new").getChatOwner()).isSameAs(newOwner);

    assertThat(member.getRole()).isEqualTo(ParticipantRole.OWNER);
    verify(participants, never()).delete(any());
    assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
  }

  @Test
  void aNewcomerGetsARosterRow() {
    when(participants.findBySeriesIdForUpdate(7L))
        .thenReturn(List.of(participant("leaving", ParticipantRole.OWNER)));

    service.takeOver(7L, leaving, "new");

    var saved = ArgumentCaptor.forClass(GroupChatParticipant.class);
    verify(participants).save(saved.capture());
    assertThat(saved.getValue().getConsultantId()).isEqualTo("new");
    assertThat(saved.getValue().getSeriesId()).isEqualTo(7L);
    assertThat(saved.getValue().getChatId()).isEqualTo(70L);
    assertThat(saved.getValue().getRole()).isEqualTo(ParticipantRole.OWNER);
  }

  /** A first row would close the circle to the colleagues who may enter it without one. */
  @Test
  void aCircleWithoutARosterStaysWithoutOne() {
    service.takeOver(7L, leaving, "new");

    verify(participants, never()).save(any());
  }

  @Test
  void nothingIsHandedOver_whenTheChatServerDoesNotAnswer() {
    when(membership.isMemberInRoom(ROOM, NEW_MXID)).thenReturn(Optional.empty());

    assertFails();
  }

  @Test
  void nothingIsHandedOver_whenTheNewOwnerCannotRunTheRoom() {
    when(membership.ensureOwnerCanInvite(ROOM, NEW_MXID)).thenReturn(false);

    assertFails();
    verify(cleanup, never()).clear(any());
  }

  /** Who may already invite is not yet the owner: nobody else could change levels afterwards. */
  @Test
  void nothingIsHandedOver_whenAMemberWhoCanInviteWasNotRaisedToTheOwnersLevel() {
    levels.put(ROOM, 50);
    doReturn(false).when(synapse).makeRoomAdmin(ROOM, NEW_MXID);

    assertFails();
    assertTheRaiseIsTakenBackAndTheFormerOwnerStays();
  }

  /** The chat server may accept the request and still give less. */
  @Test
  void nothingIsHandedOver_whenTheRaiseWasAcceptedButTheLevelIsTooLow() {
    levels.put(ROOM, 50);
    doReturn(true).when(synapse).makeRoomAdmin(ROOM, NEW_MXID);

    assertFails();
    assertTheRaiseIsTakenBackAndTheFormerOwnerStays();
  }

  @Test
  void nothingIsHandedOver_whenTheLevelAfterwardsCannotBeRead() {
    when(synapse.memberPowerLevel(ROOM, NEW_MXID))
        .thenReturn(Optional.of(50))
        .thenReturn(Optional.empty());

    assertFails();
    assertTheRaiseIsTakenBackAndTheFormerOwnerStays();
  }

  /** What counts is the level held, so a second try after a lost answer succeeds. */
  @Test
  void aMemberWhoAlreadyHoldsTheOwnersLevelTakesOver_evenWhenTheRaiseIsRefused() {
    levels.put(ROOM, 100);
    doReturn(false).when(synapse).makeRoomAdmin(ROOM, NEW_MXID);

    service.takeOver(7L, leaving, "new");

    assertThat(circle.getChatOwner()).isSameAs(newOwner);
  }

  private void assertTheRaiseIsTakenBackAndTheFormerOwnerStays() {
    verify(cleanup).recordRaise(any(), any(), any(), any(), anyInt());
    verify(cleanup, never()).clear(any());
    assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
  }

  @Test
  void nothingIsHandedOver_withoutAChatAccount() {
    when(accounts.ensureMatrixAccount(newOwner)).thenReturn(null);

    assertFails();
  }

  @Test
  void aMissingContractForGroupCounsellingStopsTheTakeoverBeforeMatrix() {
    doThrow(new ConflictException("no contract"))
        .when(dpa)
        .requireAuthorizedEnrolments(circle, List.of(NEW_MXID));

    assertThatThrownBy(() -> service.takeOver(7L, leaving, "new"))
        .isInstanceOf(ConflictException.class);

    assertThat(circle.getChatOwner()).isSameAs(leaving);
    verify(membership, never()).isMemberInRoom(anyString(), any());
  }

  private void assertFails() {
    assertThatThrownBy(() -> service.takeOver(7L, leaving, "new"))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            failed -> {
              assertThat(failed.getHttpStatus().value()).isEqualTo(502);
              assertThat(failed.getCustomHttpHeaders().get("X-Reason"))
                  .containsExactly("CIRCLE_TAKEOVER_FAILED");
            });
    assertThat(circle.getChatOwner()).isSameAs(leaving);
    verify(chats, never()).save(any());
  }

  private static GroupChatParticipant participant(String consultantId, ParticipantRole role) {
    var participant = new GroupChatParticipant();
    participant.setChatId(70L);
    participant.setSeriesId(7L);
    participant.setConsultantId(consultantId);
    participant.setRole(role);
    return participant;
  }

  private static Consultant consultant(String id, String matrixUserId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(3L);
    consultant.setMatrixUserId(matrixUserId);
    return consultant;
  }
}
