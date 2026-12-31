package de.caritas.cob.userservice.api.service.mediaaiconsent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup.SentMessage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MediaAiPictureConsentReaderTest {

  private static final String ROOM = "!target:x";
  private static final String ORIGIN_ROOM = "!origin:x";
  private static final String ADA = "@ada:x";
  private static final String BEN = "@ben:x";
  private static final String PICTURE = "mxc://x/pic";
  private static final Instant NOON = Instant.parse("2026-12-31T12:00:00Z");

  @Mock private MediaAiRoomConsentReader roomConsents;
  @Mock private MatrixPictureLookup pictures;
  @InjectMocks private MediaAiPictureConsentReader reader;

  /** Ada sent the picture in the origin room at noon, Ben forwarded it an hour later. */
  @BeforeEach
  void setUp() {
    message("$original", ORIGIN_ROOM, ADA, NOON);
    message("$copy", ROOM, BEN, NOON.plusSeconds(3600));
    when(pictures.findUploader(PICTURE)).thenReturn(Optional.of(ADA));
    consents(ORIGIN_ROOM, new MediaAiSenderConsent(ADA, NOON.minusSeconds(60)));
    consents(ROOM, new MediaAiSenderConsent(BEN, NOON));
  }

  @Test
  void aForwardedPictureIsCoveredWhenBothHadConsented() {
    assertThat(covered("$copy", "$original")).isTrue();
  }

  @Test
  void theForwardersConsentAloneIsNotEnough() {
    consents(ORIGIN_ROOM);

    assertThat(covered("$copy", "$original")).isFalse();
  }

  @Test
  void theOriginalSendersConsentAloneIsNotEnough() {
    consents(ROOM);

    assertThat(covered("$copy", "$original")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {ORIGIN_ROOM, ROOM})
  void theConsentOfSomeoneElseInTheRoomDoesNotCoverIt(String roomId) {
    consents(roomId, new MediaAiSenderConsent("@cleo:x", NOON.minusSeconds(60)));

    assertThat(covered("$copy", "$original")).isFalse();
  }

  @Test
  void aConsentGivenAfterTheOriginalWasSentDoesNotCoverIt() {
    consents(ORIGIN_ROOM, new MediaAiSenderConsent(ADA, NOON.plusSeconds(1)));

    assertThat(covered("$copy", "$original")).isFalse();
  }

  @Test
  void theOriginalSendersConsentInTheTargetRoomDoesNotReplaceTheOneInTheOriginRoom() {
    consents(ORIGIN_ROOM);
    consents(ROOM, new MediaAiSenderConsent(BEN, NOON), new MediaAiSenderConsent(ADA, NOON));

    assertThat(covered("$copy", "$original")).isFalse();
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", " "})
  void aCopyThatHidesItsOriginIsKnownByItsUploader(String originEventId) {
    assertThat(covered("$copy", originEventId)).isFalse();
  }

  @Test
  void aCopyThatNamesAMessageOfSomeoneElseIsNotCovered() {
    message("$other", ROOM, BEN, NOON.plusSeconds(1));

    assertThat(covered("$copy", "$other")).isFalse();
    assertThat(covered("$copy", "$copy")).isFalse();
  }

  @Test
  void anOriginalFromAfterTheCopyIsNoOriginal() {
    message("$later", ORIGIN_ROOM, ADA, NOON.plusSeconds(7200));

    assertThat(covered("$copy", "$later")).isFalse();
  }

  @Test
  void anOriginalThatCannotBeReadIsNotCovered() {
    when(pictures.findMessage("$original")).thenReturn(Optional.empty());

    assertThat(covered("$copy", "$original")).isFalse();
  }

  @Test
  void anUnknownUploaderIsNotCovered() {
    when(pictures.findUploader(PICTURE)).thenReturn(Optional.empty());

    assertThat(covered("$copy", "$original")).isFalse();
    consents(ORIGIN_ROOM, new MediaAiSenderConsent(ADA, NOON));
    assertThat(reader.isCovered("caller", ORIGIN_ROOM, "$original", PICTURE, null)).isFalse();
  }

  @Test
  void anOwnPictureNeedsOnlyItsSendersConsent() {
    assertThat(reader.isCovered("caller", ORIGIN_ROOM, "$original", PICTURE, null)).isTrue();
  }

  @Test
  void anOwnPictureForwardedFromARoomWithoutConsentIsNotCovered() {
    message("$own-copy", ROOM, ADA, NOON.plusSeconds(60));
    consents(ROOM, new MediaAiSenderConsent(ADA, NOON));
    consents(ORIGIN_ROOM);

    assertThat(covered("$own-copy", "$original")).isFalse();
  }

  @Test
  void aMessageOfAnotherRoomIsNotCovered() {
    assertThat(reader.isCovered("caller", ROOM, "$original", PICTURE, null)).isFalse();
  }

  @Test
  void whoeverIsNotInTheRoomLearnsNothing() {
    doThrow(new ForbiddenException("no")).when(roomConsents).requireMember("caller", ROOM);

    assertThatThrownBy(() -> covered("$copy", "$original")).isInstanceOf(ForbiddenException.class);
    verifyNoInteractions(pictures);
  }

  @Test
  void aMalformedRoomIdIsRefused() {
    assertThatThrownBy(() -> reader.isCovered("caller", "room", "$copy", PICTURE, null))
        .isInstanceOf(BadRequestException.class);
  }

  private boolean covered(String eventId, String originEventId) {
    return reader.isCovered("caller", ROOM, eventId, PICTURE, originEventId);
  }

  private void message(String eventId, String roomId, String sender, Instant sentAt) {
    when(pictures.findMessage(eventId))
        .thenReturn(Optional.of(new SentMessage(roomId, sender, sentAt)));
  }

  private void consents(String roomId, MediaAiSenderConsent... active) {
    when(roomConsents.activeConsentsOf(roomId)).thenReturn(List.of(active));
  }
}
