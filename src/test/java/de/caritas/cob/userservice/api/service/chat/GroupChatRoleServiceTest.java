package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class GroupChatRoleServiceTest {

  @Mock private GroupChatParticipantRepository participantRepository;

  @Mock private ChatRepository chatRepository;

  @Mock private ConsultantRepository consultantRepository;

  @Mock private GroupChatMembershipService groupChatMembershipService;

  @Mock private MembersOnlyRevocation revocation;

  @Mock private GroupModeratorPowerService moderatorPower;

  @InjectMocks private GroupChatRoleService roleService;

  @Test
  void changeRoleShouldRejectDemotingTheLastOwner() {
    var owner = participant(42L, "owner", ParticipantRole.OWNER);
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(owner));

    assertThrows(
        ConflictException.class,
        () -> roleService.changeRole(42L, "owner", "owner", ParticipantRole.CO_MODERATOR));

    verify(participantRepository, never()).save(owner);
  }

  @Test
  void demotingAnOwnerWhileAnotherRemainsPassesThePrimaryOwnershipOn() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "other", ParticipantRole.OWNER);
    var series = org.mockito.Mockito.mock(Chat.class);
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));

    roleService.changeRole(42L, "owner", "other", ParticipantRole.CO_MODERATOR);

    assertThat(target.getRole()).isEqualTo(ParticipantRole.CO_MODERATOR);
    verify(revocation).passOwnershipOn(series, "other");
  }

  @Test
  void changingTheRoleOfANonOwnerDoesNotTouchTheOwnership() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "other", ParticipantRole.CO_MODERATOR);
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));

    roleService.changeRole(42L, "owner", "other", ParticipantRole.OWNER);
    roleService.changeRole(42L, "owner", "other", ParticipantRole.PARTICIPANT);

    verify(revocation, never()).passOwnershipOn(any(), any());
  }

  @Test
  void transferPrimaryOwnershipShouldReplaceTheInitiatingOwnerAndUpdateTheChatProjection() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "target", ParticipantRole.CO_MODERATOR);
    var oldOwner = org.mockito.Mockito.mock(Consultant.class);
    var newOwner = org.mockito.Mockito.mock(Consultant.class);
    var series =
        Chat.builder()
            .id(42L)
            .topic("Peer support")
            .initialStartDate(java.time.LocalDateTime.now())
            .startDate(java.time.LocalDateTime.now())
            .chatOwner(oldOwner)
            .updateDate(java.time.LocalDateTime.of(2020, 1, 1, 0, 0))
            .build();
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("target")).thenReturn(java.util.Optional.of(newOwner));

    roleService.transferPrimaryOwnership(42L, "owner", "target");

    // The owner changed, so the chat row changed (FE#1499).
    org.junit.jupiter.api.Assertions.assertTrue(
        series.getUpdateDate().isAfter(java.time.LocalDateTime.of(2020, 1, 1, 0, 0)));

    org.junit.jupiter.api.Assertions.assertEquals(ParticipantRole.CO_MODERATOR, actor.getRole());
    org.junit.jupiter.api.Assertions.assertEquals(ParticipantRole.OWNER, target.getRole());
    org.junit.jupiter.api.Assertions.assertEquals(newOwner, series.getChatOwner());
    verify(participantRepository).save(actor);
    verify(participantRepository).save(target);
    verify(chatRepository).save(series);
  }

  @Test
  void removeParticipantShouldDeleteTheRoleAndRevokeMatrixRoomMembership() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "target", ParticipantRole.CO_MODERATOR);
    var series =
        Chat.builder()
            .id(42L)
            .topic("Peer support")
            .initialStartDate(java.time.LocalDateTime.now())
            .startDate(java.time.LocalDateTime.now())
            .matrixRoomId("!room:matrix.example")
            .build();
    var targetConsultant = org.mockito.Mockito.mock(Consultant.class);
    when(targetConsultant.getMatrixUserId()).thenReturn("@target:matrix.example");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("target"))
        .thenReturn(java.util.Optional.of(targetConsultant));

    roleService.removeParticipant(42L, "owner", "target");

    verify(participantRepository).delete(target);
    InOrder handOver = inOrder(revocation, participantRepository, groupChatMembershipService);
    handOver.verify(revocation).revokeAccessOf(series, target);
    handOver.verify(participantRepository).delete(target);
    handOver
        .verify(groupChatMembershipService)
        .removeParticipantFromRoom(series, "@target:matrix.example");
  }

  @Test
  void leaveSeriesShouldRejectTheLastOwner() {
    var owner = participant(42L, "owner", ParticipantRole.OWNER);
    var series = org.mockito.Mockito.mock(Chat.class);
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    when(series.getId()).thenReturn(42L);
    when(consultant.getId()).thenReturn("owner");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(owner));

    assertThrows(ConflictException.class, () -> roleService.leaveSeries(series, consultant));

    verify(participantRepository, never()).delete(owner);
    verify(groupChatMembershipService, never()).removeParticipantFromRoom(series, null);
  }

  @Test
  void leaveSeriesShouldRemoveACoModeratorFromTheSeriesAndCurrentMatrixRoom() {
    var coModerator = participant(42L, "co-mod", ParticipantRole.CO_MODERATOR);
    var series = org.mockito.Mockito.mock(Chat.class);
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    when(series.getId()).thenReturn(42L);
    when(consultant.getId()).thenReturn("co-mod");
    when(consultant.getMatrixUserId()).thenReturn("@co-mod:matrix.example");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(coModerator));
    roleService.leaveSeries(series, consultant);

    verify(participantRepository).delete(coModerator);
    InOrder handOver = inOrder(revocation, participantRepository, groupChatMembershipService);
    handOver.verify(revocation).revokeAccessOf(series, coModerator);
    handOver.verify(participantRepository).delete(coModerator);
    handOver
        .verify(groupChatMembershipService)
        .removeParticipantFromRoom(series, "@co-mod:matrix.example");
  }

  @Test
  void anOwnerWhoLeavesWhileAnotherOwnerRemainsPassesThePrimaryOwnershipOn() {
    var leaving = participant(42L, "owner", ParticipantRole.OWNER);
    var other = participant(42L, "other", ParticipantRole.OWNER);
    var series = org.mockito.Mockito.mock(Chat.class);
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    when(series.getId()).thenReturn(42L);
    when(consultant.getId()).thenReturn("owner");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(leaving, other));

    roleService.leaveSeries(series, consultant);

    verify(revocation).passOwnershipOn(series, "owner");
  }

  @Test
  void aCoModeratorWhoLeavesDoesNotTouchTheOwnership() {
    var coModerator = participant(42L, "co-mod", ParticipantRole.CO_MODERATOR);
    var series = org.mockito.Mockito.mock(Chat.class);
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    when(series.getId()).thenReturn(42L);
    when(consultant.getId()).thenReturn("co-mod");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(coModerator));

    roleService.leaveSeries(series, consultant);

    verify(revocation, never()).passOwnershipOn(any(), any());
  }

  // ── ORISO-Frontend#2229: the Matrix moderator level follows the role ──

  private static Chat groupWithRoom() {
    return Chat.builder()
        .id(42L)
        .topic("Peer support")
        .initialStartDate(java.time.LocalDateTime.now())
        .startDate(java.time.LocalDateTime.now())
        .matrixRoomId("!room:matrix.example")
        .build();
  }

  private static Consultant account(String matrixUserId) {
    var account = new Consultant();
    account.setMatrixUserId(matrixUserId);
    return account;
  }

  @Test
  void promotingAParticipantToCoModeratorRaisesTheirMatrixLevel() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "other", ParticipantRole.PARTICIPANT);
    var series = groupWithRoom();
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("other"))
        .thenReturn(java.util.Optional.of(account("@other:matrix.example")));

    roleService.changeRole(42L, "owner", "other", ParticipantRole.CO_MODERATOR);

    verify(moderatorPower)
        .grantModeratorsAfterCommit(
            series, java.util.Collections.singletonList("@other:matrix.example"));
    verify(moderatorPower, never()).reconcileOrFail(any(), any(), any());
  }

  /** A demoted moderator must not keep blurring, kicking or banning: the demotion is strict. */
  @Test
  void demotingACoModeratorTakesTheMatrixLevelBackOrFailsTheDemotion() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "other", ParticipantRole.CO_MODERATOR);
    var series = groupWithRoom();
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("other"))
        .thenReturn(java.util.Optional.of(account("@other:matrix.example")));
    var refused =
        new de.caritas.cob.userservice.api.exception.httpresponses
            .CustomValidationHttpStatusException(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.INTERNAL_CHAT_MEMBERSHIP_FAILED,
            org.springframework.http.HttpStatus.BAD_GATEWAY);
    org.mockito.Mockito.doThrow(refused)
        .when(moderatorPower)
        .reconcileOrFail(series, "@other:matrix.example", ParticipantRole.PARTICIPANT);

    var thrown =
        assertThrows(
            RuntimeException.class,
            () -> roleService.changeRole(42L, "owner", "other", ParticipantRole.PARTICIPANT));

    assertThat(thrown).isSameAs(refused);
  }

  @Test
  void theNewPrimaryOwnerOfATransferHoldsTheModeratorLevel() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "target", ParticipantRole.PARTICIPANT);
    var series = groupWithRoom();
    var newOwner = account("@target:matrix.example");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("target")).thenReturn(java.util.Optional.of(newOwner));

    roleService.transferPrimaryOwnership(42L, "owner", "target");

    verify(moderatorPower)
        .grantModeratorsAfterCommit(
            series, java.util.Collections.singletonList("@target:matrix.example"));
  }

  @Test
  void aRemovedCoModeratorLosesTheMatrixLevelBeforeLeavingTheRoom() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "target", ParticipantRole.CO_MODERATOR);
    var series = groupWithRoom();
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("target"))
        .thenReturn(java.util.Optional.of(account("@target:matrix.example")));

    roleService.removeParticipant(42L, "owner", "target");

    InOrder order = inOrder(moderatorPower, groupChatMembershipService);
    order.verify(moderatorPower).reconcileOrFail(series, "@target:matrix.example", null);
    order
        .verify(groupChatMembershipService)
        .removeParticipantFromRoom(series, "@target:matrix.example");
  }

  @Test
  void aRemovedCoModeratorStaysInTheRoomWhenMatrixKeepsTheModeratorLevel() {
    var actor = participant(42L, "owner", ParticipantRole.OWNER);
    var target = participant(42L, "target", ParticipantRole.CO_MODERATOR);
    var series = groupWithRoom();
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(actor, target));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(consultantRepository.findById("target"))
        .thenReturn(java.util.Optional.of(account("@target:matrix.example")));
    var refused = matrixKeptTheLevel();
    doThrow(refused).when(moderatorPower).reconcileOrFail(series, "@target:matrix.example", null);

    var thrown =
        assertThrows(
            RuntimeException.class, () -> roleService.removeParticipant(42L, "owner", "target"));

    assertThat(thrown).isSameAs(refused);
    verify(groupChatMembershipService, never())
        .removeParticipantFromRoom(series, "@target:matrix.example");
  }

  @Test
  void aCoModeratorWhoLeavesLosesTheMatrixLevelBeforeLeavingTheRoom() {
    var coModerator = participant(42L, "co-mod", ParticipantRole.CO_MODERATOR);
    var series = org.mockito.Mockito.mock(Chat.class);
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    when(series.getId()).thenReturn(42L);
    when(consultant.getId()).thenReturn("co-mod");
    when(consultant.getMatrixUserId()).thenReturn("@co-mod:matrix.example");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(coModerator));

    roleService.leaveSeries(series, consultant);

    InOrder order = inOrder(moderatorPower, groupChatMembershipService);
    order.verify(moderatorPower).reconcileOrFail(series, "@co-mod:matrix.example", null);
    order
        .verify(groupChatMembershipService)
        .removeParticipantFromRoom(series, "@co-mod:matrix.example");
  }

  @Test
  void aCoModeratorWhoLeavesStaysInTheRoomWhenMatrixKeepsTheModeratorLevel() {
    var coModerator = participant(42L, "co-mod", ParticipantRole.CO_MODERATOR);
    var series = org.mockito.Mockito.mock(Chat.class);
    var consultant = org.mockito.Mockito.mock(Consultant.class);
    when(series.getId()).thenReturn(42L);
    when(consultant.getId()).thenReturn("co-mod");
    when(consultant.getMatrixUserId()).thenReturn("@co-mod:matrix.example");
    when(participantRepository.findBySeriesIdForUpdate(42L)).thenReturn(List.of(coModerator));
    var refused = matrixKeptTheLevel();
    doThrow(refused).when(moderatorPower).reconcileOrFail(series, "@co-mod:matrix.example", null);

    var thrown =
        assertThrows(RuntimeException.class, () -> roleService.leaveSeries(series, consultant));

    assertThat(thrown).isSameAs(refused);
    verify(groupChatMembershipService, never())
        .removeParticipantFromRoom(series, "@co-mod:matrix.example");
  }

  private static RuntimeException matrixKeptTheLevel() {
    return new de.caritas.cob.userservice.api.exception.httpresponses
        .CustomValidationHttpStatusException(
        de.caritas.cob.userservice.api.exception.httpresponses.customheader
            .HttpStatusExceptionReason.INTERNAL_CHAT_MEMBERSHIP_FAILED,
        org.springframework.http.HttpStatus.BAD_GATEWAY);
  }

  /** ORISO-Frontend#2322: any moderator of the group may have its Matrix levels repaired. */
  @Test
  void aCoModeratorMayHaveTheModeratorLevelsOfTheGroupRoomRepaired() {
    var series = new Chat();
    when(participantRepository.findBySeriesId(42L))
        .thenReturn(List.of(participant(42L, "comod", ParticipantRole.CO_MODERATOR)));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(moderatorPower.raiseCurrentModerators(series)).thenReturn(true);

    roleService.repairModeratorPower(42L, "comod");

    verify(moderatorPower).raiseCurrentModerators(series);
  }

  @Test
  void aParticipantOrAnOutsiderMayNotRepairTheModeratorLevels() {
    when(participantRepository.findBySeriesId(42L))
        .thenReturn(List.of(participant(42L, "member", ParticipantRole.PARTICIPANT)));

    assertThrows(ForbiddenException.class, () -> roleService.repairModeratorPower(42L, "member"));
    assertThrows(ForbiddenException.class, () -> roleService.repairModeratorPower(42L, "outsider"));
    verify(moderatorPower, never()).raiseCurrentModerators(any());
  }

  @Test
  void aRepairThatMatrixCannotConfirmAnswersBadGateway() {
    var series = new Chat();
    when(participantRepository.findBySeriesId(42L))
        .thenReturn(List.of(participant(42L, "owner", ParticipantRole.OWNER)));
    when(chatRepository.findById(42L)).thenReturn(java.util.Optional.of(series));
    when(moderatorPower.raiseCurrentModerators(series)).thenReturn(false);

    var failure =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> roleService.repairModeratorPower(42L, "owner"));
    assertThat(failure.getHttpStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
  }

  private GroupChatParticipant participant(
      Long seriesId, String consultantId, ParticipantRole role) {
    return GroupChatParticipant.builder()
        .id("owner".equals(consultantId) ? 1L : 2L)
        .seriesId(seriesId)
        .chatId(200L)
        .consultantId(consultantId)
        .role(role)
        .build();
  }
}
