package de.caritas.cob.userservice.api.service.mediaaiconsent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MediaAiRoomConsentReaderTest {

  private static final String ROOM = "!AbCdEfGhIjKlMnOpQr:matrix.oriso.example";
  private static final Instant SINCE = Instant.parse("2026-12-22T10:00:00Z");

  @Mock private MediaAiConsentRepository consents;
  @Mock private UserRepository users;
  @Mock private ConsultantRepository consultants;
  @Mock private MatrixRoomMembershipLookup memberships;
  @InjectMocks private MediaAiRoomConsentReader reader;

  @BeforeEach
  void setUp() {
    when(users.findAllById(List.of("caller"))).thenReturn(List.of(user("caller", "@caller:x")));
    when(consultants.findAllById(any())).thenReturn(List.of());
    when(memberships.findJoinedRoomsForMatrixUser("@caller:x"))
        .thenReturn(Optional.of(List.of(ROOM)));
  }

  @Test
  void leavesOutARoomThatDiffersOnlyInCaseAndSendersThatCannotBeNamed() {
    var going = user("going", "@going:x");
    going.setDeleteDate(LocalDateTime.of(2026, 12, 22, 9, 0));
    when(consents.findAllByRoomIdAndRevokedAtIsNull(ROOM))
        .thenReturn(
            List.of(
                consent("sender", ROOM),
                consent("elsewhere", ROOM.toLowerCase()),
                consent("going", ROOM),
                consent("no-chat", ROOM)));
    when(users.findAllById(List.of("sender", "going", "no-chat")))
        .thenReturn(List.of(user("sender", "@sender:x"), going, user("no-chat", null)));

    assertThat(reader.activeConsents("caller", ROOM))
        .containsExactly(new MediaAiSenderConsent("@sender:x", SINCE));
  }

  @Test
  void aCallerWithoutAChatAccountIsNoMember() {
    when(users.findAllById(List.of("caller"))).thenReturn(List.of());

    assertThatThrownBy(() -> reader.activeConsents("caller", ROOM))
        .isInstanceOf(ForbiddenException.class);
    verify(consents, never()).findAllByRoomIdAndRevokedAtIsNull(any());
  }

  @Test
  void aCallerWhoSitsInOtherRoomsOnlyIsRefusedBeforeAnyConsentIsRead() {
    when(memberships.findJoinedRoomsForMatrixUser("@caller:x"))
        .thenReturn(Optional.of(List.of("!elsewhere:matrix.oriso.example")));

    assertThatThrownBy(() -> reader.activeConsents("caller", ROOM))
        .isInstanceOf(ForbiddenException.class);
    verify(consents, never()).findAllByRoomIdAndRevokedAtIsNull(any());
  }

  @Test
  void aMembershipThatCannotBeReadIsAnOutageNotARefusal() {
    when(memberships.findJoinedRoomsForMatrixUser("@caller:x")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> reader.activeConsents("caller", ROOM))
        .isInstanceOf(ServiceUnavailableException.class);
    verify(consents, never()).findAllByRoomIdAndRevokedAtIsNull(any());
  }

  private static User user(String id, String matrixUserId) {
    var user = new User();
    user.setUserId(id);
    user.setMatrixUserId(matrixUserId);
    return user;
  }

  private static MediaAiConsent consent(String userId, String roomId) {
    var consent = new MediaAiConsent();
    consent.setUserId(userId);
    consent.setRoomId(roomId);
    consent.setConsentedAt(SINCE);
    return consent;
  }
}
