package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ORISO-Frontend#2974 and #2730, ADR-049: after a deletion no person writes into the room any more,
 * and the undo gives everybody back exactly what they had. The homeserver is a stateful double that
 * refuses what Synapse refuses.
 */
class MatrixRoomWriteClosureTest {

  private static final String OWNER = FakeSynapseHomeserver.mxid("owner2730");
  private static final String FORMER = FakeSynapseHomeserver.mxid("former2730");
  private static final String MODERATOR = FakeSynapseHomeserver.mxid("mod2730");
  private static final String MEMBER = FakeSynapseHomeserver.mxid("member2730");
  private static final String ADMIN = FakeSynapseHomeserver.adminMxid();
  private static final List<String> CONTENT =
      List.of("m.room.message", "m.room.encrypted", "m.reaction", "m.room.redaction", "m.sticker");

  private FakeSynapseHomeserver homeserver;
  private MatrixSynapseService gateway;
  private String room;

  @BeforeEach
  void setUp() {
    homeserver = new FakeSynapseHomeserver();
    gateway = new FakeSynapseWithSelfLeave(homeserver).gateway();
    room = homeserver.createRoom(OWNER);
    homeserver.member(room, FORMER, 100).member(room, MODERATOR, 50).member(room, MEMBER, 0);
  }

  @Test
  void noOwnerFormerOwnerModeratorOrMemberWritesAnyMore() {
    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    for (var person : List.of(OWNER, FORMER, MODERATOR, MEMBER)) {
      for (var type : CONTENT) {
        assertThat(homeserver.canSend(room, person, type)).as(person + " " + type).isFalse();
      }
      assertThat(homeserver.isMember(room, person)).isTrue();
    }
    assertThat(homeserver.canSend(room, ADMIN, "m.room.message")).isTrue();
  }

  @Test
  void anExplicitEventLevelDoesNotBypassTheClosure() {
    homeserver.eventLevel(room, "m.room.message", 0).eventLevel(room, "m.sticker", 0);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    assertThat(homeserver.canSend(room, MEMBER, "m.room.message")).isFalse();
    assertThat(homeserver.canSend(room, MEMBER, "m.sticker")).isFalse();
  }

  /** CodeRabbit on #2025: removing and banning do not follow state_default. */
  @Test
  void nobodyIsRemovedOrBannedByAModeratorAnyMore() {
    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).containsEntry("kick", 100).containsEntry("ban", 100);
  }

  @Test
  void theUndoRestoresThePreviousLevels() {
    homeserver.eventLevel(room, "m.sticker", 0);
    var before = homeserver.powerLevels(room);

    gateway.closeRoomForDeletion(room);
    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
    assertThat(homeserver.canSend(room, OWNER, "m.room.message")).isTrue();
    assertThat(homeserver.canSend(room, MEMBER, "m.sticker")).isTrue();
  }

  @Test
  void theUndoRestoresOwnersWhoOnlyHadTheDefaultLevel() {
    homeserver.usersDefault(room, 100);
    var before = homeserver.powerLevels(room);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();
    assertThat(homeserver.canSend(room, MEMBER, "m.room.message")).isFalse();
    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  /** A retry after a crash must not take the closed levels for the original ones. */
  @Test
  void closingTwiceStillRestoresTheOriginalLevels() {
    var before = homeserver.powerLevels(room);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();
    assertThat(gateway.closeRoomForDeletion(room)).isTrue();
    gateway.reopenRoomAfterDeletionUndo(room);

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  @Test
  void aSecondDeletionAfterAnUndoClosesAgain() {
    gateway.closeRoomForDeletion(room);
    gateway.reopenRoomAfterDeletionUndo(room);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    assertThat(homeserver.canSend(room, OWNER, "m.room.message")).isFalse();
  }

  /** The level of the marker's own event type decides, not state_default (#2019). */
  @Test
  void aMarkerLevelAboveTheAdminKeepsTheRoomFromBeingConfirmedClosed() {
    homeserver.eventLevel(room, MatrixRoomWriteClosure.MARKER_EVENT, 101);

    assertThat(gateway.closeRoomForDeletion(room)).isFalse();
  }

  @Test
  void aSnapshotSomebodyElseWroteIsIgnored() {
    homeserver.customState(
        room,
        MatrixRoomWriteClosure.MARKER_EVENT,
        MODERATOR,
        Map.of("previous", Map.of("users", Map.of(MODERATOR, 100))));

    gateway.closeRoomForDeletion(room);
    gateway.reopenRoomAfterDeletionUndo(room);

    assertThat(homeserver.powerOf(room, MODERATOR)).isEqualTo(50);
    assertThat(homeserver.powerOf(room, OWNER)).isEqualTo(100);
  }

  @Test
  void anInvitedOwnerIsDemotedAsWell() {
    var invited = FakeSynapseHomeserver.mxid("invited2730");
    homeserver.invited(room, invited, 100);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    assertThat(homeserver.powerOf(room, invited)).isZero();
  }

  @Test
  void anOwnerWhoLeftCannotBeBroughtBackByAMember() {
    homeserver.memberLeaves(room, FORMER);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    assertThat(homeserver.powerLevels(room).get("invite")).isEqualTo(100);
  }

  @Test
  void aCreatorWhoLeftDoesNotKeepTheRoomFromBeingClosed() {
    homeserver.memberLeaves(room, OWNER);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();

    assertThat(homeserver.canSend(room, FORMER, "m.room.message")).isFalse();
  }

  @Test
  void whenOneOwnerCannotBeDemotedNothingIsConfirmedAndNobodyLosesTheirLevel() {
    var before = homeserver.powerLevels(room);
    homeserver.powerLevelWritesFailFor(OWNER);

    assertThat(gateway.closeRoomForDeletion(room)).isFalse();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  @Test
  void noRoomPowerIsHandedOutInAClosedRoom() {
    gateway.closeRoomForDeletion(room);

    assertThat(gateway.makeRoomAdmin(room, OWNER)).isFalse();
    assertThat(homeserver.canSend(room, OWNER, "m.room.message")).isFalse();

    gateway.reopenRoomAfterDeletionUndo(room);
    assertThat(gateway.makeRoomAdmin(room, OWNER)).isTrue();
  }

  /** The deletion closes the room after the gateway's check and before Synapse grants (#2019). */
  @Test
  void aGrantThatRacesTheClosureIsWithdrawn() {
    homeserver.beforeNextMakeRoomAdmin(() -> gateway.closeRoomForDeletion(room));

    assertThat(gateway.makeRoomAdmin(room, MEMBER)).isFalse();

    assertThat(homeserver.powerOf(room, MEMBER)).isZero();
    for (var type : CONTENT) {
      assertThat(homeserver.canSend(room, MEMBER, type)).as(type).isFalse();
    }
  }

  @Test
  void aRacingGrantToAPersonWhoWasNotInIsWithdrawn() {
    var outsider = FakeSynapseHomeserver.mxid("outsider2019");
    homeserver.account(outsider);
    homeserver.beforeNextMakeRoomAdmin(() -> gateway.closeRoomForDeletion(room));

    assertThat(gateway.makeRoomAdmin(room, outsider)).isFalse();

    assertThat(homeserver.powerOf(room, outsider)).isZero();
    assertThat(homeserver.canSend(room, outsider, "m.room.message")).isFalse();
  }

  @Test
  void aRoomThatWasNeverClosedHasNothingToRestore() {
    var before = homeserver.powerLevels(room);

    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  @Test
  void withoutARoomNothingIsConfirmed() {
    assertThat(gateway.closeRoomForDeletion(" ")).isFalse();
    assertThat(gateway.closeRoomForDeletion("!nowhere:oriso.test")).isFalse();
    assertThat(gateway.reopenRoomAfterDeletionUndo("!nowhere:oriso.test")).isFalse();
  }

  /** CodeRabbit on #2025: state events need 50, so a moderator could replace the only snapshot. */
  @Test
  void aModeratorCannotReplaceTheSnapshotWhileTheRoomIsClosed() {
    var before = homeserver.powerLevels(room);
    homeserver.stateIsOverwrittenBy(MODERATOR);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();
    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  /** An owner still holds 100 when the snapshot is written first; it is written again after. */
  @Test
  void anOwnerWhoReplacesTheSnapshotDoesNotStopTheClosure() {
    var before = homeserver.powerLevels(room);
    homeserver.stateIsOverwrittenBy(FORMER);

    assertThat(gateway.closeRoomForDeletion(room)).isTrue();
    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  /** CodeRabbit on #2025: Matrix fails after the owners lost their level, also for the restore. */
  @Test
  void afterAnOverwriteAndAFailedRestoreALaterRetryStillRestoresTheLevels() {
    var before = homeserver.powerLevels(room);
    homeserver
        .stateIsOverwrittenBy(FORMER)
        .afterStateWrites(2, () -> homeserver.powerLevelWritesFailFor(ADMIN));

    assertThat(gateway.closeRoomForDeletion(room)).isFalse();
    assertThat(homeserver.powerOf(room, OWNER)).isZero();

    homeserver.powerLevelWritesFailFor(null);
    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(homeserver.powerLevels(room)).isEqualTo(before);
  }

  /** The process died among the demotions, after an owner had written over the levels. */
  @Test
  void aRoomWhoseLevelsAreLostDoesNotCountAsOpened() {
    homeserver
        .eventLevel(room, MatrixRoomWriteClosure.MARKER_EVENT, 100)
        .customState(room, MatrixRoomWriteClosure.MARKER_EVENT, FORMER, Map.of());

    assertThat(gateway.reopenRoomAfterDeletionUndo(room)).isFalse();
  }
}
