package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * ORISO-Frontend#2974, ADR-049: a real Synapse decides who writes into the room of a deleted chat.
 * Synthetic users only. Docker is required, unless {@code SYNAPSE_IT_BASE_URL} names a disposable
 * local Synapse that runs with {@code matrix-browser-uia/homeserver.yaml}.
 */
@Timeout(120)
class MatrixRoomWriteClosureSynapseIT {

  private static final String SERVER = "matrix-browser-uia.test";
  private static final String REGISTRATION_SECRET = "public-disposable-uia-registration-fixture";
  private static final String ADMIN =
      "closure-admin-" + UUID.randomUUID().toString().substring(0, 8);
  private static final String ADMIN_PASSWORD = UUID.randomUUID().toString();
  private static final RestTemplate HTTP = httpClient();

  /** Refuses the write that raises the levels, once, as a homeserver that breaks off halfway. */
  private static final AtomicBoolean BREAK_OFF = new AtomicBoolean();

  private static GenericContainer<?> container;
  private static String baseUrl;
  private static String adminToken;
  private static MatrixSynapseService matrix;
  private static MatrixRoomClient rooms;

  private String owner;
  private String moderator;
  private String member;
  private String room;

  @BeforeAll
  static void startSynapse() throws Exception {
    baseUrl = System.getenv("SYNAPSE_IT_BASE_URL");
    if (baseUrl == null) {
      container =
          new GenericContainer<>(DockerImageName.parse("ghcr.io/element-hq/synapse:v1.158.0"))
              .withExposedPorts(8008)
              .withEnv("UID", "0")
              .withEnv("GID", "0")
              .withCopyFileToContainer(
                  MountableFile.forClasspathResource("matrix-browser-uia/homeserver.yaml"),
                  "/data/homeserver.yaml")
              .withCopyFileToContainer(
                  MountableFile.forClasspathResource("matrix-browser-uia/test.signing.key"),
                  "/data/test.signing.key")
              .waitingFor(Wait.forHttp("/_matrix/client/versions").forStatusCode(200))
              .withStartupTimeout(Duration.ofMinutes(2));
      container.start();
      baseUrl = "http://" + container.getHost() + ":" + container.getMappedPort(8008);
    }
    assertThat(URI.create(baseUrl).getHost()).isIn("localhost", "127.0.0.1", dockerHost());
    var nonce = call(HttpMethod.GET, "/_synapse/admin/v1/register", null, null).get("nonce");
    var mac = Mac.getInstance("HmacSHA1");
    mac.init(new SecretKeySpec(REGISTRATION_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
    var signature =
        Hex.encodeHexString(
            mac.doFinal(
                (nonce + "\0" + ADMIN + "\0" + ADMIN_PASSWORD + "\0admin")
                    .getBytes(StandardCharsets.UTF_8)));
    adminToken =
        (String)
            call(
                    HttpMethod.POST,
                    "/_synapse/admin/v1/register",
                    null,
                    Map.of(
                        "nonce", nonce,
                        "username", ADMIN,
                        "password", ADMIN_PASSWORD,
                        "admin", true,
                        "mac", signature))
                .get("access_token");

    // The admin joins one room per test; the default join limit is a few per minute.
    call(
        HttpMethod.POST,
        "/_synapse/admin/v1/users/@" + ADMIN + ":" + SERVER + "/override_ratelimit",
        adminToken,
        Map.of("messages_per_second", 0, "burst_count", 0));

    var config = new MatrixConfig();
    config.setApiUrl(baseUrl);
    config.setServerName(SERVER);
    config.setAdminUsername(ADMIN);
    config.setAdminPassword(ADMIN_PASSWORD);
    var transport = httpClient();
    transport
        .getInterceptors()
        .add(
            (request, body, execution) -> {
              if (request.getMethod() == HttpMethod.PUT
                  && request.getURI().getPath().contains("/state/m.room.power_levels")
                  && new String(body, StandardCharsets.UTF_8).contains("\"events_default\":100")
                  && BREAK_OFF.getAndSet(false)) {
                throw new java.io.IOException("broken off by the test");
              }
              return execution.execute(request, body);
            });
    var redactor = MatrixIdentifierRedactor.withKey("public-disposable-closure-log-fixture");
    rooms =
        new MatrixRoomClient(config, transport, mock(LiveChatDiagnosticMetrics.class), redactor);
    matrix =
        new MatrixSynapseService(
            config,
            transport,
            transport,
            rooms,
            new MatrixMediaClient(config, transport, mock(MatrixUploadIntake.class)),
            redactor);
  }

  @AfterAll
  static void stopSynapse() {
    if (container != null) {
      container.stop();
    }
  }

  @BeforeEach
  void aCircleWithAnOwnerAModeratorAndAMember() throws Exception {
    BREAK_OFF.set(false);
    owner = createUser("owner");
    moderator = createUser("moderator");
    member = createUser("member");
    var ownerToken = loginOf(owner);
    var created = rooms.createMembersOnlyRoom("Circle", "c" + UUID.randomUUID(), ownerToken, false);
    room = created.getBody().getRoomId();
    for (var person : List.of(moderator, member)) {
      callInRoom(HttpMethod.POST, "/invite", owner, Map.of("user_id", person));
      callInRoom(HttpMethod.POST, "/join", person, Map.of());
    }
    assertThat(rooms.setUserPowerLevel(room, moderator, 50, ownerToken)).isTrue();
  }

  @Test
  void nobodyWritesIntoTheRoomOfADeletedChat_andTheUndoGivesEverythingBack() {
    var before = levels();

    assertThat(matrix.closeRoomForDeletion(room)).isTrue();

    for (var person : List.of(owner, moderator, member)) {
      assertRefused(() -> send(person));
      assertRefused(() -> writeMarker(person));
      assertThat(read(person)).containsKey("chunk");
    }
    for (var action : List.of("/kick", "/ban")) {
      for (var reader : List.of(owner, member)) {
        assertRefused(
            () -> callInRoom(HttpMethod.POST, action, moderator, Map.of("user_id", reader)));
      }
    }

    assertThat(matrix.reopenRoomAfterDeletionUndo(room)).isTrue();

    assertThat(levels()).isEqualTo(before);
    for (var person : List.of(owner, moderator, member)) {
      assertThat(send(person)).containsKey("event_id");
    }
  }

  @Test
  void aClosureThatBreaksOffHalfwayLeavesTheRoomAsItWas() {
    var before = levels();
    BREAK_OFF.set(true);

    assertThat(matrix.closeRoomForDeletion(room)).isFalse();

    assertThat(BREAK_OFF).isFalse();
    assertThat(levels()).isEqualTo(before);
    assertThat(send(owner)).containsKey("event_id");
  }

  /** The account of a deleted counsellor is closed right after the commit, and it may repeat. */
  @Test
  void aClosedAccountIsOutOfTheRoomAndItsSessionsEnd() {
    var password = UUID.randomUUID().toString();
    call(
        HttpMethod.PUT,
        "/_synapse/admin/v2/users/" + owner,
        adminToken,
        Map.of("password", password));
    // The person's own session, not a token the server took for itself.
    var session =
        (String)
            call(
                    HttpMethod.POST,
                    "/_matrix/client/v3/login",
                    null,
                    Map.of(
                        "type",
                        "m.login.password",
                        "identifier",
                        Map.of("type", "m.id.user", "user", owner),
                        "password",
                        password))
                .get("access_token");

    assertThat(matrix.deactivateWithoutErasure(owner)).isTrue();
    assertThat(matrix.deactivateWithoutErasure(owner)).isTrue();

    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> assertThat(joinedMembers()).contains(moderator, member).doesNotContain(owner));
    assertThatThrownBy(
            () -> call(HttpMethod.GET, "/_matrix/client/v3/account/whoami", session, null))
        .isInstanceOfSatisfying(
            HttpClientErrorException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
    assertThat(matrix.isUsableAccount(owner)).isFalse();
    assertThat(send(member)).containsKey("event_id");
  }

  @Test
  void aClosedRoomCanBePurged() {
    assertThat(matrix.closeRoomForDeletion(room)).isTrue();

    assertThat(matrix.purgeRoom(room)).isTrue();

    // Synapse purges in the background.
    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> matrix.isRoomConfirmedGone(room));
  }

  private static void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable write) {
    assertThatThrownBy(write)
        .isInstanceOfSatisfying(
            HttpClientErrorException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  private Map<String, Object> send(String person) {
    return callInRoom(
        HttpMethod.PUT,
        "/send/m.room.message/" + UUID.randomUUID(),
        person,
        Map.of("msgtype", "m.text", "body", "synthetic"));
  }

  private Map<String, Object> writeMarker(String person) {
    return callInRoom(
        HttpMethod.PUT, "/state/" + MatrixRoomWriteClosure.MARKER_EVENT, person, Map.of());
  }

  private Map<String, Object> read(String person) {
    return callInRoom(HttpMethod.GET, "/messages?dir=b", person, null);
  }

  private Map<String, Object> levels() {
    return new HashMap<>(rooms.getPowerLevels(room, loginOf(owner)).orElseThrow());
  }

  private List<String> joinedMembers() {
    var joined =
        (Map<?, ?>) callInRoom(HttpMethod.GET, "/joined_members", member, null).get("joined");
    return joined.keySet().stream().map(String::valueOf).toList();
  }

  private static String loginOf(String person) {
    return matrix.loginAsUserAccessToken(person);
  }

  private Map<String, Object> callInRoom(
      HttpMethod method, String path, String person, Object body) {
    return callAt(
        method,
        URI.create(
            baseUrl
                + "/_matrix/client/v3/rooms/"
                + java.net.URLEncoder.encode(room, StandardCharsets.UTF_8)
                + path),
        loginOf(person),
        body);
  }

  private static String createUser(String name) {
    var id = "@" + name + "-" + UUID.randomUUID().toString().substring(0, 8) + ":" + SERVER;
    call(HttpMethod.PUT, "/_synapse/admin/v2/users/" + id, adminToken, Map.of("admin", false));
    return id;
  }

  private static Map<String, Object> call(
      HttpMethod method, String path, String token, Object body) {
    return callAt(method, URI.create(baseUrl + path), token, body);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> callAt(HttpMethod method, URI uri, String token, Object body) {
    var headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (token != null) {
      headers.setBearerAuth(token);
    }
    return HTTP.exchange(uri, method, new HttpEntity<>(body, headers), Map.class).getBody();
  }

  private static String dockerHost() {
    return container == null ? "localhost" : container.getHost();
  }

  private static RestTemplate httpClient() {
    return new RestTemplate(new JdkClientHttpRequestFactory());
  }
}
