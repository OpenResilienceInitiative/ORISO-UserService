package de.caritas.cob.userservice.api.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MatrixCallBindingForgetTest {

  private static final String GONE = "@gone:matrix.test";
  private static final String KEPT = "@kept:matrix.test";

  private static MatrixCallBinding binding(String caller) {
    Map<String, MatrixCallDevice> devices = new HashMap<>();
    devices.put("gone-device", new MatrixCallDevice(GONE, 1L, 100L, true, "$e1"));
    devices.put("kept-device", new MatrixCallDevice(KEPT, 2L, 100L, true, "$e2"));
    return MatrixCallBinding.builder()
        .id(1L)
        .sourceRoomId("!source:matrix.test")
        .callId("call")
        .mediaRoomId("!media:matrix.test")
        .callerMatrixId(caller)
        .sessionId(5L)
        .tenantId(1L)
        .invitedAt(1L)
        .inviteExpiresAt(50L)
        .invitedMatrixIds(new HashSet<>(Set.of(GONE, KEPT)))
        .devices(devices)
        .build();
  }

  @Test
  void forgetRemovesThePersonsInviteAndDevicesAndKeepsEverybodyElse() {
    var binding = binding(KEPT);

    binding.forget(GONE);

    assertThat(binding.getInvitedMatrixIds()).containsExactly(KEPT);
    assertThat(binding.getDevices()).containsOnlyKeys("kept-device");
    assertThat(binding.getCallerMatrixId()).isEqualTo(KEPT);
  }

  @Test
  void forgetCapsAStaleModeratorDeadlineAtTheRemainingPresence() {
    var binding = binding(KEPT);
    binding.recordModeratorPresenceEnd(10_000L);

    binding.forget(GONE);

    assertThat(binding.getModeratorDeadline()).isEqualTo(100L + 60_000L);
  }

  @Test
  void forgetOfTheLastDeviceDropsTheModeratorDeadline() {
    var binding = binding(KEPT);
    binding.recordModeratorPresenceEnd(10_000L);

    binding.forget(GONE);
    binding.forget(KEPT);

    assertThat(binding.getModeratorDeadline()).isNull();
  }

  @Test
  void aLostBatchCapsTheModeratorDeadlineAtTheLoss() {
    var binding = binding(KEPT);
    binding.recordModeratorPresenceEnd(10_000L);

    binding.losePresence(50L);

    assertThat(binding.getModeratorDeadline()).isEqualTo(50L + 60_000L);
  }

  @Test
  void forgetReplacesTheCallerByAPlaceholderThatIsNoMatrixId() {
    var binding = binding(GONE);

    binding.forget(GONE);

    assertThat(binding.getCallerMatrixId()).isEqualTo(MatrixCallBinding.ERASED_IDENTITY);
    assertThat(MatrixCallBinding.ERASED_IDENTITY).doesNotStartWith("@").doesNotContain(":");
    // Nobody can end the call as its former caller any more (fail closed).
    assertThat(binding.mayBeEndedBy(GONE, () -> false, 0L)).isFalse();
  }

  @Test
  void forgetOfAGuestAdmitterKeepsTheSeatButNotTheAdmittersId() {
    var guest =
        MatrixCallGuest.builder()
            .bindingId(1L)
            .matrixUserId(KEPT)
            .admittedByMatrixId(GONE)
            .admittedAt(1L)
            .build();

    guest.forgetAdmitter();

    assertThat(guest.getAdmittedByMatrixId()).isEqualTo(MatrixCallBinding.ERASED_IDENTITY);
    assertThat(guest.getMatrixUserId()).isEqualTo(KEPT);
    assertThat(guest.getRevokedAt()).isNull();
  }
}
