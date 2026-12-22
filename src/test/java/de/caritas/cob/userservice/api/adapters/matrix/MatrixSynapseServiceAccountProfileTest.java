package de.caritas.cob.userservice.api.adapters.matrix;

import static de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver.mxid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixAccountNotReactivatedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException;
import org.junit.jupiter.api.Test;

/**
 * ORISO-UserService#1203: the account operations in front of Matrix provisioning, against a
 * homeserver that keeps profiles. A reactivated account must not keep the name an earlier
 * provisioning left on it, and an existence check that cannot answer must say so.
 */
class MatrixSynapseServiceAccountProfileTest {

  private final FakeSynapseHomeserver synapse = new FakeSynapseHomeserver();
  private final MatrixSynapseService gateway = synapse.gateway();

  @Test
  void reactivationSetsTheDisplayNameItWasAskedFor() throws Exception {
    // Deactivated without erasure: the only kind of account a released username may bring back.
    synapse
        .account(mxid("alex.counsellor"), "Alex Example")
        .deactivatedKeepingProfile(mxid("alex.counsellor"));

    var matrixUserId = gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym");

    assertThat(matrixUserId).isEqualTo(mxid("alex.counsellor"));
    assertThat(synapse.isDeactivated(matrixUserId)).isFalse();
    assertThat(synapse.displayNameOf(matrixUserId)).isEqualTo("Alex Pseudonym");
  }

  @Test
  void anErasedAccountIsNeverReactivated() {
    // Frank's decision (21 Dec 2026): reactivation clears Synapse's erased flag, which would put
    // the earlier person's messages back under their name. The localpart counts as taken.
    synapse.deactivated(mxid("alex.counsellor"));

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixErasedAccountException.class)
        .hasMessageNotContaining("alex.counsellor");
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.isErased(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.adminUserUpdates()).isZero();
  }

  @Test
  void anErasedAccountIsNotReactivatedThroughTheSessionRoomGatewayEither() {
    synapse.deactivated(mxid("alex.counsellor"));
    var sessionRooms = new MatrixSessionRoomGateway(gateway, synapse.config());

    assertThatThrownBy(() -> sessionRooms.createUser("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixErasedAccountException.class);
    assertThat(synapse.isErased(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.adminUserUpdates()).isZero();
  }

  @Test
  void anAccountWhoseMessagesAreKeptAfterDeletionIsNeverHandedOn() {
    // Frank's decision (22 Dec 2026): a direct-link account with kept messages counts as taken.
    // Its deletion locks the Matrix account and deactivates it without erasure.
    synapse.account(mxid("kept.guest"), "Guest");
    assertThat(gateway.setAccountSuspended(mxid("kept.guest"), true)).isTrue();
    assertThat(gateway.deactivateUser(mxid("kept.guest"), false)).isTrue();
    var updates = synapse.adminUserUpdates();

    assertThat(gateway.isHeldByErasedAccount("kept.guest")).isTrue();
    assertThatThrownBy(() -> gateway.createUserId("kept.guest", "pw", "New Person"))
        .isInstanceOf(MatrixErasedAccountException.class)
        .hasMessageNotContaining("kept.guest");
    assertThat(synapse.isDeactivated(mxid("kept.guest"))).isTrue();
    assertThat(synapse.adminUserUpdates()).isEqualTo(updates);
  }

  @Test
  void aHalfFinishedDeletionThatOnlyLockedTheAccountAlsoHoldsTheName() {
    // The sign-in is already gone, so the name looks free; the deactivation is retried later.
    synapse.account(mxid("kept.guest"), "Guest");
    assertThat(gateway.setAccountSuspended(mxid("kept.guest"), true)).isTrue();
    var sessionRooms = new MatrixSessionRoomGateway(gateway, synapse.config());

    assertThat(gateway.isHeldByErasedAccount("kept.guest")).isTrue();
    assertThat(sessionRooms.isUsableAccount(mxid("kept.guest"))).isFalse();
    assertThatThrownBy(() -> gateway.createUserId("kept.guest", "pw", "New Person"))
        .isInstanceOf(MatrixErasedAccountException.class);
  }

  @Test
  void reactivationFailsClosedWhenTheErasedStatusIsNotReported() {
    // Without the field nobody can tell an erased account from a merely deactivated one.
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor")).erasedStatusUnreported();

    // Not "erased" (no 409 for a name that may be free), but a refusal callers must not paper over
    // with a login probe: the account is deactivated and maybe erased.
    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixAccountNotReactivatedException.class)
        .isNotInstanceOf(MatrixErasedAccountException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.adminUserUpdates()).isZero();
  }

  @Test
  void reactivationFailsClosedWhenTheAccountCannotBeRead() {
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor")).userLookupsFail();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixAccountNotReactivatedException.class)
        .isNotInstanceOf(MatrixErasedAccountException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.adminUserUpdates()).isZero();
  }

  @Test
  void onlyAConfirmedErasedAccountHoldsTheLocalpartForGood() {
    synapse
        .deactivated(mxid("erased.one"))
        .deactivatedKeepingProfile(mxid("kept.one"))
        .account(mxid("active.one"), "active.one");

    assertThat(gateway.isHeldByErasedAccount("erased.one")).isTrue();
    assertThat(gateway.isHeldByErasedAccount("Erased.One")).isTrue();
    assertThat(gateway.isHeldByErasedAccount("kept.one")).isFalse();
    assertThat(gateway.isHeldByErasedAccount("active.one")).isFalse();
    assertThat(gateway.isHeldByErasedAccount("nobody.here")).isFalse();
    assertThat(gateway.isHeldByErasedAccount(" ")).isFalse();
  }

  @Test
  void onlyAnActiveAccountIsUsableForTheLoginProbe() {
    synapse
        .account(mxid("active.one"), "active.one")
        .deactivatedKeepingProfile(mxid("kept.one"))
        .deactivated(mxid("erased.one"));
    var sessionRooms = new MatrixSessionRoomGateway(gateway, synapse.config());

    assertThat(sessionRooms.isUsableAccount(mxid("active.one"))).isTrue();
    assertThat(sessionRooms.isUsableAccount(mxid("kept.one"))).isFalse();
    assertThat(sessionRooms.isUsableAccount(mxid("erased.one"))).isFalse();
    assertThat(sessionRooms.isUsableAccount(mxid("nobody"))).isFalse();
    synapse.userLookupsFail();
    assertThat(sessionRooms.isUsableAccount(mxid("active.one"))).isFalse();
  }

  @Test
  void anErasedAccountUnderTheEscapedLocalpartAlsoHoldsTheName() {
    // The session-room gateway registers "max@caritas.de" as "max=40caritas.de".
    synapse.deactivated(mxid("max=40caritas.de"));

    assertThat(gateway.isHeldByErasedAccount("max@caritas.de")).isTrue();
  }

  @Test
  void aFreshAccountDeactivatedWithoutErasureCanBeReactivatedForTheRetry() throws Exception {
    gateway.createUserId("k.neu", "pw", "k.neu");

    assertThat(gateway.deactivateWithoutErasure(mxid("k.neu"))).isTrue();

    assertThat(synapse.isDeactivated(mxid("k.neu"))).isTrue();
    assertThat(synapse.isErased(mxid("k.neu"))).isFalse();
    assertThat(gateway.isHeldByErasedAccount("k.neu")).isFalse();
    // The retry under the same name gets the account back, under its own display name.
    assertThat(gateway.createUserId("k.neu", "pw2", "K Neu")).isEqualTo(mxid("k.neu"));
    assertThat(synapse.isDeactivated(mxid("k.neu"))).isFalse();
    assertThat(synapse.displayNameOf(mxid("k.neu"))).isEqualTo("K Neu");
  }

  @Test
  void anActiveAccountUnderTheLocalpartIsNeitherReactivatedNorRenamed() {
    synapse.account(mxid("alex.counsellor"), "Alex Example");

    // An active account is no refusal to reactivate: callers may still adopt it.
    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "alex.counsellor"))
        .isInstanceOf(MatrixCreateUserException.class)
        .isNotInstanceOf(MatrixAccountNotReactivatedException.class);
    assertThat(synapse.displayNameOf(mxid("alex.counsellor"))).isEqualTo("Alex Example");
  }

  @Test
  void strictExistenceAnswersTrueForAnExistingAccount() {
    synapse.account(mxid("sam.support"), "sam.support");

    assertThat(gateway.userExistsOrFail("sam.support")).isTrue();
  }

  @Test
  void strictExistenceAnswersFalseOnlyForAConfirmedAbsence() {
    assertThat(gateway.userExistsOrFail("nobody.here")).isFalse();
  }

  @Test
  void strictExistenceFailsWhenTheHomeserverCannotAnswer() {
    synapse.userLookupsFail();

    assertThatThrownBy(() -> gateway.userExistsOrFail("sam.support"))
        .isInstanceOf(ServiceUnavailableException.class);
    // The best-effort variant keeps its documented answer for its anonymous-registration caller.
    assertThat(gateway.userExists("sam.support")).isFalse();
  }

  @Test
  void strictExistenceRefusesABlankLocalpartInsteadOfAnsweringAbsent() {
    // A caller provisions on false; a blank localpart must not read as "free to register".
    assertThatThrownBy(() -> gateway.userExistsOrFail(" "))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> gateway.userExistsOrFail(null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
