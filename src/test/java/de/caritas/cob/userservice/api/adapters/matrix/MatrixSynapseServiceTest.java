package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixLoginRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixPasswordUpdateRequestDTO;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;

@ExtendWith(MockitoExtension.class)
class MatrixSynapseServiceTest {

  private static final String MATRIX_USER_ID = "@seeker:matrix.example.com";
  private static final String MATRIX_ROOM_ID = "!room:matrix.example.com";
  private static final String ADMIN_TOKEN = "admin-token";
  private static final String IMPERSONATION_TOKEN = "syt_admin_impersonation_token";
  private static final String SYNC_URL = "https://matrix.example/_matrix/client/r0/sync";
  private static final String ACCESS_TOKEN = "access-token";
  private static final String MATRIX_BASE_URL = "https://matrix.example";
  private static final String MATRIX_ADMIN_TOKEN = "admin-token";
  private static final String MATRIX_USER_TOKEN = "user-token";
  private static final String REGISTER_URL =
      "https://matrix.example.com/_synapse/admin/v1/register";
  private static final String LOGIN_URL = "https://matrix.example.com/_matrix/client/r0/login";
  private static final String REGISTRATION_SECRET = "caritas-registration-secret-2025";

  private MatrixConfig matrixConfig;
  @Mock private RestTemplate restTemplate;
  @Mock private RestTemplate matrixLongPollRestTemplate;
  @Mock private MatrixRoomClient matrixRoomClient;
  @Mock private MatrixMediaClient matrixMediaClient;

  @BeforeEach
  void setUpMatrixConfig() {
    matrixConfig = new MatrixConfig();
    matrixConfig.setApiUrl("https://matrix.example.com");
    matrixConfig.setRegistrationSharedSecret(REGISTRATION_SECRET);
  }

  @Test
  void makeMatrixRequestShouldUseDedicatedLongPollRestTemplate() {
    var responseBody = Map.<String, Object>of("next_batch", "sync-token");
    when(matrixLongPollRestTemplate.exchange(
            eq(SYNC_URL), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(responseBody));
    var service = matrixSynapseService();

    var result = service.makeMatrixRequest(SYNC_URL, "GET", ACCESS_TOKEN, null);

    assertThat(result).isSameAs(responseBody);
    verify(matrixLongPollRestTemplate)
        .exchange(eq(SYNC_URL), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class));
    verifyNoInteractions(restTemplate);
  }

  @Test
  void makeMatrixRequestShouldPassBearerTokenToLongPollRestTemplate() {
    when(matrixLongPollRestTemplate.exchange(
            eq(SYNC_URL), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
    var requestCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    var service = matrixSynapseService();

    service.makeMatrixRequest(SYNC_URL, "GET", ACCESS_TOKEN, null);

    verify(matrixLongPollRestTemplate)
        .exchange(eq(SYNC_URL), eq(HttpMethod.GET), requestCaptor.capture(), eq(Map.class));
    assertThat(requestCaptor.getValue().getHeaders().getFirst("Authorization"))
        .isEqualTo("Bearer " + ACCESS_TOKEN);
  }

  // Regression test for the restored long-poll room sync.
  //
  // MatrixSynapseService.syncRoom builds its URL via MatrixUrlBuilder.buildUrl(...). The "filter"
  // query param is a JSON string ({"room":{"timeline":...}}). MatrixUrlBuilder now expands the path
  // template vars first and then adds the query params with UriUtils.encodeQueryParam +
  // build(true),
  // so the embedded {"room"...} braces are no longer mistaken for URI-template variables. As a
  // result the dedicated long-poll RestTemplate is actually invoked and messages are fetched.
  @Test
  void syncRoomShouldUseDedicatedLongPollRestTemplate() {
    var service = matrixSynapseService();
    var roomId = "!room:example.org";
    matrixConfig.setApiUrl("https://matrix.example");
    var textMessage =
        Map.<String, Object>of(
            "type", "m.room.message", "content", Map.of("msgtype", "m.text", "body", "hello"));
    var timeline = Map.<String, Object>of("events", java.util.List.of(textMessage));
    var roomData = Map.<String, Object>of("timeline", timeline);
    var join = Map.<String, Object>of(roomId, roomData);
    var rooms = Map.<String, Object>of("join", join);
    var responseBody = Map.<String, Object>of("next_batch", "s_token_42", "rooms", rooms);
    when(matrixLongPollRestTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(responseBody));
    var urlCaptor = ArgumentCaptor.forClass(URI.class);

    var result = service.syncRoom(roomId, ACCESS_TOKEN, "alice", 30000);

    verify(matrixLongPollRestTemplate)
        .exchange(urlCaptor.capture(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class));
    assertThat(urlCaptor.getValue().toString()).startsWith(SYNC_URL + "?");
    assertThat(urlCaptor.getValue().toString()).contains("timeout=30000");
    // The JSON filter is URL-encoded (its braces survive as %7B/%7D) and the room id is present.
    assertThat(urlCaptor.getValue().toString()).contains("filter=");
    assertThat(urlCaptor.getValue().toString()).contains("timeline");
    assertThat(urlCaptor.getValue().toString())
        .contains(UriUtils.encodeQueryParam(roomId, StandardCharsets.UTF_8));
    // The parsed result reflects the body: the next_batch token and the single text message.
    assertThat(result).isNotNull();
    assertThat(result).containsEntry("next_batch", "s_token_42");
    @SuppressWarnings("unchecked")
    var messages = (java.util.List<Map<String, Object>>) result.get("messages");
    assertThat(messages).hasSize(1);
    assertThat(messages.get(0)).isEqualTo(textMessage);
    verifyNoInteractions(restTemplate);
  }

  @Test
  void getRoomMessagesShouldUseDedicatedLongPollRestTemplate() {
    var service = matrixSynapseService();
    var roomId = "!room:example.org";
    matrixConfig.setApiUrl("https://matrix.example");
    when(matrixLongPollRestTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("chunk", java.util.List.of())));
    var urlCaptor = ArgumentCaptor.forClass(URI.class);

    var result = service.getRoomMessages(roomId, ACCESS_TOKEN);

    assertThat(result).isNotNull().isEmpty();
    verify(matrixLongPollRestTemplate)
        .exchange(urlCaptor.capture(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class));
    assertThat(urlCaptor.getValue().toString())
        .startsWith(
            "https://matrix.example/_matrix/client/r0/rooms/%21room%3Aexample.org/messages?");
    assertThat(urlCaptor.getValue().toString()).contains("dir=b");
    assertThat(urlCaptor.getValue().toString()).contains("limit=100");
    verifyNoInteractions(restTemplate);
  }

  private static final URI REDACT_URI =
      URI.create(
          "https://matrix.example.com/_synapse/admin/v1/user/%40seeker%3Amatrix.example.com/redact");
  private static final URI REDACT_STATUS_URI =
      URI.create("https://matrix.example.com/_synapse/admin/v1/user/redact_status/r1");

  @Test
  void submitRedactionShouldSendAnExplicitLimitAndReturnTheTaskId() {
    stubAdminLogin();
    var body = ArgumentCaptor.forClass(HttpEntity.class);
    when(restTemplate.exchange(eq(REDACT_URI), eq(HttpMethod.POST), body.capture(), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("redact_id", "r1")));

    assertThat(matrixSynapseService().submitRedaction(MATRIX_USER_ID, List.of("!room:x")))
        .contains("r1");
    @SuppressWarnings("unchecked")
    var sent = (Map<String, Object>) body.getValue().getBody();
    assertThat(sent).containsKey("limit");
  }

  /** Synapse redacts asynchronously: only a completed task without failures counts. */
  @Test
  void redactionStatusShouldTellRunningCompleteAndFailed() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(REDACT_STATUS_URI), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("status", "active")))
        .thenReturn(ResponseEntity.ok(Map.of("status", "complete", "failed_redactions", Map.of())))
        .thenReturn(
            ResponseEntity.ok(
                Map.of("status", "complete", "failed_redactions", Map.of("$e", "error"))));
    var service = matrixSynapseService();

    assertThat(service.redactionStatus("r1"))
        .isEqualTo(MatrixSynapseService.RedactionStatus.RUNNING);
    assertThat(service.redactionStatus("r1"))
        .isEqualTo(MatrixSynapseService.RedactionStatus.COMPLETE);
    assertThat(service.redactionStatus("r1"))
        .isEqualTo(MatrixSynapseService.RedactionStatus.FAILED);
  }

  @Test
  void redactionStatusShouldReportAnUnknownTaskAsFailed() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(REDACT_STATUS_URI), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            new org.springframework.web.client.HttpClientErrorException(HttpStatus.NOT_FOUND));

    assertThat(matrixSynapseService().redactionStatus("r1"))
        .isEqualTo(MatrixSynapseService.RedactionStatus.FAILED);
  }

  /** E2EE rooms carry m.room.encrypted; that is activity as much as a plain message. */
  @Test
  void latestMessageTimestampShouldCountEncryptedMessagesAndFilterOnTheServer() {
    stubAdminLogin();
    var url = ArgumentCaptor.forClass(URI.class);
    when(restTemplate.exchange(
            url.capture(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of(
                    "chunk",
                    List.of(
                        Map.of("type", "m.room.encrypted", "origin_server_ts", 900L),
                        Map.of("type", "m.room.message", "origin_server_ts", 800L)))));

    assertThat(matrixSynapseService().latestMessageTimestamp("!room:x")).isEqualTo(900L);
    assertThat(url.getValue().toString()).contains("filter=").contains("m.room.encrypted");
  }

  @Test
  void latestMessageTimestampShouldBeZeroForARoomWithoutMessages() {
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("chunk", List.of())));

    assertThat(matrixSynapseService().latestMessageTimestamp("!room:x")).isZero();
  }

  /** Events came back but none tells a message time: unknown, never "inactive". */
  @Test
  void latestMessageTimestampShouldThrowWhenEventsCarryNoMessageTime() {
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of("chunk", List.of(Map.of("type", "m.room.member", "origin_server_ts", 1L)))));

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> matrixSynapseService().latestMessageTimestamp("!room:x"))
        .isInstanceOf(MatrixSynapseService.RoomEventUnavailableException.class);
  }

  @Test
  void latestMessageTimestampShouldThrowWhenMatrixCannotTell() {
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> matrixSynapseService().latestMessageTimestamp("!room:x"))
        .isInstanceOf(MatrixSynapseService.RoomEventUnavailableException.class);
  }

  @Test
  void deactivateUserShouldReturnTrueWhenSynapseAdminApiSucceeds() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v1/deactivate/"
                        + "%40seeker%3Amatrix.example.com")),
            eq(HttpMethod.POST),
            any(HttpEntity.class),
            eq(String.class)))
        .thenReturn(ResponseEntity.ok(""));

    assertThat(matrixSynapseService().deactivateUser(MATRIX_USER_ID)).isTrue();
  }

  /** ORISO-Admin#1523: a Matrix user that no longer exists counts as already deleted. */
  @Test
  void deactivateUserShouldReturnTrueWhenSynapseNoLongerKnowsTheUser() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v1/deactivate/"
                        + "%40seeker%3Amatrix.example.com")),
            eq(HttpMethod.POST),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(
            org.springframework.web.client.HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(matrixSynapseService().deactivateUser(MATRIX_USER_ID)).isTrue();
  }

  @Test
  void deactivateUserShouldReturnFalseWhenSynapseReturnsServiceUnavailable() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v1/deactivate/"
                        + "%40seeker%3Amatrix.example.com")),
            eq(HttpMethod.POST),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThat(matrixSynapseService().deactivateUser(MATRIX_USER_ID)).isFalse();
  }

  @Test
  void deactivateUserShouldReturnFalseWhenAdminTokenMissing() {
    matrixConfig.setAdminUsername("");
    matrixConfig.setAdminPassword("");

    assertThat(matrixSynapseService().deactivateUser(MATRIX_USER_ID)).isFalse();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void purgeRoomShouldReturnTrueWhenSynapseAdminApiSucceeds() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class)))
        .thenReturn(ResponseEntity.ok(""));

    assertThat(matrixSynapseService().purgeRoom(MATRIX_ROOM_ID)).isTrue();
  }

  /** #1118: a room Synapse no longer knows is already in the state every caller wants. */
  @Test
  void purgeRoomShouldReturnTrueWhenSynapseNoLongerKnowsTheRoom() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(matrixSynapseService().purgeRoom(MATRIX_ROOM_ID)).isTrue();
  }

  @Test
  void purgeRoomShouldReturnFalseWhenSynapseReturnsServiceUnavailable() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThat(matrixSynapseService().purgeRoom(MATRIX_ROOM_ID)).isFalse();
  }

  /** #1116: a room Synapse no longer knows must be distinguishable from a failed purge. */
  @Test
  void purgeRoomOrConfirmGoneShouldReportAlreadyGoneWhenSynapseReturnsNotFound() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(matrixSynapseService().purgeRoomOrConfirmGone(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomPurgeOutcome.ALREADY_GONE);
    assertThat(matrixSynapseService().purgeRoom(MATRIX_ROOM_ID))
        .as("the boolean form treats a missing room as purged (#1118)")
        .isTrue();
  }

  @Test
  void purgeRoomOrConfirmGoneShouldReportFailedWhenSynapseReturnsServiceUnavailable() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThat(matrixSynapseService().purgeRoomOrConfirmGone(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomPurgeOutcome.FAILED);
  }

  private static final URI ROOM_DELETE_STATUS_URI =
      URI.create(
          "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com/delete_status");

  /**
   * #1117: the v2 room delete only queues the purge. Its status tells when the room is really gone;
   * a finished task wins over a later one still running. Current Synapse (task scheduler) reports
   * scheduled/active, older releases shutting_down/purging.
   */
  @Test
  void roomDeletionStatusShouldTellRunningCompleteAndFailed() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(ROOM_DELETE_STATUS_URI), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("results", List.of(Map.of("status", "scheduled")))))
        .thenReturn(ResponseEntity.ok(Map.of("results", List.of(Map.of("status", "active")))))
        .thenReturn(ResponseEntity.ok(Map.of("results", List.of(Map.of("status", "purging")))))
        .thenReturn(
            ResponseEntity.ok(Map.of("results", List.of(Map.of("status", "shutting_down")))))
        .thenReturn(
            ResponseEntity.ok(
                Map.of(
                    "results", List.of(Map.of("status", "purging"), Map.of("status", "complete")))))
        .thenReturn(ResponseEntity.ok(Map.of("results", List.of(Map.of("status", "failed")))));
    var service = matrixSynapseService();

    assertThat(service.roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.RUNNING);
    assertThat(service.roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.RUNNING);
    assertThat(service.roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.RUNNING);
    assertThat(service.roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.RUNNING);
    assertThat(service.roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.COMPLETE);
    assertThat(service.roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.FAILED);
  }

  /** Synapse answers 404 when it holds no delete task for the room (none, or forgotten). */
  @Test
  void roomDeletionStatusShouldReportNoTaskOnNotFound() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(ROOM_DELETE_STATUS_URI), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(matrixSynapseService().roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.NO_TASK);
  }

  @Test
  void roomDeletionStatusShouldReportUnknownWhenSynapseCannotBeRead() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(ROOM_DELETE_STATUS_URI), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThat(matrixSynapseService().roomDeletionStatus(MATRIX_ROOM_ID))
        .isEqualTo(MatrixSynapseService.RoomDeletionStatus.UNKNOWN);
  }

  @Test
  void isRoomConfirmedGoneShouldBeTrueOnlyWhenSynapseReturnsNotFound() {
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v1/rooms/%21room%3Amatrix.example.com/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(String.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND,
                "Not Found",
                null,
                "{\"errcode\":\"M_NOT_FOUND\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.charset.StandardCharsets.UTF_8))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE))
        .thenReturn(org.springframework.http.ResponseEntity.ok("{\"members\":[]}"));

    assertThat(matrixSynapseService().isRoomConfirmedGone(MATRIX_ROOM_ID)).isTrue();
    // A 404 that does not come from Synapse confirms nothing.
    assertThat(matrixSynapseService().isRoomConfirmedGone(MATRIX_ROOM_ID)).isFalse();
    assertThat(matrixSynapseService().isRoomConfirmedGone(MATRIX_ROOM_ID)).isFalse();
    assertThat(matrixSynapseService().isRoomConfirmedGone(MATRIX_ROOM_ID)).isFalse();
  }

  private void stubAdminLogin() {
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    when(restTemplate.postForEntity(
            eq("https://matrix.example.com/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", ADMIN_TOKEN)));
  }

  @Test
  void loginAsUserShouldEncodeMatrixUserIdOnce() {
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminLogin(expectedUri);
    var service = matrixSynapseService();

    var accessToken = service.loginAsUserAccessToken("@alice:example.org");

    assertThat(accessToken).isEqualTo(MATRIX_USER_TOKEN);
    verify(restTemplate).postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void loginAsUserShouldNotDoubleEncodeMatrixUserId() {
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminLogin(expectedUri);
    var service = matrixSynapseService();

    var accessToken = service.loginAsUserAccessToken("%40alice%3Aexample.org");

    assertThat(accessToken).isEqualTo(MATRIX_USER_TOKEN);
    verify(restTemplate).postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class));
    verify(restTemplate, times(0))
        .postForEntity(
            eq(
                URI.create(
                    MATRIX_BASE_URL + "/_synapse/admin/v1/users/%2540alice%253Aexample.org/login")),
            any(HttpEntity.class),
            eq(Map.class));
  }

  @Test
  void loginUserViaAdminShouldNotDoubleEncodeMatrixUserId() {
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminLogin(expectedUri);
    var service = matrixSynapseService();

    var accessToken = service.loginUserViaAdmin("@alice:example.org");

    assertThat(accessToken).isEqualTo(MATRIX_USER_TOKEN);
    verify(restTemplate).postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class));
    verify(restTemplate, times(0))
        .postForEntity(
            eq(
                URI.create(
                    MATRIX_BASE_URL + "/_synapse/admin/v1/users/%2540alice%253Aexample.org/login")),
            any(HttpEntity.class),
            eq(Map.class));
  }

  @Test
  void banUserFromRoomShouldDelegateToRoomClient() {
    when(matrixRoomClient.banUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, ACCESS_TOKEN))
        .thenReturn(true);
    var service = matrixSynapseService();

    assertThat(service.banUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, ACCESS_TOKEN)).isTrue();
    verify(matrixRoomClient).banUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, ACCESS_TOKEN);
  }

  @Test
  void unbanUserFromRoomShouldDelegateToRoomClient() {
    when(matrixRoomClient.unbanUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, ACCESS_TOKEN))
        .thenReturn(true);
    var service = matrixSynapseService();

    assertThat(service.unbanUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, ACCESS_TOKEN)).isTrue();
    verify(matrixRoomClient).unbanUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, ACCESS_TOKEN);
  }

  @Test
  void createRoomShouldPassConfiguredEncryptionFlagToRoomClient() throws Exception {
    matrixConfig.setEncryptionEnabled(true);
    var expected = ResponseEntity.ok(new MatrixCreateRoomResponseDTO());
    when(matrixRoomClient.createRoom("Room name", "room-alias", ACCESS_TOKEN, true))
        .thenReturn(expected);

    var result = matrixSynapseService().createRoom("Room name", "room-alias", ACCESS_TOKEN);

    assertThat(result).isSameAs(expected);
    verify(matrixRoomClient).createRoom("Room name", "room-alias", ACCESS_TOKEN, true);
  }

  /** A room without its moderation rule is never handed out and must not stay on Synapse. */
  @Test
  void createRoomShouldPurgeARoomWhoseModerationRuleCouldNotBeApplied() throws Exception {
    matrixConfig.setEncryptionEnabled(true);
    var failure =
        new de.caritas.cob.userservice.api.exception.matrix.MatrixRoomRuleException(
            "rule", MATRIX_ROOM_ID);
    when(matrixRoomClient.createRoom("Room name", "room-alias", ACCESS_TOKEN, true))
        .thenThrow(failure);
    stubAdminLogin();
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class)))
        .thenReturn(ResponseEntity.ok(""));

    assertThatThrownBy(
            () -> matrixSynapseService().createRoom("Room name", "room-alias", ACCESS_TOKEN))
        .isSameAs(failure);
    verify(restTemplate)
        .exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/rooms/%21room%3Amatrix.example.com")),
            eq(HttpMethod.DELETE),
            any(HttpEntity.class),
            eq(String.class));
  }

  @Test
  void supportRoomOperationsUseTheCreatorToken() throws Exception {
    var nonce = "6dd98a68-9a75-4182-a83f-0000f5a64aa9";
    when(matrixRoomClient.createSupportRoom("support-local", nonce, ACCESS_TOKEN))
        .thenReturn(MATRIX_ROOM_ID);
    when(matrixRoomClient.verifySupportRoomOrigin(
            MATRIX_ROOM_ID, MATRIX_USER_ID, nonce, ACCESS_TOKEN))
        .thenReturn(true);
    when(matrixRoomClient.ensureSupportRoomModeration(MATRIX_ROOM_ID, ACCESS_TOKEN))
        .thenReturn(true);
    var service = matrixSynapseService();

    assertThat(service.createSupportRoom("support-local", nonce, ACCESS_TOKEN))
        .isEqualTo(MATRIX_ROOM_ID);
    assertThat(service.verifySupportRoomOrigin(MATRIX_ROOM_ID, MATRIX_USER_ID, nonce, ACCESS_TOKEN))
        .isTrue();
    assertThat(service.ensureSupportRoomModeration(MATRIX_ROOM_ID, ACCESS_TOKEN)).isTrue();
  }

  @Test
  void banUserFromRoomAsModeratorShouldMintModeratorTokenAndBan() {
    var moderatorId = "@moderator:example.org";
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40moderator%3Aexample.org/login");
    stubAdminLogin(expectedUri);
    when(matrixRoomClient.banUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, MATRIX_USER_TOKEN))
        .thenReturn(true);
    var service = matrixSynapseService();

    assertThat(service.banUserFromRoomAsModerator(MATRIX_ROOM_ID, MATRIX_USER_ID, moderatorId))
        .isTrue();
    verify(matrixRoomClient).banUserFromRoom(MATRIX_ROOM_ID, MATRIX_USER_ID, MATRIX_USER_TOKEN);
  }

  @Test
  void banUserFromRoomAsModeratorShouldReturnFalse_WhenModeratorTokenCannotBeMinted() {
    var service = matrixSynapseService();
    // No admin credentials configured -> admin token unavailable -> impersonation fails.
    assertThat(
            service.banUserFromRoomAsModerator(
                MATRIX_ROOM_ID, MATRIX_USER_ID, "@moderator:example.org"))
        .isFalse();
    verifyNoInteractions(matrixRoomClient);
  }

  private void stubAdminLogin(URI expectedLoginAsUserUri) {
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(
            eq(expectedLoginAsUserUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_USER_TOKEN)));
  }

  private void stubAdminPasswordLoginOnly() {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    when(restTemplate.postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_ADMIN_TOKEN)));
  }

  // findUserId

  @Test
  void findUserIdShouldAnswerTheIdForAnActiveHomeserverAccount() {
    stubAdminUserLookup(Map.of("deactivated", false));

    assertThat(matrixSynapseService().findUserId("anna.beispiel"))
        .isEqualTo("@anna.beispiel:matrix.example.com");
  }

  @Test
  void findUserIdShouldAnswerNullForADeactivatedHomeserverAccount() {
    // Synapse answers 200 for a deactivated user, so "the homeserver knows this localpart" is not
    // the same question as "this account can be used". Offering a deactivated id for adoption
    // would produce a consultant that reads PROVISIONED here and is refused by the homeserver -
    // the state the repair exists to remove, manufactured by the repair.
    stubAdminUserLookup(Map.of("deactivated", true));

    assertThat(matrixSynapseService().findUserId("anna.beispiel")).isNull();
  }

  @Test
  void findUserIdShouldAnswerNullWhenTheHomeserverDoesNotKnowTheLocalpart() {
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", null, new byte[0], StandardCharsets.UTF_8));

    assertThat(matrixSynapseService().findUserId("anna.beispiel")).isNull();
  }

  private void stubAdminUserLookup(Map<String, Object> body) {
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(body));
  }

  @Test
  void isExpiredShouldTreatEntryAsExpiredOnlyOnceNowReachesExpiry() {
    assertThat(MatrixSynapseService.isExpired(1000L, 999L)).isFalse();
    assertThat(MatrixSynapseService.isExpired(1000L, 1000L)).isTrue();
    assertThat(MatrixSynapseService.isExpired(1000L, 1001L)).isTrue();
  }

  @Test
  void loginUserShouldServeAccessTokenFromCacheWhileWithinTtl() {
    var clock = new AtomicLong(0L);
    var service = matrixSynapseServiceWithClock(clock::get);
    stubPasswordLogin("fresh-token");

    var first = service.loginUser("alice", "secret");
    // Advance well within the 50-minute TTL: still a cache hit, no second HTTP login.
    clock.set(10 * 60 * 1000L);
    var second = service.loginUser("alice", "secret");

    assertThat(first).isEqualTo("fresh-token");
    assertThat(second).isEqualTo("fresh-token");
    verify(restTemplate, times(1))
        .postForEntity(
            eq("https://matrix.example/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class));
  }

  @Test
  void loginUserShouldNotServeExpiredAccessTokenAndFetchesAFreshOne() {
    var clock = new AtomicLong(0L);
    var service = matrixSynapseServiceWithClock(clock::get);
    // First login caches "stale-token"; after TTL elapses, a second login must fetch "fresh-token".
    when(restTemplate.postForEntity(
            eq("https://matrix.example/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "stale-token")))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "fresh-token")));
    matrixConfig.setApiUrl("https://matrix.example");

    var stale = service.loginUser("alice", "secret");
    // Jump just past the 50-minute TTL so the cached entry is expired on the next read.
    clock.set(50 * 60 * 1000L + 1L);
    var fresh = service.loginUser("alice", "secret");

    assertThat(stale).isEqualTo("stale-token");
    assertThat(fresh)
        .as("expired cache entry must not be served; a fresh token is fetched")
        .isEqualTo("fresh-token");
    verify(restTemplate, times(2))
        .postForEntity(
            eq("https://matrix.example/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class));
  }

  private void stubPasswordLogin(String accessToken) {
    matrixConfig.setApiUrl("https://matrix.example");
    when(restTemplate.postForEntity(
            eq("https://matrix.example/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", accessToken)));
  }

  private MatrixSynapseService matrixSynapseServiceWithClock(LongSupplier nowSupplier) {
    return new MatrixSynapseService(
        matrixConfig,
        restTemplate,
        matrixLongPollRestTemplate,
        matrixRoomClient,
        matrixMediaClient,
        REDACTOR,
        nowSupplier);
  }

  // findJoinedRoomsForMatrixUser: a lookup that can tell "no rooms" from "could not ask"

  @Test
  void findJoinedRoomsForMatrixUser_returnsTheRoomsTheUserSitsIn() {
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn("user-token").when(service).loginAsUserAccessToken(MATRIX_USER_ID);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("joined_rooms", List.of("!a:x", "!b:x"))));

    assertThat(service.findJoinedRoomsForMatrixUser(MATRIX_USER_ID))
        .contains(List.of("!a:x", "!b:x"));
  }

  @Test
  void findJoinedRoomsForMatrixUser_aUserInNoRoomIsAnEmptyListNotAFailure() {
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn("user-token").when(service).loginAsUserAccessToken(MATRIX_USER_ID);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("joined_rooms", List.of())));

    assertThat(service.findJoinedRoomsForMatrixUser(MATRIX_USER_ID)).contains(List.of());
  }

  @Test
  void findJoinedRoomsForMatrixUser_isEmptyWhenNoTokenCouldBeCreated() {
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn(null).when(service).loginAsUserAccessToken(MATRIX_USER_ID);

    assertThat(service.findJoinedRoomsForMatrixUser(MATRIX_USER_ID)).isEmpty();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void findJoinedRoomsForMatrixUser_isEmptyWhenTheServerFailsOrAnswersWithoutTheList() {
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn("user-token").when(service).loginAsUserAccessToken(MATRIX_USER_ID);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY))
        .thenReturn(ResponseEntity.ok(Map.of()));

    assertThat(service.findJoinedRoomsForMatrixUser(MATRIX_USER_ID)).isEmpty();
    assertThat(service.findJoinedRoomsForMatrixUser(MATRIX_USER_ID)).isEmpty();
  }

  private MatrixSynapseService matrixSynapseService() {
    return new MatrixSynapseService(
        matrixConfig,
        restTemplate,
        matrixLongPollRestTemplate,
        matrixRoomClient,
        matrixMediaClient,
        REDACTOR);
  }

  /**
   * The adapter must never put a plain username in an exception message, so the assertions below
   * name the pseudonym this redactor produces rather than the name they used to name.
   */
  private static final MatrixIdentifierRedactor REDACTOR =
      MatrixIdentifierRedactor.withKey("test-secret");

  private static String pseudonymOfNewUser() {
    return REDACTOR.pseudonym("newuser");
  }

  // createUser

  @Test
  void createUser_success_buildsRegistrationRequestWithNonceAndMac() throws Exception {
    // New platform users must be registered in Synapse with a signed nonce/MAC pair.
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenReturn(ResponseEntity.ok("{\"nonce\":\"nonce-abc\"}"));
    var responseBody = new MatrixCreateUserResponseDTO();
    responseBody.setUserId("@newuser:matrix.example.com");
    var createCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    when(restTemplate.postForEntity(
            eq(REGISTER_URL), createCaptor.capture(), eq(MatrixCreateUserResponseDTO.class)))
        .thenReturn(ResponseEntity.ok(responseBody));

    var response = matrixSynapseService().createUser("newuser", "secret", "New User");

    assertThat(response.getBody().getUserId()).isEqualTo("@newuser:matrix.example.com");
    @SuppressWarnings("unchecked")
    var body = (MatrixCreateUserRequestDTO) createCaptor.getValue().getBody();
    assertThat(body.getUsername()).isEqualTo("newuser");
    assertThat(body.getPassword()).isEqualTo("secret");
    assertThat(body.getDisplayName()).isEqualTo("New User");
    assertThat(body.isAdmin()).isFalse();
    assertThat(body.getNonce()).isEqualTo("nonce-abc");
    assertThat(body.getMac()).isNotBlank();
    assertThat(createCaptor.getValue().getHeaders().getFirst("Authorization"))
        .isEqualTo("Bearer " + REGISTRATION_SECRET);
  }

  @Test
  void createUser_missingNonce_throwsMatrixCreateUserException() {
    // Registration cannot proceed without a Synapse-issued nonce.
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenReturn(ResponseEntity.ok("{\"status\":\"ok\"}"));

    assertThatThrownBy(() -> matrixSynapseService().createUser("newuser", "secret", "New User"))
        .isInstanceOf(MatrixCreateUserException.class)
        .hasMessage("Could not create user (" + pseudonymOfNewUser() + ") in Matrix")
        .hasMessageNotContaining("newuser");
  }

  @Test
  void createUser_httpClientError_throwsMatrixCreateUserException() {
    // Synapse rejection must surface as a typed registration failure for callers.
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenReturn(ResponseEntity.ok("{\"nonce\":\"nonce-abc\"}"));
    when(restTemplate.postForEntity(
            eq(REGISTER_URL), any(HttpEntity.class), eq(MatrixCreateUserResponseDTO.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.CONFLICT,
                "Conflict",
                null,
                "{\"error\":\"user exists\"}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThatThrownBy(() -> matrixSynapseService().createUser("newuser", "secret", "New User"))
        .isInstanceOf(MatrixCreateUserException.class)
        .hasMessageContaining("Could not create user (" + pseudonymOfNewUser() + ") in Matrix")
        .hasMessageNotContaining("newuser");
  }

  @Test
  void createUser_reactivatesDeactivatedSynapseIdentityWhenLocalpartIsStillReserved()
      throws Exception {
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenReturn(ResponseEntity.ok("{\"nonce\":\"nonce-abc\"}"));
    when(restTemplate.postForEntity(
            eq(REGISTER_URL), any(HttpEntity.class), eq(MatrixCreateUserResponseDTO.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST,
                "Bad Request",
                null,
                "{\"errcode\":\"M_USER_IN_USE\",\"error\":\"User ID already taken.\"}"
                    .getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/users/"
                        + "%40newuser%3Amatrix.example.com")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("deactivated", true, "erased", false)));
    var updateCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    when(restTemplate.exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/users/"
                        + "%40newuser%3Amatrix.example.com")),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));

    var response = matrixSynapseService().createUser("newuser", "new-secret", "New User");

    assertThat(response.getBody().getUserId()).isEqualTo("@newuser:matrix.example.com");
    verify(restTemplate, times(1))
        .exchange(
            eq(
                URI.create(
                    "https://matrix.example.com/_synapse/admin/v2/users/"
                        + "%40newuser%3Amatrix.example.com")),
            eq(HttpMethod.PUT),
            updateCaptor.capture(),
            eq(Map.class));
    assertThat(updateCaptor.getValue().getHeaders().getFirst("Authorization"))
        .isEqualTo("Bearer " + ADMIN_TOKEN);
    // One request: Synapse refuses to reactivate a password account without a password, and the
    // display name must not trail the reactivation (ORISO-UserService#1203).
    assertThat(updateCaptor.getValue().getBody())
        .isEqualTo(
            Map.of(
                "deactivated",
                false,
                "password",
                "new-secret",
                "logout_devices",
                false,
                "displayname",
                "New User"));
  }

  @Test
  void readDisplayName_returnsTheProfileNameAndNullForAnUnknownAccount() {
    // ORISO-UserService#1203: the reconciliation reads the profile before it rewrites anything.
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    var known =
        URI.create(
            "https://matrix.example.com/_synapse/admin/v2/users/%40known%3Amatrix.example.com");
    var unknown =
        URI.create(
            "https://matrix.example.com/_synapse/admin/v2/users/%40unknown%3Amatrix.example.com");
    when(restTemplate.exchange(eq(known), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("displayname", "known.user")));
    when(restTemplate.exchange(
            eq(unknown), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND,
                "Not Found",
                null,
                "{\"errcode\":\"M_NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThat(matrixSynapseService().readDisplayName("@known:matrix.example.com"))
        .isEqualTo("known.user");
    assertThat(matrixSynapseService().readDisplayName("@unknown:matrix.example.com")).isNull();
  }

  @Test
  void readDisplayName_failsInsteadOfAnsweringNoName_whenTheHomeserverCannotAnswer() {
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpServerErrorException.create(
                HttpStatus.BAD_GATEWAY, "Bad Gateway", null, new byte[0], StandardCharsets.UTF_8));

    assertThatThrownBy(() -> matrixSynapseService().readDisplayName("@known:matrix.example.com"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining("known");
  }

  @Test
  void readDisplayName_failsOnA404ThatIsNotSynapsesUnknownUser() {
    // A wrong API path or a proxy route also answers 404. Reading that as "no such account" would
    // let the reconciliation report every legacy real-name profile as clean.
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", null, new byte[0], StandardCharsets.UTF_8));

    assertThatThrownBy(() -> matrixSynapseService().readDisplayName("@known:matrix.example.com"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining("known");
  }

  @Test
  void readDisplayName_dropsARejectedAdminToken_soTheNextReadLogsInAgain() {
    matrixConfig.setServerName("matrix.example.com");
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED))
        .thenReturn(ResponseEntity.ok(Map.of("displayname", "known.user")));
    var service = matrixSynapseService();

    assertThatThrownBy(() -> service.readDisplayName("@known:matrix.example.com"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(service.readDisplayName("@known:matrix.example.com")).isEqualTo("known.user");

    verify(restTemplate, times(2))
        .postForEntity(
            eq("https://matrix.example.com/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class));
  }

  @Test
  void createUserIdWithoutReactivation_refusesAReservedLocalpartInsteadOfReactivatingIt() {
    // The repair path mints for a consultant that already exists in MariaDB. A localpart is
    // unique only at a point in time: a soft-deleted colleague frees their username while the
    // homeserver still holds their deactivated account. Reactivating it here would attach that
    // colleague's rooms and history to somebody else.
    var adminUser =
        URI.create(
            "https://matrix.example.com/_synapse/admin/v2/users/%40newuser%3Amatrix.example.com");
    matrixConfig.setServerName("matrix.example.com");
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    // Lenient, because the assertion is that none of this traffic happens. Stub it anyway: without
    // it the refusal would prove nothing, since reactivateDeletedUser already gives up on a
    // missing admin token long before the PUT.
    lenient()
        .when(
            restTemplate.postForEntity(
                eq("https://matrix.example.com/_matrix/client/r0/login"),
                any(HttpEntity.class),
                eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", ADMIN_TOKEN)));
    lenient()
        .when(
            restTemplate.exchange(
                eq(adminUser), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        // Eligible for reactivation, so an accidentally enabled reactivation would reach the PUT.
        .thenReturn(ResponseEntity.ok(Map.of("deactivated", true, "erased", false)));
    lenient()
        .when(
            restTemplate.exchange(
                eq(adminUser), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenReturn(ResponseEntity.ok("{\"nonce\":\"nonce-abc\"}"));
    when(restTemplate.postForEntity(
            eq(REGISTER_URL), any(HttpEntity.class), eq(MatrixCreateUserResponseDTO.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST,
                "Bad Request",
                null,
                "{\"errcode\":\"M_USER_IN_USE\",\"error\":\"User ID already taken.\"}"
                    .getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThatThrownBy(
            () ->
                matrixSynapseService()
                    .createUserIdWithoutReactivation("newuser", "new-secret", "New User"))
        .isInstanceOf(MatrixCreateUserException.class);

    // No admin PUT at all: neither the reactivation nor the password reset that follows it.
    verify(restTemplate, never())
        .exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void createUser_unexpectedError_throwsMatrixCreateUserException() {
    // Network failures during registration must not leak as unchecked exceptions.
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenThrow(new RuntimeException("connection reset"));

    assertThatThrownBy(() -> matrixSynapseService().createUser("newuser", "secret", "New User"))
        .isInstanceOf(MatrixCreateUserException.class)
        .hasMessage("Could not create user (" + pseudonymOfNewUser() + ") in Matrix")
        .hasMessageNotContaining("newuser");
  }

  // getAdminToken / getAdminAccessToken

  @Test
  void getAdminToken_createsAdminUserWhenInitialLoginFails() {
    // First deployment auto-provisions the technical admin account when login fails.
    matrixConfig.setAdminUsername("sysadmin");
    matrixConfig.setAdminPassword("admin-pass");
    when(restTemplate.postForEntity(eq(LOGIN_URL), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", ADMIN_TOKEN)));
    when(restTemplate.getForEntity(REGISTER_URL, String.class))
        .thenReturn(ResponseEntity.ok("{\"nonce\":\"admin-nonce\"}"));
    var adminCreateCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    when(restTemplate.postForEntity(
            eq(REGISTER_URL), adminCreateCaptor.capture(), eq(MatrixCreateUserResponseDTO.class)))
        .thenReturn(ResponseEntity.ok(new MatrixCreateUserResponseDTO()));

    assertThat(matrixSynapseService().getAdminToken()).isEqualTo(ADMIN_TOKEN);

    @SuppressWarnings("unchecked")
    var adminBody = (MatrixCreateUserRequestDTO) adminCreateCaptor.getValue().getBody();
    assertThat(adminBody.isAdmin()).isTrue();
    assertThat(adminBody.getUsername()).isEqualTo("sysadmin");
  }

  @Test
  void getAdminToken_reusesCachedTokenWithinFiftyMinuteWindow() {
    // Repeated admin operations must not re-login on every call within the token TTL.
    var clock = new AtomicLong(0L);
    var service = matrixSynapseServiceWithClock(clock::get);
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    when(restTemplate.postForEntity(eq(LOGIN_URL), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", ADMIN_TOKEN)));

    assertThat(service.getAdminToken()).isEqualTo(ADMIN_TOKEN);
    clock.set(30 * 60 * 1000L);
    assertThat(service.getAdminToken()).isEqualTo(ADMIN_TOKEN);

    verify(restTemplate, times(1))
        .postForEntity(eq(LOGIN_URL), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void getAdminToken_returnsNullWhenCredentialsNotConfigured() {
    // Missing admin credentials must disable privileged Synapse calls instead of failing hard.
    matrixConfig.setAdminUsername(null);
    matrixConfig.setAdminPassword(null);

    assertThat(matrixSynapseService().getAdminToken()).isNull();
    verifyNoInteractions(restTemplate);
  }

  // loginAsUser / loginAsUserAccessToken

  @Test
  void loginAsUser_blankMatrixUserId_returnsNullWithoutCallingSynapse() {
    // Impersonation requires a valid Matrix user id; blank ids are rejected early.
    assertThat(matrixSynapseService().loginAsUser("  ", 60_000L)).isNull();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void loginAsUser_validForMs_includesValidityInRequestBody() {
    // Short-lived browser tokens must tell Synapse when the impersonation expires.
    var service = matrixSynapseService();
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    var bodyCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    long beforeCall = System.currentTimeMillis();

    service.loginAsUser("@alice:example.org", 120_000L);

    verify(restTemplate).postForEntity(eq(expectedUri), bodyCaptor.capture(), eq(Map.class));
    @SuppressWarnings("unchecked")
    var body = (Map<String, Object>) bodyCaptor.getValue().getBody();
    assertThat(body).containsKey("valid_until_ms");
    assertThat((Long) body.get("valid_until_ms"))
        .isBetween(beforeCall + 120_000L, beforeCall + 120_000L + 5_000L);
  }

  @Test
  void loginAsUserAccessToken_reusesTheTokenUntilShortlyBeforeSynapseExpiresIt() {
    // Every Synapse admin login writes an access_tokens row that is never removed; an active
    // counsellor caused ~50 logins per minute on Dev before the token was reused.
    var now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
    var service = matrixSynapseServiceWithClock(now::get);
    var loginUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(loginUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "alice-1")))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "alice-2")));

    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isEqualTo("alice-1");
    now.addAndGet(7 * 60 * 1000L);
    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isEqualTo("alice-1");
    verify(restTemplate, org.mockito.Mockito.times(1))
        .postForEntity(eq(loginUri), any(HttpEntity.class), eq(Map.class));

    // 10-minute Synapse validity minus the 2-minute margin: a fresh token after 8 minutes.
    now.addAndGet(60 * 1000L);
    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isEqualTo("alice-2");
    verify(restTemplate, org.mockito.Mockito.times(2))
        .postForEntity(eq(loginUri), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void loginAsUserAccessToken_isNotCachedWhenSynapseAnswersWithoutAToken() {
    var service = matrixSynapseService();
    var loginUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(loginUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "alice-1")));

    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isNull();
    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isEqualTo("alice-1");
  }

  @Test
  void evictUserAccessTokens_forcesAFreshImpersonationLogin() {
    var service = matrixSynapseService();
    var loginUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(loginUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "alice-1")))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "alice-2")));

    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isEqualTo("alice-1");
    service.evictUserAccessTokens("@alice:example.org");
    assertThat(service.loginAsUserAccessToken("@alice:example.org")).isEqualTo("alice-2");
  }

  @Test
  void adminPasswordLogin_sendsAStableDeviceIdSoSynapseDoesNotCreateADevicePerLogin() {
    // Without device_id Synapse created a new device for the technical admin on every
    // 50-minute token refresh (311 devices on Dev).
    var loginUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(loginUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "alice-1")));
    var loginCaptor = ArgumentCaptor.forClass(HttpEntity.class);

    matrixSynapseService().loginAsUserAccessToken("@alice:example.org");

    verify(restTemplate)
        .postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), loginCaptor.capture(), eq(Map.class));
    var login = (MatrixLoginRequestDTO) loginCaptor.getValue().getBody();
    assertThat(login.getDeviceId())
        .isEqualTo(MatrixSynapseService.adminDeviceId())
        .startsWith(MatrixSynapseService.ADMIN_DEVICE_ID_PREFIX)
        .matches("[A-Za-z0-9._=-]{1,255}");
  }

  @Test
  void loginAsUser_httpClientError_returnsNull() {
    // Impersonation failures must degrade gracefully for the messaging UI.
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.FORBIDDEN,
                "Forbidden",
                null,
                "{}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThat(matrixSynapseService().loginAsUser("@alice:example.org", 60_000L)).isNull();
  }

  @Test
  void loginAsUserAccessToken_nullResponse_returnsNull() {
    // Callers expect null when Synapse returns no impersonation payload.
    matrixConfig.setAdminUsername(null);
    matrixConfig.setAdminPassword(null);

    assertThat(matrixSynapseService().loginAsUserAccessToken("@alice:example.org")).isNull();
  }

  @Test
  void loginAsUserAccessToken_missingAccessToken_returnsNull() {
    // A login-as-user response without access_token must not be treated as success.
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("user_id", "@alice:example.org")));

    assertThat(matrixSynapseService().loginAsUserAccessToken("@alice:example.org")).isNull();
  }

  @Test
  void loginBrowserDevice_usesInteractiveAuthPasswordWithoutLoggingOutExistingDevices() {
    // Browser E2EE requires a normal Matrix login whose access token is bound to a real device.
    // The interactive-auth password must never become an application credential or invalidate
    // another
    // browser's encryption keys.
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    var updateUri = URI.create(MATRIX_BASE_URL + "/_synapse/admin/v2/users/%40alice%3Aexample.org");
    when(restTemplate.exchange(
            eq(updateUri), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
    when(restTemplate.postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_ADMIN_TOKEN)))
        // First browser login of this user: the credential is not set yet.
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", null, null, null))
        .thenReturn(
            ResponseEntity.ok(
                Map.of(
                    "access_token", "browser-token",
                    "user_id", "@alice:example.org",
                    "device_id", "ORISO_WEB_DEVICE_ONE")));
    var updateRequest = ArgumentCaptor.forClass(HttpEntity.class);
    var loginRequest = ArgumentCaptor.forClass(HttpEntity.class);

    var result =
        matrixSynapseService().loginBrowserDevice("@alice:example.org", "ORISO_WEB_DEVICE_ONE");

    assertThat(result)
        .containsEntry("access_token", "browser-token")
        .containsEntry("device_id", "ORISO_WEB_DEVICE_ONE");
    verify(restTemplate)
        .exchange(eq(updateUri), eq(HttpMethod.PUT), updateRequest.capture(), eq(Map.class));
    var updateBody = (MatrixPasswordUpdateRequestDTO) updateRequest.getValue().getBody();
    assertThat(updateBody.isLogoutDevices()).isFalse();
    assertThat(updateBody.getPassword()).hasSizeGreaterThanOrEqualTo(32);

    verify(restTemplate, times(3))
        .postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"),
            loginRequest.capture(),
            eq(Map.class));
    var browserLoginBody = (MatrixLoginRequestDTO) loginRequest.getAllValues().get(2).getBody();
    assertThat(browserLoginBody.getType()).isEqualTo("m.login.password");
    assertThat(browserLoginBody.getUser()).isEqualTo("@alice:example.org");
    assertThat(browserLoginBody.getDeviceId()).isEqualTo("ORISO_WEB_DEVICE_ONE");
    assertThat(browserLoginBody.getInitialDeviceDisplayName()).isEqualTo("ORISO Web");
    assertThat(browserLoginBody.getPassword()).isEqualTo(updateBody.getPassword());
    assertThat(result.get("interactive_auth_password")).isEqualTo(updateBody.getPassword());
  }

  @Test
  void loginBrowserDevice_reusesTheSetCredentialWithoutAPasswordWrite() {
    // ORISO-Frontend#2272: the password write is a bcrypt hash on Synapse, up to 2.9 s on Dev.
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    when(restTemplate.postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_ADMIN_TOKEN)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of("access_token", "browser-token", "device_id", "ORISO_WEB_DEVICE_ONE")));

    assertThat(
            matrixSynapseService().loginBrowserDevice("@alice:example.org", "ORISO_WEB_DEVICE_ONE"))
        .containsEntry("access_token", "browser-token");
    verify(restTemplate, never())
        .exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "M_FORBIDDEN,M_FORBIDDEN",
    "M_PRIVATE_VALUE,unknown"
  })
  void loginBrowserDevice_logsKnownMatrixCodeWithoutResponseDetails(
      String upstreamCode, String expectedCode) {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    var responseBody = "{\"errcode\":\"" + upstreamCode + "\",\"error\":\"PRIVATE_RESPONSE_TEXT\"}";
    when(restTemplate.postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_ADMIN_TOKEN)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.FORBIDDEN,
                "Forbidden",
                null,
                responseBody.getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(MatrixSynapseService.class);
    var appender =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      assertThat(matrixSynapseService().loginBrowserDevice(MATRIX_USER_ID, "ORISO_WEB_DEVICE_ONE"))
          .isNull();
      assertThat(appender.list)
          .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
          .anySatisfy(message -> assertThat(message).contains("403", "errcode=" + expectedCode))
          .noneSatisfy(
              message ->
                  assertThat(message)
                      .containsAnyOf("PRIVATE_RESPONSE_TEXT", "M_PRIVATE_VALUE", MATRIX_USER_ID));
      assertThat(appender.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void loginBrowserDevice_rejectsUnsafeDeviceIdWithoutCallingSynapse() {
    assertThat(matrixSynapseService().loginBrowserDevice("@alice:example.org", "bad/device"))
        .isNull();

    verifyNoInteractions(restTemplate);
  }

  @Test
  void loginBrowserDevice_serializesPasswordRotationAndLoginForTheSameUser() throws Exception {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    var service = matrixSynapseService();
    ReflectionTestUtils.setField(service, "cachedAdminToken", MATRIX_ADMIN_TOKEN);
    ReflectionTestUtils.setField(service, "adminTokenExpiry", Long.MAX_VALUE);
    var updateUri = URI.create(MATRIX_BASE_URL + "/_synapse/admin/v2/users/%40alice%3Aexample.org");
    var updateCalls = new AtomicInteger();
    var loginCalls = new AtomicInteger();
    var firstLoginEntered = new CountDownLatch(1);
    var releaseFirstLogin = new CountDownLatch(1);
    var secondUpdateEntered = new CountDownLatch(1);
    when(restTemplate.exchange(
            eq(updateUri), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenAnswer(
            invocation -> {
              if (updateCalls.incrementAndGet() == 2) {
                secondUpdateEntered.countDown();
              }
              return ResponseEntity.ok(Map.of());
            });
    when(restTemplate.postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class)))
        .thenAnswer(
            invocation -> {
              // Each request's first attempt meets a not yet set credential, so both rotate it.
              if (loginCalls.incrementAndGet() % 2 == 1) {
                throw HttpClientErrorException.create(
                    HttpStatus.FORBIDDEN, "Forbidden", null, null, null);
              }
              if (firstLoginEntered.getCount() > 0) {
                firstLoginEntered.countDown();
                releaseFirstLogin.await(2, TimeUnit.SECONDS);
              }
              return ResponseEntity.ok(
                  Map.of(
                      "access_token", "browser-token",
                      "device_id", "ORISO_WEB_DEVICE"));
            });

    var executor = Executors.newFixedThreadPool(2);
    try {
      var first =
          executor.submit(
              () -> service.loginBrowserDevice("@alice:example.org", "ORISO_WEB_DEVICE_ONE"));
      assertThat(firstLoginEntered.await(2, TimeUnit.SECONDS)).isTrue();
      var second =
          executor.submit(
              () -> service.loginBrowserDevice("@alice:example.org", "ORISO_WEB_DEVICE_TWO"));

      assertThat(secondUpdateEntered.await(200, TimeUnit.MILLISECONDS))
          .as("the second password rotation must wait until the first login completes")
          .isFalse();

      releaseFirstLogin.countDown();
      assertThat(first.get(2, TimeUnit.SECONDS)).isNotNull();
      assertThat(second.get(2, TimeUnit.SECONDS)).isNotNull();
    } finally {
      releaseFirstLogin.countDown();
      executor.shutdownNow();
    }
  }

  // updateUserDisplayName

  @Test
  void updateUserDisplayName_success_returnsTrue() {
    // Consultant display names shown in Matrix must be updatable via the admin API.
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/_synapse/admin/v2/users/")),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(String.class)))
        .thenReturn(ResponseEntity.ok(""));

    assertThat(matrixSynapseService().updateUserDisplayName(MATRIX_USER_ID, "Seeker")).isTrue();
  }

  @Test
  void updateUserDisplayName_noAdminToken_returnsFalse() {
    // Display-name updates are skipped when privileged Synapse access is unavailable.
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().updateUserDisplayName(MATRIX_USER_ID, "Seeker")).isFalse();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void updateUserDisplayName_exception_returnsFalse() {
    // Display-name sync is best-effort and must not break account flows.
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(String.class)))
        .thenThrow(new RuntimeException("synapse down"));

    assertThat(matrixSynapseService().updateUserDisplayName(MATRIX_USER_ID, "Seeker")).isFalse();
  }

  // getRoomMembers

  @Test
  void getRoomHistoryVisibility_readsTheLatestHistoryEventOfTheRoomState() {
    // Invitations into a running internal chat need the room's history policy (#1580).
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of(
                    "state",
                    List.of(
                        Map.of("type", "m.room.create", "content", Map.of()),
                        Map.of(
                            "type",
                            "m.room.history_visibility",
                            "content",
                            Map.of("history_visibility", "joined"))))));

    assertThat(matrixSynapseService().getRoomHistoryVisibility(MATRIX_ROOM_ID)).contains("joined");
  }

  @Test
  void getRoomHistoryVisibility_withoutTheEvent_isTheMatrixDefaultShared() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("state", List.of())));

    assertThat(matrixSynapseService().getRoomHistoryVisibility(MATRIX_ROOM_ID)).contains("shared");
  }

  @Test
  void getRoomHistoryVisibility_noAdminToken_isUnknown() {
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().getRoomHistoryVisibility(MATRIX_ROOM_ID)).isEmpty();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void isRoomEncrypted_Should_BeTrue_When_TheRoomHasAMegolmEncryptionEvent() {
    // ORISO-Frontend#2252: "history from join" for a 1:1 invitation rests on Megolm.
    stubAdminLogin();
    stubRoomState(
        List.of(
            Map.of("type", "m.room.create", "content", Map.of()),
            Map.of(
                "type",
                "m.room.encryption",
                "state_key",
                "",
                "content",
                Map.of("algorithm", "m.megolm.v1.aes-sha2"))));

    assertThat(matrixSynapseService().isRoomEncrypted(MATRIX_ROOM_ID)).contains(true);
  }

  @Test
  void isRoomEncrypted_Should_BeFalse_When_OnlyANonCanonicalEncryptionEventExists() {
    // Matrix keeps the room's encryption under the empty state key; any other key is a lookalike.
    stubAdminLogin();
    stubRoomState(
        List.of(
            Map.of("type", "m.room.create", "content", Map.of()),
            Map.of(
                "type",
                "m.room.encryption",
                "state_key",
                "other",
                "content",
                Map.of("algorithm", "m.megolm.v1.aes-sha2"))));

    assertThat(matrixSynapseService().isRoomEncrypted(MATRIX_ROOM_ID)).contains(false);
  }

  @Test
  void isRoomEncrypted_Should_BeFalse_When_TheRoomHasNoEncryptionEvent() {
    stubAdminLogin();
    stubRoomState(List.of(Map.of("type", "m.room.create", "content", Map.of())));

    assertThat(matrixSynapseService().isRoomEncrypted(MATRIX_ROOM_ID)).contains(false);
  }

  @Test
  void isRoomEncrypted_Should_BeUnknown_When_TheStateCannotBeRead() {
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().isRoomEncrypted(MATRIX_ROOM_ID)).isEmpty();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void isOutOfRoom_Should_BeTrue_When_ThePersonHasNoMembershipEventOrLeft() {
    // ORISO-Frontend#2252: a refused join never reached the room; the sweep may count it done.
    stubAdminLogin();
    stubRoomState(
        List.of(
            Map.of("type", "m.room.create", "content", Map.of()),
            Map.of(
                "type",
                "m.room.member",
                "state_key",
                "@left:example",
                "content",
                Map.of("membership", "leave"))));

    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@never:example")).contains(true);
    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@left:example")).contains(true);
  }

  @Test
  void isOutOfRoom_Should_BeFalse_When_ThePersonIsInvitedOrJoined() {
    stubAdminLogin();
    stubRoomState(
        List.of(
            Map.of(
                "type",
                "m.room.member",
                "state_key",
                "@guest:example",
                "content",
                Map.of("membership", "invite"))));

    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@guest:example"))
        .contains(false);
  }

  @Test
  void isOutOfRoom_Should_BeUnknown_When_TheStateCannotBeRead() {
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@guest:example")).isEmpty();
  }

  @Test
  void isOutOfRoomRequiresAMatrixNotFoundResponseToConfirmAMissingRoom() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND,
                "Not Found",
                null,
                "{\"errcode\":\"M_NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@guest:example")).contains(true);
    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@guest:example")).isEmpty();
  }

  /** #1850: an invitee can still join and read, so invited counts as a member here. */
  @Test
  void findActiveRoomMembersReturnsJoinedAndInvitedMembersOnly() {
    stubAdminLogin();
    stubRoomState(
        List.of(
            Map.of("type", "m.room.create", "content", Map.of()),
            memberEvent("@joined:example", "join"),
            memberEvent("@invited:example", "invite"),
            memberEvent("@left:example", "leave"),
            memberEvent("@banned:example", "ban")));

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID))
        .contains(java.util.Set.of("@joined:example", "@invited:example"));
  }

  @Test
  void findActiveRoomMembersIsUnknownWhenAMembershipCannotBeRead() {
    stubAdminLogin();
    stubRoomState(
        List.of(
            memberEvent("@joined:example", "join"),
            Map.of("type", "m.room.member", "state_key", "@odd:example", "content", Map.of())));

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  /** #1850 review D: knock is a known membership without access, so it is not a member. */
  @Test
  void findActiveRoomMembersLeavesOutAKnockingUser() {
    stubAdminLogin();
    stubRoomState(
        List.of(memberEvent("@joined:example", "join"), memberEvent("@knocking:example", "knock")));

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID))
        .contains(Set.of("@joined:example"));
  }

  /**
   * #1850 review D: a blank or unknown membership value cannot be interpreted, so the roster is
   * unknown and the sweep checks later instead of deciding on a partial list (fail closed).
   */
  @ParameterizedTest
  @ValueSource(strings = {"", " ", "JOIN", "joined", "custom.membership"})
  void findActiveRoomMembersIsUnknownForABlankOrUnknownMembership(String membership) {
    stubAdminLogin();
    stubRoomState(
        List.of(memberEvent("@joined:example", "join"), memberEvent("@odd:example", membership)));

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  @Test
  void findActiveRoomMembersIsUnknownForANullMembership() {
    stubAdminLogin();
    var content = new java.util.HashMap<String, Object>();
    content.put("membership", null);
    stubRoomState(
        List.of(
            memberEvent("@joined:example", "join"),
            Map.of("type", "m.room.member", "state_key", "@odd:example", "content", content)));

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  @Test
  void findActiveRoomMembersIsUnknownWhenTheStateCannotBeRead() {
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  @Test
  void findActiveRoomMembersOfAConfirmedMissingRoomIsEmpty() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND,
                "Not Found",
                null,
                "{\"errcode\":\"M_NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID))
        .contains(java.util.Set.of());
  }

  /**
   * #1850 review: only a 404 with M_NOT_FOUND confirms a missing room. A bare 404 or a server error
   * leaves the roster unknown, so the sweep keeps the check due instead of completing it.
   */
  @ParameterizedTest
  @ValueSource(ints = {404, 503})
  void findActiveRoomMembersIsUnknownForAnHttpFailureThatConfirmsNoMissingRoom(int status) {
    stubAdminLogin();
    RuntimeException failure =
        status == 404
            ? HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", null, new byte[0], null)
            : org.springframework.web.client.HttpServerErrorException.create(
                HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", null, new byte[0], null);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(failure);

    assertThat(matrixSynapseService().findActiveRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  /**
   * #1850 review: a 401 on the room-state read drops the cached admin token, so the next read logs
   * in again and gets the roster instead of reusing the rejected token until it expires.
   */
  @Test
  void findActiveRoomMembersLogsInAgainAfterTheAdminTokenWasRejected() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED))
        .thenReturn(
            ResponseEntity.ok(
                Map.of(
                    "state",
                    List.of(
                        Map.of(
                            "type", "m.room.member",
                            "state_key", "@con:example",
                            "content", Map.of("membership", "join"))))));
    var service = matrixSynapseService();

    assertThat(service.findActiveRoomMembers(MATRIX_ROOM_ID)).isEmpty();
    assertThat(service.findActiveRoomMembers(MATRIX_ROOM_ID))
        .contains(java.util.Set.of("@con:example"));

    verify(restTemplate, times(2))
        .postForEntity(
            eq("https://matrix.example.com/_matrix/client/r0/login"),
            any(HttpEntity.class),
            eq(Map.class));
  }

  @Test
  void isOutOfRoomCannotConfirmMalformedMembership() {
    stubAdminLogin();
    stubRoomState(
        List.of(
            Map.of(
                "type", "m.room.member",
                "state_key", "@guest:example",
                "content", Map.of())));

    assertThat(matrixSynapseService().isOutOfRoom(MATRIX_ROOM_ID, "@guest:example")).isEmpty();
  }

  @Test
  void getRoomMembers_noAdminToken_returnsEmptyOptional() {
    // Room membership cannot be read without admin credentials.
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().getRoomMembers(MATRIX_ROOM_ID)).isEmpty();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void getRoomMembers_unexpectedResponseShape_returnsEmptyOptional() {
    // Callers treat empty as "unknown" when Synapse returns an unexpected payload.
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("unexpected", List.of())));

    assertThat(matrixSynapseService().getRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  @Test
  void getRoomMembers_success_returnsMemberList() {
    // Supervision and moderation flows need the authoritative room member list.
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of(
                    "members", List.of("@alice:matrix.example.com", "@bob:matrix.example.com"))));

    var members = matrixSynapseService().getRoomMembers(MATRIX_ROOM_ID);

    assertThat(members).contains(List.of("@alice:matrix.example.com", "@bob:matrix.example.com"));
  }

  @Test
  void getRoomMembers_exception_returnsEmptyOptional() {
    // Membership lookup is best-effort and must never throw to callers.
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new RuntimeException("synapse down"));

    assertThat(matrixSynapseService().getRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  private void stubRoomState(List<Map<String, Object>> state) {
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("state", state)));
  }

  private static Map<String, Object> memberEvent(String userId, String membership) {
    return Map.of(
        "type", "m.room.member", "state_key", userId, "content", Map.of("membership", membership));
  }

  @Test
  void isBannedFromRoom_banMembership_returnsTrue() {
    stubAdminLogin();
    stubRoomState(
        List.of(
            memberEvent("@alice:matrix.example.com", "join"),
            memberEvent("@bob:matrix.example.com", "ban")));

    assertThat(matrixSynapseService().isBannedFromRoom(MATRIX_ROOM_ID, "@bob:matrix.example.com"))
        .contains(true);
  }

  @Test
  void isBannedFromRoom_otherMembership_returnsFalse() {
    stubAdminLogin();
    stubRoomState(List.of(memberEvent("@bob:matrix.example.com", "leave")));

    assertThat(matrixSynapseService().isBannedFromRoom(MATRIX_ROOM_ID, "@bob:matrix.example.com"))
        .contains(false);
  }

  @Test
  void isBannedFromRoom_unreadableState_returnsEmptyOptional() {
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new RuntimeException("synapse down"));

    assertThat(matrixSynapseService().isBannedFromRoom(MATRIX_ROOM_ID, "@bob:matrix.example.com"))
        .isEmpty();
  }

  @Test
  void getCallRoomMembers_successfulEmptyListIsDefinitive() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("members", List.of())));

    assertThat(matrixSynapseService().getCallRoomMembers(MATRIX_ROOM_ID)).contains(List.of());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("unavailableCallMemberBodies")
  void getCallRoomMembers_unknownResponseIsRetryable(Map<String, Object> body) {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(body));
    assertThatThrownBy(() -> matrixSynapseService().getCallRoomMembers(MATRIX_ROOM_ID))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
  }

  static java.util.stream.Stream<Map<String, Object>> unavailableCallMemberBodies() {
    return java.util.stream.Stream.of(
        null,
        Map.of(),
        Map.of("members", "unknown"),
        Map.of("members", List.of(123)),
        Map.of("members", java.util.Arrays.asList((Object) null)),
        Map.of("members", List.of(" ")));
  }

  @Test
  void getCallRoomMembers_forbiddenIsDefinitive() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN));

    assertThat(matrixSynapseService().getCallRoomMembers(MATRIX_ROOM_ID)).isEmpty();
  }

  @Test
  void getCallRoomMembers_serviceUnavailableIsRetryable() {
    stubAdminLogin();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThatThrownBy(() -> matrixSynapseService().getCallRoomMembers(MATRIX_ROOM_ID))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
  }

  @Test
  void getCallRoomMembers_scrubsPrivateIdentifiersFromHttpFailures() {
    stubAdminLogin();
    String privateId = "@private-person:matrix.example";
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE, privateId));
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(MatrixSynapseService.class);
    var appender =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      assertThatThrownBy(() -> matrixSynapseService().getCallRoomMembers(MATRIX_ROOM_ID))
          .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
      assertThat(appender.list).isNotEmpty();
      assertThat(
              appender.list.stream()
                  .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage))
          .noneMatch(message -> message.contains(privateId));
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void getCallRoomBinding_forbiddenIsDefinitive() {
    stubCallBindingPrerequisites(MATRIX_USER_ID);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/state/org.oriso.call.binding")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<Map<String, Object>>>any()))
        .thenThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN));

    assertThat(matrixSynapseService().getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID)).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"M_USER_LOCKED", "M_USER_DEACTIVATED"})
  void getCallRoomBinding_lockedMemberTokenIsADefinitiveDenial(String errcode) {
    stubCallBindingPrerequisites(MATRIX_USER_ID);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/state/org.oriso.call.binding")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<Map<String, Object>>>any()))
        .thenThrow(
            new HttpClientErrorException(
                HttpStatus.UNAUTHORIZED,
                "synthetic member denial",
                org.springframework.http.HttpHeaders.EMPTY,
                ("{\"errcode\":\"" + errcode + "\"}").getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThat(matrixSynapseService().getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID)).isEmpty();
  }

  @Test
  void getCallRoomBinding_unauthorizedFreshTokenIsRetryable() {
    stubCallBindingPrerequisites(MATRIX_USER_ID);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/state/org.oriso.call.binding")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<Map<String, Object>>>any()))
        .thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED));

    assertThatThrownBy(
            () -> matrixSynapseService().getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"M_UNKNOWN_TOKEN", "M_USER_LOCKED", "M_USER_DEACTIVATED"})
  void getCallRoomBinding_unauthorizedImpersonationRefreshesAdminAuthenticationOnRetry(
      String errcode) {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    matrixConfig.setAdminUsername("admin");
    matrixConfig.setAdminPassword("admin-password");
    String staleAdminToken = "stale-admin-token";
    String freshAdminToken = "fresh-admin-token";
    when(restTemplate.postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", staleAdminToken)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", freshAdminToken)));
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("members", List.of(MATRIX_USER_ID))));

    URI impersonationUri =
        URI.create(
            MATRIX_BASE_URL
                + "/_synapse/admin/v1/users/"
                + UriUtils.encode(MATRIX_USER_ID, StandardCharsets.UTF_8)
                + "/login");
    when(restTemplate.postForEntity(eq(impersonationUri), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            new HttpClientErrorException(
                HttpStatus.UNAUTHORIZED,
                "synthetic admin denial",
                org.springframework.http.HttpHeaders.EMPTY,
                ("{\"errcode\":\"" + errcode + "\"}").getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_USER_TOKEN)));

    Map<String, Object> binding = Map.of("call_id", "call-401", "source_room_id", MATRIX_ROOM_ID);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/state/org.oriso.call.binding")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<Map<String, Object>>>any()))
        .thenReturn(ResponseEntity.ok(binding));

    var service = matrixSynapseService();

    assertThatThrownBy(() -> service.getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
    assertThat(service.getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID)).contains(binding);

    var impersonationRequest = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate, times(2))
        .postForEntity(eq(impersonationUri), impersonationRequest.capture(), eq(Map.class));
    assertThat(impersonationRequest.getAllValues())
        .extracting(request -> request.getHeaders().getFirst("Authorization"))
        .containsExactly("Bearer " + staleAdminToken, "Bearer " + freshAdminToken);
    verify(restTemplate, times(2))
        .postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void getCallRoomBinding_permanentImpersonationFailuresAreDefinitive() {
    stubAdminPasswordLoginOnly();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("members", List.of(MATRIX_USER_ID))));
    URI impersonationUri =
        URI.create(
            MATRIX_BASE_URL
                + "/_synapse/admin/v1/users/"
                + UriUtils.encode(MATRIX_USER_ID, StandardCharsets.UTF_8)
                + "/login");
    when(restTemplate.postForEntity(eq(impersonationUri), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN))
        .thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND))
        .thenThrow(new HttpClientErrorException(HttpStatus.BAD_REQUEST));

    var service = matrixSynapseService();

    assertThat(service.getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID)).isEmpty();
    assertThat(service.getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID)).isEmpty();
    assertThat(service.getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID)).isEmpty();
    verify(restTemplate)
        .postForEntity(
            eq(MATRIX_BASE_URL + "/_matrix/client/r0/login"), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void getCallRoomBinding_serviceUnavailableIsRetryable() {
    stubCallBindingPrerequisites(MATRIX_USER_ID);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/state/org.oriso.call.binding")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<Map<String, Object>>>any()))
        .thenThrow(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThatThrownBy(
            () -> matrixSynapseService().getCallRoomBinding(MATRIX_ROOM_ID, MATRIX_USER_ID))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
  }

  private void stubCallBindingPrerequisites(String memberMatrixId) {
    stubAdminPasswordLoginOnly();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("members", List.of(memberMatrixId))));
    when(restTemplate.postForEntity(
            eq(
                URI.create(
                    MATRIX_BASE_URL
                        + "/_synapse/admin/v1/users/"
                        + UriUtils.encode(memberMatrixId, StandardCharsets.UTF_8)
                        + "/login")),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", MATRIX_USER_TOKEN)));
  }

  // getCallRoomOrigin: decides who may register a call for observation (#1624)

  private static final String CREATOR = "@creator:matrix.example.com";
  private static final String ATTACKER = "@attacker:matrix.example.com";

  private static Map<String, Object> stateEvent(String type, String stateKey, Object sender) {
    var event = new java.util.HashMap<String, Object>();
    event.put("type", type);
    event.put("state_key", stateKey);
    event.put("sender", sender);
    return event;
  }

  private void stubOriginState(List<Map<String, Object>> state) {
    stubCallBindingPrerequisites(CREATOR);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().endsWith("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<List<Map<String, Object>>>>
                    any()))
        .thenReturn(ResponseEntity.ok(state));
  }

  private void stubOriginStateFailure(RuntimeException failure) {
    stubCallBindingPrerequisites(CREATOR);
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().endsWith("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<List<Map<String, Object>>>>
                    any()))
        .thenThrow(failure);
  }

  @Test
  void getCallRoomOrigin_returnsCreatorAndBindingSender() {
    stubOriginState(
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("m.room.member", CREATOR, CREATOR),
            stateEvent("org.oriso.call.binding", "", CREATOR)));

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR))
        .contains(new MatrixSynapseService.CallRoomOrigin(CREATOR, CREATOR));
  }

  @Test
  void getCallRoomOrigin_reportsADifferentBindingSenderSoTheCallerCanReject() {
    stubOriginState(
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("org.oriso.call.binding", "", ATTACKER)));

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR))
        .contains(new MatrixSynapseService.CallRoomOrigin(CREATOR, ATTACKER));
  }

  @Test
  void getCallRoomOrigin_ignoresLookalikeEventsWithAStateKey() {
    // A binding event under a non-empty state key is a different event, not a second binding.
    stubOriginState(
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("org.oriso.call.binding", "", CREATOR),
            stateEvent("org.oriso.call.binding", "forged", ATTACKER),
            stateEvent("m.room.create", "forged", ATTACKER)));

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR))
        .contains(new MatrixSynapseService.CallRoomOrigin(CREATOR, CREATOR));
  }

  static java.util.stream.Stream<List<Map<String, Object>>> unprovableRoomStates() {
    return java.util.stream.Stream.of(
        List.of(stateEvent("org.oriso.call.binding", "", CREATOR)),
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("m.room.create", "", ATTACKER),
            stateEvent("org.oriso.call.binding", "", CREATOR)),
        List.of(stateEvent("m.room.create", "", CREATOR)),
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("org.oriso.call.binding", "", CREATOR),
            stateEvent("org.oriso.call.binding", "", ATTACKER)),
        List.of(
            stateEvent("m.room.create", "forged", CREATOR),
            stateEvent("org.oriso.call.binding", "", CREATOR)),
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("org.oriso.call.binding", "forged", CREATOR)),
        List.of(
            stateEvent("m.room.create", "", 42), stateEvent("org.oriso.call.binding", "", CREATOR)),
        List.of(
            stateEvent("m.room.create", "", CREATOR),
            stateEvent("org.oriso.call.binding", "", null)),
        List.<Map<String, Object>>of());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("unprovableRoomStates")
  void getCallRoomOrigin_stateThatDoesNotProveOneCreatorAndOneBindingIsEmpty(
      List<Map<String, Object>> state) {
    stubOriginState(state);

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR)).isEmpty();
  }

  @Test
  void getCallRoomOrigin_emptyBodyIsEmpty() {
    stubOriginState(null);

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR)).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = HttpStatus.class,
      names = {"UNAUTHORIZED", "INTERNAL_SERVER_ERROR", "SERVICE_UNAVAILABLE", "TOO_MANY_REQUESTS"})
  void getCallRoomOrigin_retryableStatusesAreUnavailable(HttpStatus status) {
    stubOriginStateFailure(
        status.is5xxServerError()
            ? new HttpServerErrorException(status)
            : new HttpClientErrorException(status));

    assertThatThrownBy(() -> matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = HttpStatus.class,
      names = {"FORBIDDEN", "NOT_FOUND"})
  void getCallRoomOrigin_permanentDenialIsDefinitive(HttpStatus status) {
    stubOriginStateFailure(new HttpClientErrorException(status));

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR)).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"M_USER_LOCKED", "M_USER_DEACTIVATED"})
  void getCallRoomOrigin_lockedMemberTokenIsADefinitiveDenial(String errcode) {
    // Same rule as getCallRoomBinding: a locked or deactivated member is a denial, not an outage.
    stubOriginStateFailure(
        new HttpClientErrorException(
            HttpStatus.UNAUTHORIZED,
            "synthetic member denial",
            org.springframework.http.HttpHeaders.EMPTY,
            ("{\"errcode\":\"" + errcode + "\"}").getBytes(StandardCharsets.UTF_8),
            StandardCharsets.UTF_8));

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR)).isEmpty();
  }

  @Test
  void getCallRoomOrigin_transportFailureIsUnavailable() {
    stubOriginStateFailure(new org.springframework.web.client.ResourceAccessException("timeout"));

    assertThatThrownBy(() -> matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, CREATOR))
        .isInstanceOf(MatrixSynapseService.CallLookupUnavailableException.class);
  }

  @Test
  void getCallRoomOrigin_nonMemberNeverReadsTheRoomState() {
    stubAdminPasswordLoginOnly();
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().contains("/members")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("members", List.of(CREATOR))));

    assertThat(matrixSynapseService().getCallRoomOrigin(MATRIX_ROOM_ID, ATTACKER)).isEmpty();
    verify(restTemplate, never())
        .exchange(
            org.mockito.ArgumentMatchers.argThat(uri -> uri.toString().endsWith("/state")),
            eq(HttpMethod.GET),
            any(HttpEntity.class),
            org.mockito.ArgumentMatchers
                .<org.springframework.core.ParameterizedTypeReference<List<Map<String, Object>>>>
                    any());
  }

  // sendMessage

  @Test
  void sendMessage_success_returnsSynapseResponseBody() {
    // Chat messages must be delivered to the session's Matrix room.
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    var synapseResponse = Map.<String, Object>of("event_id", "$event123");
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().contains("/send/m.room.message/")),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(synapseResponse));

    var result = matrixSynapseService().sendMessage(MATRIX_ROOM_ID, "hello", ACCESS_TOKEN);

    assertThat(result).isEqualTo(synapseResponse);
  }

  @Test
  void durableNoticeSendPreservesProvidedTransactionId() {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("event_id", "$event123")));
    var result =
        matrixSynapseService()
            .sendMessage(MATRIX_ROOM_ID, "acceptance", ACCESS_TOKEN, "inquiry-accepted-231");
    assertThat(result).containsEntry("event_id", "$event123");
    verify(restTemplate)
        .exchange(
            org.mockito.ArgumentMatchers.argThat(
                uri -> uri.toString().endsWith("/send/m.room.message/inquiry-accepted-231")),
            eq(HttpMethod.PUT),
            any(HttpEntity.class),
            eq(Map.class));
  }

  @Test
  void sendMessage_exception_returnsErrorMap() {
    // Send failures must return a structured error instead of propagating exceptions.
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new RuntimeException("room not found"));

    var result = matrixSynapseService().sendMessage(MATRIX_ROOM_ID, "hello", ACCESS_TOKEN);

    assertThat(result).containsKey("error");
    assertThat(result.get("error")).asString().contains("room not found");
  }

  @Test
  void getRoomEvent_returnsRawEncryptedEventFromExactRoomAndEventPath() {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    var event =
        Map.<String, Object>of(
            "event_id", "$encrypted", "sender", MATRIX_USER_ID, "type", "m.room.encrypted");
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(event));
    var urlCaptor = ArgumentCaptor.forClass(URI.class);

    var result = matrixSynapseService().getRoomEvent(MATRIX_ROOM_ID, "$encrypted", ACCESS_TOKEN);

    assertThat(result).contains(event);
    verify(restTemplate)
        .exchange(urlCaptor.capture(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class));
    assertThat(urlCaptor.getValue().toString())
        .isEqualTo(
            "https://matrix.example/_matrix/client/v3/rooms/%21room%3Amatrix.example.com/event/%24encrypted");
  }

  @Test
  void getRoomEvent_returnsEmptyWhenSynapseRejectsReference() {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new RuntimeException("unknown event"));

    assertThat(matrixSynapseService().getRoomEvent(MATRIX_ROOM_ID, "$missing", ACCESS_TOKEN))
        .isEmpty();
  }

  @Test
  void findRoomEvent_isEmptyOnlyForANotFoundEventAndThrowsOnTransientFailures() {
    matrixConfig.setApiUrl(MATRIX_BASE_URL);
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatus.NOT_FOUND, "Not Found", null, null, null))
        .thenThrow(
            org.springframework.web.client.HttpServerErrorException.create(
                org.springframework.http.HttpStatus.BAD_GATEWAY, "Bad Gateway", null, null, null))
        .thenThrow(new org.springframework.web.client.ResourceAccessException("timeout"));

    assertThat(matrixSynapseService().findRoomEvent(MATRIX_ROOM_ID, "$missing", ACCESS_TOKEN))
        .isEmpty();
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> matrixSynapseService().findRoomEvent(MATRIX_ROOM_ID, "$event", ACCESS_TOKEN))
        .isInstanceOf(MatrixSynapseService.RoomEventUnavailableException.class);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> matrixSynapseService().findRoomEvent(MATRIX_ROOM_ID, "$event", ACCESS_TOKEN))
        .isInstanceOf(MatrixSynapseService.RoomEventUnavailableException.class);
  }

  // findOnlineMatrixUserIds

  @Test
  void findOnlineMatrixUserIds_presenceDisabled_returnsEmptyOptional() {
    // Availability routing falls back when Matrix presence is turned off in config.
    matrixConfig.setPresenceEnabled(false);

    assertThat(matrixSynapseService().findOnlineMatrixUserIds(List.of(MATRIX_USER_ID))).isEmpty();
    verifyNoInteractions(restTemplate);
  }

  @Test
  void findOnlineMatrixUserIds_noAdminToken_returnsEmptyOptional() {
    // Presence cannot be polled without a privileged Synapse admin token.
    matrixConfig.setPresenceEnabled(true);
    matrixConfig.setAdminUsername("");

    assertThat(matrixSynapseService().findOnlineMatrixUserIds(List.of(MATRIX_USER_ID))).isEmpty();
  }

  @Test
  void findOnlineMatrixUserIds_emptyInput_returnsEmptySet() {
    // An empty candidate list is a valid authoritative answer: nobody is online.
    matrixConfig.setPresenceEnabled(true);
    stubAdminLogin();

    var result = matrixSynapseService().findOnlineMatrixUserIds(List.of());

    assertThat(result).contains(Set.of());
  }

  @Test
  void findOnlineMatrixUserIds_mixedPresence_returnsOnlyAvailableUsers() {
    // Live-chat routing must include only consultants with an active Matrix client.
    matrixConfig.setPresenceEnabled(true);
    matrixConfig.setPresenceActiveThresholdMs(300_000L);
    stubAdminLogin();
    var onlineId = "@online:matrix.example.com";
    var offlineId = "@offline:matrix.example.com";
    // The user ID is percent-encoded in the presence URL path by MatrixUrlBuilder, so the URL
    // matchers must look for the encoded form even though the client is called with the raw IDs.
    var encodedOnlineId = "%40online%3Amatrix.example.com";
    var encodedOfflineId = "%40offline%3Amatrix.example.com";
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.<URI>argThat(
                uri -> uri != null && uri.toString().contains(encodedOnlineId)),
            eq(HttpMethod.GET),
            any(),
            eq(Map.class)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of("presence", "online", "currently_active", true, "last_active_ago", 0)));
    when(restTemplate.exchange(
            org.mockito.ArgumentMatchers.<URI>argThat(
                uri -> uri != null && uri.toString().contains(encodedOfflineId)),
            eq(HttpMethod.GET),
            any(),
            eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("presence", "offline")));

    var result = matrixSynapseService().findOnlineMatrixUserIds(List.of(onlineId, offlineId));

    assertThat(result).contains(Set.of(onlineId));
  }

  @Test
  void findOnlineMatrixUserIds_allLookupsFail_returnsEmptyOptional() {
    // When every presence lookup fails, callers must fall back to another availability signal.
    matrixConfig.setPresenceEnabled(true);
    stubAdminLogin();
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new RuntimeException("presence disabled on server"));

    assertThat(
            matrixSynapseService()
                .findOnlineMatrixUserIds(List.of("@a:matrix.example.com", "@b:matrix.example.com")))
        .isEmpty();
  }

  // loginUserViaAdmin cache

  @Test
  void loginUserViaAdmin_cacheHitWithinTtl_reusesImpersonationToken() {
    // Repeated moderation actions should reuse the short-lived impersonation token.
    var clock = new AtomicLong(0L);
    var service = matrixSynapseServiceWithClock(clock::get);
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminLogin(expectedUri);

    assertThat(service.loginUserViaAdmin("@alice:example.org")).isEqualTo(MATRIX_USER_TOKEN);
    clock.set(10 * 60 * 1000L);
    assertThat(service.loginUserViaAdmin("@alice:example.org")).isEqualTo(MATRIX_USER_TOKEN);

    verify(restTemplate, times(1))
        .postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void loginUserViaAdmin_cacheExpiredAfterTtl_fetchesFreshToken() {
    // Expired impersonation tokens must be refreshed so Synapse does not reject stale credentials.
    var clock = new AtomicLong(0L);
    var service = matrixSynapseServiceWithClock(clock::get);
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "token-v1")))
        .thenReturn(ResponseEntity.ok(Map.of("access_token", "token-v2")));

    assertThat(service.loginUserViaAdmin("@alice:example.org")).isEqualTo("token-v1");
    clock.set(50 * 60 * 1000L + 1L);
    assertThat(service.loginUserViaAdmin("@alice:example.org")).isEqualTo("token-v2");

    verify(restTemplate, times(2))
        .postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void loginUserViaAdmin_noAccessTokenInResponse_returnsNull() {
    // Impersonation without an access_token must be treated as failure.
    var expectedUri =
        URI.create(MATRIX_BASE_URL + "/_synapse/admin/v1/users/%40alice%3Aexample.org/login");
    stubAdminPasswordLoginOnly();
    when(restTemplate.postForEntity(eq(expectedUri), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("user_id", "@alice:example.org")));

    assertThat(matrixSynapseService().loginUserViaAdmin("@alice:example.org")).isNull();
  }

  // ensureAdminInRoom — the /sync listener only sees rooms the admin joined,
  // so session rooms must have the technical admin as a member for message
  // notifications to work at all.

  private MatrixSynapseService ensureAdminServiceSpy() {
    matrixConfig.setAdminUsername("matrixadm");
    matrixConfig.setServerName("matrix.example.com");
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn(ADMIN_TOKEN).when(service).getAdminToken();
    return service;
  }

  @Test
  void ensureAdminInRoom_shouldJoinDirectly_whenAdminCanJoin() throws Exception {
    var service = ensureAdminServiceSpy();
    when(matrixRoomClient.joinRoom(MATRIX_ROOM_ID, ADMIN_TOKEN)).thenReturn(true);

    assertThat(service.ensureAdminInRoom(MATRIX_ROOM_ID, MATRIX_USER_ID)).isTrue();

    verify(matrixRoomClient, org.mockito.Mockito.never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void ensureAdminInRoom_shouldInviteViaMemberThenJoin_whenDirectJoinIsForbidden()
      throws Exception {
    var service = ensureAdminServiceSpy();
    org.mockito.Mockito.doReturn(IMPERSONATION_TOKEN)
        .when(service)
        .loginAsUserAccessToken(MATRIX_USER_ID);
    // invite-only room: first direct join fails, after the member invite it succeeds
    when(matrixRoomClient.joinRoom(MATRIX_ROOM_ID, ADMIN_TOKEN)).thenReturn(false, true);

    assertThat(service.ensureAdminInRoom(MATRIX_ROOM_ID, MATRIX_USER_ID)).isTrue();

    verify(matrixRoomClient)
        .inviteUserToRoom(
            eq(MATRIX_ROOM_ID), eq("@matrixadm:matrix.example.com"), eq(IMPERSONATION_TOKEN));
    verify(matrixRoomClient, times(2)).joinRoom(MATRIX_ROOM_ID, ADMIN_TOKEN);
  }

  @Test
  void ensureAdminInRoom_shouldReturnFalse_whenAdminTokenUnavailable() {
    matrixConfig.setAdminUsername("matrixadm");
    matrixConfig.setServerName("matrix.example.com");
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn(null).when(service).getAdminToken();

    assertThat(service.ensureAdminInRoom(MATRIX_ROOM_ID, MATRIX_USER_ID)).isFalse();
    verifyNoInteractions(matrixRoomClient);
  }

  // forceJoinUserToRoom / makeRoomAdmin — takeover without the previous owner (#1422)

  private static final String COLLEAGUE_ID = "@colleague:matrix.example.com";

  @Test
  void forceJoinUserToRoom_shouldJoinWithTheAdminTokenAndNoUserImpersonation() throws Exception {
    var service = ensureAdminServiceSpy();
    when(matrixRoomClient.forceJoinUser(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN))
        .thenReturn(true);

    assertThat(service.forceJoinUserToRoom(MATRIX_ROOM_ID, COLLEAGUE_ID, List.of(MATRIX_USER_ID)))
        .isTrue();

    verify(service, never()).loginAsUserAccessToken(any());
    verify(matrixRoomClient, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void forceJoinUserToRoom_shouldGetTheAdminIntoTheRoomViaAMemberAndRetry_whenTheAdminIsNotThere()
      throws Exception {
    var service = ensureAdminServiceSpy();
    org.mockito.Mockito.doReturn(IMPERSONATION_TOKEN)
        .when(service)
        .loginAsUserAccessToken(MATRIX_USER_ID);
    when(matrixRoomClient.forceJoinUser(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN))
        .thenReturn(false, true);
    when(matrixRoomClient.joinRoom(MATRIX_ROOM_ID, ADMIN_TOKEN)).thenReturn(false, true);

    assertThat(service.forceJoinUserToRoom(MATRIX_ROOM_ID, COLLEAGUE_ID, List.of(MATRIX_USER_ID)))
        .isTrue();

    verify(matrixRoomClient)
        .inviteUserToRoom(
            eq(MATRIX_ROOM_ID), eq("@matrixadm:matrix.example.com"), eq(IMPERSONATION_TOKEN));
    verify(matrixRoomClient, times(2)).forceJoinUser(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN);
  }

  @Test
  void forceJoinUserToRoom_shouldTryTheNextMember_whenTheFirstCannotLetTheAdminIn()
      throws Exception {
    var service = ensureAdminServiceSpy();
    String second = "@second:matrix.example.com";
    org.mockito.Mockito.doReturn(null).when(service).loginAsUserAccessToken(MATRIX_USER_ID);
    org.mockito.Mockito.doReturn(IMPERSONATION_TOKEN).when(service).loginAsUserAccessToken(second);
    when(matrixRoomClient.forceJoinUser(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN))
        .thenReturn(false, true);
    when(matrixRoomClient.joinRoom(MATRIX_ROOM_ID, ADMIN_TOKEN)).thenReturn(false, false, true);

    assertThat(
            service.forceJoinUserToRoom(
                MATRIX_ROOM_ID, COLLEAGUE_ID, List.of(MATRIX_USER_ID, second)))
        .isTrue();

    verify(matrixRoomClient)
        .inviteUserToRoom(
            eq(MATRIX_ROOM_ID), eq("@matrixadm:matrix.example.com"), eq(IMPERSONATION_TOKEN));
  }

  @Test
  void forceJoinUserToRoom_shouldFail_whenTheAdminCannotGetIntoTheRoomEither() {
    var service = ensureAdminServiceSpy();
    when(matrixRoomClient.forceJoinUser(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN))
        .thenReturn(false);
    when(matrixRoomClient.joinRoom(MATRIX_ROOM_ID, ADMIN_TOKEN)).thenReturn(false);

    assertThat(service.forceJoinUserToRoom(MATRIX_ROOM_ID, COLLEAGUE_ID, List.of())).isFalse();

    verify(matrixRoomClient, times(1)).forceJoinUser(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN);
  }

  @Test
  void forceJoinUserToRoom_shouldReturnFalse_whenAdminTokenUnavailable() {
    matrixConfig.setAdminUsername("matrixadm");
    matrixConfig.setServerName("matrix.example.com");
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn(null).when(service).getAdminToken();

    assertThat(service.forceJoinUserToRoom(MATRIX_ROOM_ID, COLLEAGUE_ID, List.of(MATRIX_USER_ID)))
        .isFalse();
    verifyNoInteractions(matrixRoomClient);
  }

  @Test
  void makeRoomAdmin_shouldRaiseTheUserWithTheAdminToken() {
    var service = ensureAdminServiceSpy();
    org.mockito.Mockito.doReturn(Optional.of(List.of()))
        .when(service)
        .readRoomState(MATRIX_ROOM_ID);
    when(matrixRoomClient.makeRoomAdmin(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN))
        .thenReturn(true);

    assertThat(service.makeRoomAdmin(MATRIX_ROOM_ID, COLLEAGUE_ID)).isTrue();
  }

  /** A grant is not reported as done when the room cannot be read again after it (#2019). */
  @Test
  void makeRoomAdmin_shouldReturnFalse_whenTheRoomStateCannotBeReadAfterTheGrant() {
    var service = ensureAdminServiceSpy();
    org.mockito.Mockito.doReturn(Optional.of(List.of()), Optional.empty())
        .when(service)
        .readRoomState(MATRIX_ROOM_ID);
    when(matrixRoomClient.makeRoomAdmin(MATRIX_ROOM_ID, COLLEAGUE_ID, ADMIN_TOKEN))
        .thenReturn(true);

    assertThat(service.makeRoomAdmin(MATRIX_ROOM_ID, COLLEAGUE_ID)).isFalse();
  }

  @Test
  void makeRoomAdmin_shouldReturnFalse_whenTheRoomStateCannotBeRead() {
    var service = ensureAdminServiceSpy();
    org.mockito.Mockito.doReturn(Optional.empty()).when(service).readRoomState(MATRIX_ROOM_ID);

    assertThat(service.makeRoomAdmin(MATRIX_ROOM_ID, COLLEAGUE_ID)).isFalse();
    verify(matrixRoomClient, never()).makeRoomAdmin(any(), any(), any());
  }

  @Test
  void makeRoomAdmin_shouldReturnFalse_whenAdminTokenUnavailable() {
    matrixConfig.setAdminUsername("matrixadm");
    matrixConfig.setServerName("matrix.example.com");
    var service = org.mockito.Mockito.spy(matrixSynapseService());
    org.mockito.Mockito.doReturn(null).when(service).getAdminToken();

    assertThat(service.makeRoomAdmin(MATRIX_ROOM_ID, COLLEAGUE_ID)).isFalse();
    verifyNoInteractions(matrixRoomClient);
  }
}
