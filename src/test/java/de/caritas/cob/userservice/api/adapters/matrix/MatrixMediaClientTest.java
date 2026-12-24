package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.picture.ClamAvPictureScanner;
import de.caritas.cob.userservice.api.picture.PictureException;
import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
class MatrixMediaClientTest {

  private static final String BASE_URL = "http://matrix.local";
  private static final String ACCESS_TOKEN = "access-token";
  private static final String ROOM_ID = "!room:matrix.local";
  // MatrixUrlBuilder percent-encodes the room ID in the path (encode() before buildAndExpand()),
  // so URL matchers expect the encoded form while uploadFile is still called with the raw ROOM_ID.
  private static final String ENCODED_ROOM_ID = "%21room%3Amatrix.local";

  // encode().buildAndExpand() encodes Matrix IDs as opaque data: '!' → %21, ':' → %3A.
  // This differs from UriUtils.encodePathSegment which leaves RFC-3986 sub-delimiters unencoded.
  private static final String ENCODED_SEND_MSG_PATH =
      "/_matrix/client/r0/rooms/%21room%3Amatrix.local/send/m.room.message/";

  @Mock private RestTemplate restTemplate;
  @Mock private ClamAvPictureScanner scanner;

  private MatrixMediaClient matrixMediaClient;

  private static URI uri(String value) {
    return URI.create(value);
  }

  private static URI uriContaining(String value) {
    return argThat(uri -> uri.toString().contains(value));
  }

  @BeforeEach
  void setUp() {
    var matrixConfig = new MatrixConfig();
    matrixConfig.setApiUrl(BASE_URL);
    matrixMediaClient =
        new MatrixMediaClient(matrixConfig, restTemplate, new MatrixUploadIntake(scanner));
  }

  @Test
  void uploadFile_Should_UploadMediaAndSendFileMessage() {
    var file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());
    var uploadResponse = Map.of("content_uri", "mxc://matrix.local/media-id");
    var sendResponse = Map.of("event_id", "$event");

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(new ResponseEntity<>(uploadResponse, HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(sendResponse, HttpStatus.OK));

    var result = matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    var bytes = ArgumentCaptor.forClass(byte[].class);
    var order = org.mockito.Mockito.inOrder(scanner, restTemplate);
    order.verify(scanner).scan(bytes.capture());
    order
        .verify(restTemplate)
        .postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"),
            argThat((HttpEntity<?> request) -> request.getBody() == bytes.getValue()),
            eq(Map.class));
    assertThat(bytes.getValue()).containsExactly("content".getBytes());
    assertThat(result)
        .containsEntry("success", true)
        .containsEntry("content_uri", "mxc://matrix.local/media-id")
        .containsEntry("file_name", "test.txt")
        .containsEntry("file_size", 7L);
  }

  @Test
  void downloadFile_Should_ReturnDownloadedBytes() {
    byte[] expectedBytes = "content".getBytes();

    when(restTemplate.exchange(
            eq(uri(BASE_URL + "/_matrix/client/v1/media/download/matrix.local/media-id")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(byte[].class)))
        .thenReturn(new ResponseEntity<>(expectedBytes, HttpStatus.OK));

    byte[] result = matrixMediaClient.downloadFile("matrix.local", "media-id", ACCESS_TOKEN);

    assertThat(result).isEqualTo(expectedBytes);
    verify(restTemplate)
        .exchange(
            eq(uri(BASE_URL + "/_matrix/client/v1/media/download/matrix.local/media-id")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(byte[].class));
  }

  /**
   * Authenticated media (#1487). Synapse's enable_authenticated_media makes
   * /_matrix/media/{r0,v1,v3}/download answer 404 M_NOT_FOUND for every file uploaded after the
   * flip, while grandfathered media keeps working — so a passing smoke test on an old attachment
   * proves nothing. This pins BOTH halves of the contract that survives the flip: the request goes
   * to /_matrix/client/v1/media/download, and it carries the Matrix access token as a bearer.
   */
  @Test
  void downloadFile_Should_UseAuthenticatedEndpointWithBearerToken() {
    var uriCaptor = ArgumentCaptor.forClass(URI.class);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<HttpEntity<Void>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);

    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(byte[].class)))
        .thenReturn(new ResponseEntity<>("content".getBytes(), HttpStatus.OK));

    matrixMediaClient.downloadFile("matrix.local", "media-id", ACCESS_TOKEN);

    verify(restTemplate)
        .exchange(
            uriCaptor.capture(), eq(HttpMethod.GET), entityCaptor.capture(), eq(byte[].class));

    assertThat(uriCaptor.getValue().toString())
        .isEqualTo(BASE_URL + "/_matrix/client/v1/media/download/matrix.local/media-id")
        .doesNotContain("/_matrix/media/");

    assertThat(entityCaptor.getValue().getHeaders().getFirst("Authorization"))
        .isEqualTo("Bearer " + ACCESS_TOKEN);
  }

  @ParameterizedTest
  @ValueSource(strings = {"application/pdf", "image/jpeg", "audio/webm", "video/webm"})
  void refusesBeforeMatrixReceivesAnyBytesOrMessages(String type) {
    var file = new MockMultipartFile("file", "test", type, new byte[] {1, 2, 3});
    doThrow(PictureException.rejected())
        .doThrow(PictureException.unavailable())
        .when(scanner)
        .scan(any());

    assertThatThrownBy(() -> matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN))
        .isInstanceOf(MatrixUploadException.class)
        .hasMessage("MEDIA_REJECTED");
    assertThatThrownBy(() -> matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN))
        .isInstanceOf(MatrixUploadException.class)
        .hasMessage("MEDIA_SCAN_UNAVAILABLE");
    verifyNoInteractions(restTemplate);
  }

  // uploadFile – error paths

  @Test
  void uploadFile_Should_ThrowException_When_ResponseBodyIsNull() {
    var file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.status(HttpStatus.OK).build());

    assertThatThrownBy(() -> matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("Failed to upload file");
  }

  @Test
  void uploadFile_Should_ThrowException_When_ContentUriIsMissing() {
    var file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("some_other_key", "value"), HttpStatus.OK));

    assertThatThrownBy(() -> matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("Failed to upload file");
  }

  @Test
  void uploadFile_Should_ThrowException_When_RestTemplateThrows() {
    var file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());

    when(restTemplate.postForEntity(any(), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new RuntimeException("Connection refused"));

    assertThatThrownBy(() -> matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("Failed to upload file");
  }

  // uploadFile – MIME-type-to-msgtype mapping

  @Test
  void uploadFile_Should_UseImageMsgtype_When_FileIsImage() {
    var file = new MockMultipartFile("file", "photo.png", "image/png", "imagedata".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            new ResponseEntity<>(
                Map.of("content_uri", "mxc://matrix.local/img-id"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("event_id", "$event"), HttpStatus.OK));

    matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    var messageCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate)
        .exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            messageCaptor.capture(),
            eq(Map.class));

    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) messageCaptor.getValue().getBody();
    assertThat(body).containsEntry("msgtype", "m.image");
  }

  @Test
  void uploadFile_Should_UseVideoMsgtype_When_FileIsVideo() {
    var file = new MockMultipartFile("file", "video.mp4", "video/mp4", "videodata".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            new ResponseEntity<>(
                Map.of("content_uri", "mxc://matrix.local/vid-id"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("event_id", "$event"), HttpStatus.OK));

    matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    var messageCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate)
        .exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            messageCaptor.capture(),
            eq(Map.class));

    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) messageCaptor.getValue().getBody();
    assertThat(body).containsEntry("msgtype", "m.video");
  }

  @Test
  void uploadFile_Should_UseAudioMsgtype_When_FileIsAudio() {
    var file = new MockMultipartFile("file", "audio.mp3", "audio/mpeg", "audiodata".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            new ResponseEntity<>(
                Map.of("content_uri", "mxc://matrix.local/aud-id"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("event_id", "$event"), HttpStatus.OK));

    matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    var messageCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate)
        .exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            messageCaptor.capture(),
            eq(Map.class));

    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) messageCaptor.getValue().getBody();
    assertThat(body).containsEntry("msgtype", "m.audio");
  }

  @Test
  void uploadFile_Should_UseFileMsgtype_When_FileHasGenericContentType() {
    var file = new MockMultipartFile("file", "doc.pdf", "application/pdf", "pdfdata".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            new ResponseEntity<>(
                Map.of("content_uri", "mxc://matrix.local/doc-id"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("event_id", "$event"), HttpStatus.OK));

    matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    var messageCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate)
        .exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            messageCaptor.capture(),
            eq(Map.class));

    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) messageCaptor.getValue().getBody();
    assertThat(body).containsEntry("msgtype", "m.file");
  }

  @Test
  void uploadFile_Should_UseFileMsgtype_When_ContentTypeIsNull() {
    // Files without a MIME type must still be shared as generic Matrix file messages.
    var file = new MockMultipartFile("file", "unknown.bin", null, "binary".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            new ResponseEntity<>(
                Map.of("content_uri", "mxc://matrix.local/bin-id"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining("/_matrix/client/r0/rooms/" + ENCODED_ROOM_ID + "/send/m.room.message/"),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("event_id", "$event"), HttpStatus.OK));

    matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    var messageCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate)
        .exchange(
            uriContaining("/_matrix/client/r0/rooms/" + ENCODED_ROOM_ID + "/send/m.room.message/"),
            eq(HttpMethod.PUT),
            messageCaptor.capture(),
            eq(Map.class));

    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) messageCaptor.getValue().getBody();
    assertThat(body).containsEntry("msgtype", "m.file");
  }

  @Test
  void uploadFile_Should_StillReturnSuccess_When_SendFileMessageFails() {
    var file = new MockMultipartFile("file", "test.txt", "text/plain", "content".getBytes());

    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            new ResponseEntity<>(
                Map.of("content_uri", "mxc://matrix.local/media-id"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(new RuntimeException("Matrix room not found"));

    // sendFileMessage swallows its own exception; uploadFile still reports success
    var result = matrixMediaClient.uploadFile(file, ROOM_ID, ACCESS_TOKEN);

    assertThat(result).containsEntry("success", true);
  }

  // downloadFile – error paths

  @Test
  void downloadFile_Should_ThrowException_When_ResponseBodyIsNull() {
    when(restTemplate.exchange(
            eq(uri(BASE_URL + "/_matrix/client/v1/media/download/matrix.local/media-id")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(byte[].class)))
        .thenReturn(ResponseEntity.status(HttpStatus.OK).build());

    assertThatThrownBy(
            () -> matrixMediaClient.downloadFile("matrix.local", "media-id", ACCESS_TOKEN))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("Failed to download file");
  }

  @Test
  void downloadFile_Should_ThrowException_When_RestTemplateThrows() {
    when(restTemplate.exchange(
            eq(uri(BASE_URL + "/_matrix/client/v1/media/download/matrix.local/media-id")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(byte[].class)))
        .thenThrow(new RuntimeException("Connection refused"));

    assertThatThrownBy(
            () -> matrixMediaClient.downloadFile("matrix.local", "media-id", ACCESS_TOKEN))
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("Failed to download file");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "audio/ogg",
        "audio/ogg; codecs=opus",
        "audio/mpeg",
        "AUDIO/ogg",
        "Audio/Ogg; codecs=opus",
        "audio/"
      })
  void isAudio_Should_BeTrue_ForAudioMediaTypesOfAnyCaseAndWithParameters(String mimeType) {
    assertThat(MatrixMediaClient.isAudio(mimeType)).isTrue();
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "image/png",
        "video/mp4",
        "application/octet-stream",
        "text/plain",
        "audio",
        "xaudio/ogg"
      })
  void isAudio_Should_BeFalse_ForEverythingElse(String mimeType) {
    assertThat(MatrixMediaClient.isAudio(mimeType)).isFalse();
  }

  @Test
  void uploadFile_Should_PostAnUpperCaseAudioTypeAsVoiceMessage() {
    var captured = ArgumentCaptor.forClass(HttpEntity.class);
    when(restTemplate.postForEntity(
            eq(BASE_URL + "/_matrix/media/v3/upload"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("content_uri", "mxc://x/y"), HttpStatus.OK));
    when(restTemplate.exchange(
            uriContaining(ENCODED_SEND_MSG_PATH),
            eq(HttpMethod.PUT),
            captured.capture(),
            eq(Map.class)))
        .thenReturn(new ResponseEntity<>(Map.of("event_id", "$e"), HttpStatus.OK));

    matrixMediaClient.uploadFile(
        new MockMultipartFile("file", "note.ogg", "AUDIO/ogg", new byte[] {1}),
        ROOM_ID,
        ACCESS_TOKEN);

    @SuppressWarnings("unchecked")
    var body = (Map<String, Object>) captured.getValue().getBody();
    assertThat(body).containsEntry("msgtype", "m.audio");
  }
}
