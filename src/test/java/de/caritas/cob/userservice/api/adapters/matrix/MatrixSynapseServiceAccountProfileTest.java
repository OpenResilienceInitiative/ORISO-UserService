package de.caritas.cob.userservice.api.adapters.matrix;

import static de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver.mxid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixAccountLeftActiveException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixReactivationFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * ORISO-UserService#1203: the account operations in front of Matrix provisioning, against a
 * homeserver that keeps profiles. A reactivated account must not keep the name an earlier
 * provisioning left on it, and an existence check that cannot answer must say so.
 */
@ExtendWith(OutputCaptureExtension.class)
class MatrixSynapseServiceAccountProfileTest {

  private final FakeSynapseHomeserver synapse = new FakeSynapseHomeserver();
  private final MatrixSynapseService gateway = synapse.gateway();

  @Test
  void reactivationSetsTheDisplayNameItWasAskedFor() throws Exception {
    synapse.deactivated(mxid("alex.counsellor"));

    var matrixUserId = gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym");

    assertThat(matrixUserId).isEqualTo(mxid("alex.counsellor"));
    assertThat(synapse.isDeactivated(matrixUserId)).isFalse();
    assertThat(synapse.displayNameOf(matrixUserId)).isEqualTo("Alex Pseudonym");
  }

  @Test
  void aReactivatedAccountWhoseNameCannotBeSetIsDeactivatedAgainAndNotHandedOut() {
    synapse.account(mxid("alex.counsellor"), "Alex Example");
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor"));
    synapse.displayNameUpdatesFail();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
  }

  @Test
  void aReactivationWhoseAnswerIsLostIsDeactivatedAgainAndNotHandedOut() {
    synapse.account(mxid("alex.counsellor"), "Alex Example");
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor"));
    synapse.reactivationAnswersAreLost();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixReactivationFailedException.class)
        .isNotInstanceOf(MatrixAccountLeftActiveException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
  }

  @Test
  void anErasedAccountWhoseReactivationFailsIsErasedAgainNotJustDeactivated() {
    // Synapse's activate_account clears the erased flag; a plain deactivation would not set it
    // again, and the earlier holder's events would lose their erasure.
    synapse.deactivated(mxid("alex.counsellor"));
    synapse.displayNameUpdatesFail();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixReactivationFailedException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.isErased(mxid("alex.counsellor"))).isTrue();
  }

  @Test
  void aReactivatedAccountThatCanNeitherBeRenamedNorDeactivatedAgainIsReportedAsLeftActive(
      CapturedOutput output) {
    synapse.account(mxid("alex.counsellor"), "Alex Example");
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor"));
    synapse.displayNameUpdatesFail();
    synapse.deactivationRequestsFail();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixAccountLeftActiveException.class)
        .message()
        .doesNotContain("alex.counsellor", "Alex Example", "Alex Pseudonym");
    assertThat(output.getAll())
        .contains("MATRIX_REACTIVATION_LEFT_ACTIVE")
        .doesNotContain("alex.counsellor", "Alex Example", "Alex Pseudonym");
  }

  @Test
  void anErasedAccountThatCanNeitherBeRenamedNorErasedAgainIsReportedAsLeftActive() {
    synapse.deactivated(mxid("alex.counsellor"));
    synapse.displayNameUpdatesFail();
    synapse.deactivationRequestsFail();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixAccountLeftActiveException.class);
  }

  @Test
  void aBare404FromTheEraseRouteIsNotTakenForAnAccountThatIsGone() {
    // The account was just read and reactivated, so a 404 here is a routing failure, not proof
    // that nobody can sign in with it.
    synapse.deactivated(mxid("alex.counsellor"));
    synapse.displayNameUpdatesFail();
    synapse.deactivateRouteMissing();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixAccountLeftActiveException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isFalse();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void aCleanupThatFailsOnceSucceedsOnItsSecondAttempt(boolean erased) {
    if (erased) {
      synapse.deactivated(mxid("alex.counsellor"));
    } else {
      synapse.account(mxid("alex.counsellor"), "Alex Example");
      synapse.deactivatedKeepingProfile(mxid("alex.counsellor"));
    }
    synapse.displayNameUpdatesFail();
    synapse.deactivationRequestFailsOnce();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixReactivationFailedException.class)
        .isNotInstanceOf(MatrixAccountLeftActiveException.class);
    assertThat(synapse.deactivationRequests()).isEqualTo(2);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
    assertThat(synapse.isErased(mxid("alex.counsellor"))).isEqualTo(erased);
  }

  @Test
  void aReactivationThatLandsAfterTheCleanupIsDeactivatedAgain() {
    // A timed-out PUT keeps running in Synapse and can land after the compensating deactivation
    // answered 200; the cleanup only counts once the account reads back as deactivated.
    synapse.account(mxid("alex.counsellor"), "Alex Example");
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor"));
    synapse.reactivationsLandLate();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixReactivationFailedException.class)
        .isNotInstanceOf(MatrixAccountLeftActiveException.class);
    assertThat(synapse.isDeactivated(mxid("alex.counsellor"))).isTrue();
  }

  @Test
  void anErasedAccountThatReadsBackDeactivatedButNotErasedIsErasedAgain() {
    synapse.deactivated(mxid("alex.counsellor"));
    synapse.displayNameUpdatesFail();
    synapse.nextErasureIsLost();

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym"))
        .isInstanceOf(MatrixReactivationFailedException.class)
        .isNotInstanceOf(MatrixAccountLeftActiveException.class);
    assertThat(synapse.deactivationRequests()).isEqualTo(2);
    assertThat(synapse.isErased(mxid("alex.counsellor"))).isTrue();
  }

  @Test
  void anAccountDeactivatedWithoutEraseIsReactivatedUnderTheNameItWasAskedFor() throws Exception {
    synapse.account(mxid("alex.counsellor"), "Alex Example");
    synapse.deactivatedKeepingProfile(mxid("alex.counsellor"));

    var matrixUserId = gateway.createUserId("alex.counsellor", "pw", "Alex Pseudonym");

    assertThat(synapse.isDeactivated(matrixUserId)).isFalse();
    assertThat(synapse.displayNameOf(matrixUserId)).isEqualTo("Alex Pseudonym");
  }

  @Test
  void anActiveAccountUnderTheLocalpartIsNeitherReactivatedNorRenamed() {
    synapse.account(mxid("alex.counsellor"), "Alex Example");

    assertThatThrownBy(() -> gateway.createUserId("alex.counsellor", "pw", "alex.counsellor"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException.class);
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
