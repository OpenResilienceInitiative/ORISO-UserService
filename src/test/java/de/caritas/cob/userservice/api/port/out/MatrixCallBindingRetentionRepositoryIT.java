package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.MatrixCallDevice;
import de.caritas.cob.userservice.api.model.MatrixCallGuest;
import de.caritas.cob.userservice.api.model.MatrixCallObservation;
import de.caritas.cob.userservice.api.model.MatrixCallObservationEnd;
import de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkChatType;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkKind;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkStatus;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;

/** Runs the #1627 call-binding retention and erasure queries on the test schema. */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
class MatrixCallBindingRetentionRepositoryIT {
  private static final long CUTOFF = 1_000_000L;
  private static final String PERSON = "@person:example";
  // Seeded asker (UserServiceDatabase.sql), turned into a direct-link guest where needed.
  private static final String SEEDED_ASKER = "1da238c6-cd46-4162-80f1-bff74eafe77f";

  @Autowired private MatrixCallBindingRepository bindings;
  @Autowired private MatrixCallGuestRepository guests;
  @Autowired private MatrixCallObservationRepository observations;
  @Autowired private MatrixCallObservationEndRepository ends;
  @Autowired private AgencyInviteLinkRepository links;
  @Autowired private UserRepository users;
  @Autowired private jakarta.persistence.EntityManager entityManager;

  @Test
  void selectsOnlyCallsThatEndedBeforeTheCutoffWithoutASeatToTakeBack() {
    long old = save("old", "@caller:example", CUTOFF - 10, Set.of(), Map.of());
    long oldWithTakenBackSeat =
        save("old-revoked", "@caller:example", CUTOFF - 10, Set.of(), Map.of());
    guest(oldWithTakenBackSeat, "@guest:example", "@caller:example", CUTOFF - 5);
    long oldWithOpenSeat = save("old-open", "@caller:example", CUTOFF - 10, Set.of(), Map.of());
    guest(oldWithOpenSeat, "@guest:example", "@caller:example", null);
    save("running", "@caller:example", null, Set.of(), Map.of());
    save("on-the-line", "@caller:example", CUTOFF, Set.of(), Map.of());
    save("recent", "@caller:example", CUTOFF + 10, Set.of(), Map.of());

    var selected = bindings.findEndedBefore(CUTOFF, 0L, PageRequest.of(0, 10));

    assertThat(selected).containsExactly(old, oldWithTakenBackSeat);
    assertThat(bindings.findEndedBefore(CUTOFF, 0L, PageRequest.of(0, 1))).containsExactly(old);
    assertThat(bindings.findEndedBefore(CUTOFF, old, PageRequest.of(0, 10)))
        .containsExactly(oldWithTakenBackSeat);
  }

  @Test
  void keepsACallWhoseShareLinkAGuestDeletionStillNeeds() {
    long call = save("guest-pending", "@caller:example", CUTOFF - 10, Set.of(), Map.of());
    var link =
        links.saveAndFlush(
            AgencyInviteLink.builder()
                .token("retention-guest-link")
                .tenantId(7L)
                .linkKind(InviteLinkKind.COUNSELLOR.name())
                .chatType(InviteLinkChatType.VIDEO.name())
                .anonymity("NONE")
                .consultantId("retention-owner")
                .createdByUserId("retention-owner")
                .createDate(LocalDateTime.now())
                .status(InviteLinkStatus.ACTIVE.name())
                .callBindingId(call)
                .build());
    var guestAccount = users.findById(SEEDED_ASKER).orElseThrow();
    guestAccount.setTemporaryAccount(true);
    guestAccount.setTemporaryAccountSnapshot(
        TemporaryAccountSnapshot.builder()
            .medium(InviteLinkChatType.VIDEO)
            .inviteLinkId(link.getId())
            .deletionStartedAt(LocalDateTime.now())
            .build());
    users.save(guestAccount);
    entityManager.flush();

    // The guest's deletion still needs the call room (redaction) through the link.
    assertThat(bindings.findEndedBefore(CUTOFF, 0L, PageRequest.of(0, 10))).isEmpty();

    guestAccount.getTemporaryAccountSnapshot().setDeletedAt(LocalDateTime.now());
    users.save(guestAccount);
    entityManager.flush();

    assertThat(bindings.findEndedBefore(CUTOFF, 0L, PageRequest.of(0, 10))).containsExactly(call);
  }

  @Test
  void expiresAStartedCallWhoseLastDeviceWasErased() {
    long now = 5_000L;
    var call =
        MatrixCallBinding.builder()
            .sourceRoomId("!source-erased-device:example")
            .callId("call-erased-device")
            .mediaRoomId("!media-erased-device:example")
            .callerMatrixId("@caller:example")
            .chatId(45L)
            .tenantId(7L)
            .invitedAt(1L)
            .inviteExpiresAt(2L)
            .startedAt(10L)
            .mediaObservedAt(10L)
            .invitedMatrixIds(new HashSet<>())
            .devices(
                new HashMap<>(
                    Map.of("d1", new MatrixCallDevice(PERSON, 10L, now + 60_000L, true, "$e"))))
            .build();
    bindings.saveAndFlush(call);
    assertThat(bindings.findExpiryCandidates(now, PageRequest.of(0, 10))).isEmpty();

    // Account deletion takes the only device out of the running call.
    call.forget(PERSON);
    bindings.saveAndFlush(call);

    assertThat(bindings.findExpiryCandidates(now, PageRequest.of(0, 10)))
        .containsExactly("!media-erased-device:example");
  }

  @Test
  void findsEveryCallThatNamesTheMatrixIdInAnyRole() {
    long caller = save("caller", PERSON, null, Set.of(), Map.of());
    long invitee = save("invitee", "@caller:example", null, Set.of(PERSON), Map.of());
    long device =
        save(
            "device",
            "@caller:example",
            null,
            Set.of(),
            Map.of("d1", new MatrixCallDevice(PERSON, 1L, 2L, true, "$event")));
    long seat = save("seat", "@caller:example", null, Set.of(), Map.of());
    guest(seat, PERSON, "@caller:example", null);
    long admitted = save("admitted", "@caller:example", null, Set.of(), Map.of());
    guest(admitted, "@guest:example", PERSON, null);
    save("unrelated", "@caller:example", null, Set.of("@other:example"), Map.of());

    assertThat(bindings.findIdsNamingMatrixUser(PERSON))
        .containsExactly(caller, invitee, device, seat, admitted);
  }

  @Test
  void deletesAPersonsEndedCallsAndThoseWhoseLeaseRunsOutNow() {
    long now = 5L;
    long endedEarly = observation("ended-early", PERSON, 1L, null, now + 100);
    entityManager.flush();
    entityManager
        .createQuery("update MatrixCallObservation o set o.endedAt = 3 where o.id = :id")
        .setParameter("id", endedEarly)
        .executeUpdate();
    observation("lease-out-now", PERSON, 1L, null, now);
    long running = observation("still-running", PERSON, 1L, null, now + 1);

    assertThat(observations.deleteFinishedByCreatorMatrixId(PERSON, now)).isEqualTo(2);

    entityManager.clear();
    assertThat(observations.findAll())
        .extracting(MatrixCallObservation::getId)
        .containsOnly(running);
  }

  @Test
  void deletesObservationsAndEndsByPersonChatAndSession() {
    observation("by-person", PERSON, 1L, null);
    long running = observation("running-by-person", PERSON, 1L, null, 10L);
    observation("of-chat", "@caller:example", 2L, null);
    observation("of-session", "@caller:example", null, 3L);
    long kept = observation("kept", "@caller:example", 4L, null);
    end("by-person", PERSON, 1L, null);
    end("of-chat", "@caller:example", 2L, null);
    end("of-session", "@caller:example", null, 3L);
    long keptEnd = end("kept", "@caller:example", 4L, null);

    assertThat(observations.deleteFinishedByCreatorMatrixId(PERSON, 5L)).isEqualTo(1);
    assertThat(observations.eraseCreatorMatrixId(PERSON, "erased")).isEqualTo(1);
    assertThat(observations.deleteByChatId(2L)).isEqualTo(1);
    entityManager.clear();
    assertThat(observations.findById(running))
        .get()
        .extracting(MatrixCallObservation::getCreatorMatrixId)
        .isEqualTo("erased");
    assertThat(observations.deleteBySessionIdIn(List.of(3L))).isEqualTo(1);
    assertThat(ends.deleteByActorMatrixId(PERSON)).isEqualTo(1);
    assertThat(ends.deleteByChatId(2L)).isEqualTo(1);
    assertThat(ends.deleteBySessionIdIn(List.of(3L))).isEqualTo(1);

    assertThat(observations.findAll())
        .extracting(MatrixCallObservation::getId)
        .containsOnly(running, kept);
    assertThat(ends.findAll()).extracting(MatrixCallObservationEnd::getId).containsOnly(keptEnd);
  }

  private long save(
      String suffix,
      String caller,
      Long endedAt,
      Set<String> invitees,
      Map<String, MatrixCallDevice> devices) {
    return bindings
        .saveAndFlush(
            MatrixCallBinding.builder()
                .sourceRoomId("!source-" + suffix + ":example")
                .callId("call-" + suffix)
                .mediaRoomId("!media-" + suffix + ":example")
                .callerMatrixId(caller)
                .chatId(45L)
                .tenantId(7L)
                .invitedAt(1L)
                .inviteExpiresAt(2L)
                .endedAt(endedAt)
                .invitedMatrixIds(new HashSet<>(invitees))
                .devices(new HashMap<>(devices))
                .build())
        .getId();
  }

  private void guest(long bindingId, String user, String admitter, Long revokedAt) {
    guests.saveAndFlush(
        MatrixCallGuest.builder()
            .bindingId(bindingId)
            .matrixUserId(user)
            .admittedByMatrixId(admitter)
            .admittedAt(1L)
            .revokedAt(revokedAt)
            .build());
  }

  private long observation(String suffix, String creator, Long chatId, Long sessionId) {
    return observation(suffix, creator, chatId, sessionId, 2L);
  }

  private long observation(
      String suffix, String creator, Long chatId, Long sessionId, long expiresAt) {
    return observations
        .saveAndFlush(
            MatrixCallObservation.builder()
                .origin(MatrixCallObservation.ORIGIN_CREATOR_REGISTRATION)
                .sourceRoomId("!source-" + suffix + ":example")
                .callId("call-" + suffix)
                .mediaRoomId("!media-" + suffix + ":example")
                .creatorMatrixId(creator)
                .tenantId(7L)
                .chatId(chatId)
                .sessionId(sessionId)
                .video(true)
                .registeredAt(1L)
                .lastSeenAt(1L)
                .expiresAt(expiresAt)
                .build())
        .getId();
  }

  private long end(String suffix, String actor, Long chatId, Long sessionId) {
    return ends.saveAndFlush(
            MatrixCallObservationEnd.builder()
                .sourceRoomId("!source-" + suffix + ":example")
                .callId("call-" + suffix)
                .actorMatrixId(actor)
                .tenantId(7L)
                .chatId(chatId)
                .sessionId(sessionId)
                .endedAt(1L)
                .build())
        .getId();
  }
}
