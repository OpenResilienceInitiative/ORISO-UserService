package de.caritas.cob.userservice.api.service.mediaaiconsent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MediaAiConsentServiceTest {

  private static final String USER = "user-1";
  private static final String ROOM = "!AbCdEfGhIjKlMnOpQr:matrix.oriso.example";
  private static final Instant NOW = Instant.parse("2026-12-22T10:15:30.123456Z");

  @Mock private MediaAiConsentRepository repository;
  @Mock private MediaAiConsentStore store;

  private MediaAiConsentService service;

  @BeforeEach
  void setUp() {
    service = new MediaAiConsentService(repository, store);
  }

  @Test
  void get_answersTheEmptyStateWhenNothingIsStored() {
    when(repository.findByUserIdAndRoomId(USER, ROOM)).thenReturn(Optional.empty());

    var state = service.get(USER, ROOM);

    assertThat(state).isEqualTo(new MediaAiConsentState(ROOM, null, null));
    assertThat(state.consented()).isFalse();
  }

  @Test
  void get_reportsARevokedConsentAsNotConsented() {
    var stored = stored(NOW.minusSeconds(60), NOW);
    when(repository.findByUserIdAndRoomId(USER, ROOM)).thenReturn(Optional.of(stored));

    var state = service.get(USER, ROOM);

    assertThat(state.consented()).isFalse();
    assertThat(state.consentedAt()).isEqualTo(NOW.minusSeconds(60));
    assertThat(state.revokedAt()).isEqualTo(NOW);
  }

  @Test
  void consent_writesTheCallersOwnRow() {
    when(store.consent(USER, ROOM, 1000)).thenReturn(stored(NOW, null));

    var state = service.consent(USER, ROOM);

    assertThat(state.consented()).isTrue();
    assertThat(state.consentedAt()).isEqualTo(NOW);
    verify(store).consent(USER, ROOM, 1000);
  }

  @Test
  void revoke_returnsTheEmptyStateWhenNothingWasStored() {
    when(store.revoke(USER, ROOM)).thenReturn(Optional.empty());

    assertThat(service.revoke(USER, ROOM)).isEqualTo(new MediaAiConsentState(ROOM, null, null));
  }

  @Test
  void revoke_returnsTheRevokedRow() {
    when(store.revoke(USER, ROOM)).thenReturn(Optional.of(stored(NOW.minusSeconds(5), NOW)));

    var state = service.revoke(USER, ROOM);

    assertThat(state.consented()).isFalse();
    assertThat(state.revokedAt()).isEqualTo(NOW);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "!AbCdEfGhIjKlMnOpQr:matrix.oriso.example",
        "!abc:localhost:8448",
        "!abc:[::1]:8448",
        "!abc_DEF-123.x=y+z/w:example.org",
        // Older servers may use any character but the colon.
        "!abc%def:example.org",
        "!räume(1):example.org",
        // Room version 12: the hash of the create event, without a server name.
        "!31hneApxJ_1o-63DmFrpeqnkFfWppnzWso1JvH3ogLM"
      })
  void acceptsWellFormedRoomIds(String roomId) {
    when(repository.findByUserIdAndRoomId(USER, roomId)).thenReturn(Optional.empty());

    assertThat(service.get(USER, roomId).roomId()).isEqualTo(roomId);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(
      strings = {
        "",
        "room",
        "!nocolon",
        "!:example.org",
        "!abc:",
        "@user:example.org",
        "#alias:example.org",
        "!a b:example.org",
        "!abc:exa mple.org",
        "!abc:example.org:port",
        "!abc:example.org\n",
        "!31hneApxJ_1o-63DmFrpeqnkFfWppnzWso1JvH3ogL",
        "!31hneApxJ_1o-63DmFrpeqnkFfWppnzWso1JvH3og.M"
      })
  void rejectsMalformedRoomIdsBeforeTouchingStorage(String roomId) {
    assertThatThrownBy(() -> service.get(USER, roomId)).isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.consent(USER, roomId)).isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.revoke(USER, roomId)).isInstanceOf(BadRequestException.class);
    verify(repository, never()).findByUserIdAndRoomId(anyString(), anyString());
    verify(store, never()).consent(anyString(), anyString(), anyInt());
    verify(store, never()).revoke(anyString(), anyString());
  }

  @Test
  void rejectsARoomIdLongerThanTheColumn() {
    var roomId = "!" + "a".repeat(250) + ":example.org";
    assertThat(roomId.length()).isGreaterThan(MediaAiConsentService.MAX_ROOM_ID_LENGTH);

    assertThatThrownBy(() -> service.consent(USER, roomId)).isInstanceOf(BadRequestException.class);
  }

  @Test
  void theLimitCountsBytesAsMatrixDoes() {
    var roomId = "!" + "ä".repeat(130) + ":example.org";
    assertThat(roomId.length()).isLessThan(MediaAiConsentService.MAX_ROOM_ID_LENGTH);

    assertThatThrownBy(() -> service.consent(USER, roomId)).isInstanceOf(BadRequestException.class);
  }

  private static MediaAiConsent stored(Instant consentedAt, Instant revokedAt) {
    var consent = new MediaAiConsent();
    consent.setUserId(USER);
    consent.setRoomId(ROOM);
    consent.setConsentedAt(consentedAt);
    consent.setRevokedAt(revokedAt);
    return consent;
  }
}
