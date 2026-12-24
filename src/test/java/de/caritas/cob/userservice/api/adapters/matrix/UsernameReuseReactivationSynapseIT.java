package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * US#1779 and Frank's decision of 21 Dec 2026, against a real Synapse: {@link
 * MatrixSynapseService#createUserId} brings an account that was deactivated without erasure back
 * under the new display name, in the one request Synapse accepts for it. An erased account is never
 * reactivated, because that would clear its erased flag.
 */
@Testcontainers
@Timeout(120)
class UsernameReuseReactivationSynapseIT {

  private static final String SERVER_NAME = "matrix-browser-uia.test";
  private static final String REGISTRATION_SECRET = "public-disposable-uia-registration-fixture";
  private static final String ADMIN_PASSWORD = "public-disposable-uia-admin-fixture";

  @Container
  private static final GenericContainer<?> SYNAPSE =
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

  private static final RestTemplate HTTP = httpClient();
  private static String baseUrl;
  private static String adminToken;

  private static RestTemplate httpClient() {
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    factory.setReadTimeout(Duration.ofSeconds(15));
    return new RestTemplate(factory);
  }

  @BeforeAll
  static void provisionSyntheticAdmin() throws Exception {
    baseUrl = "http://" + SYNAPSE.getHost() + ":" + SYNAPSE.getMappedPort(8008);
    var nonce = HTTP.getForObject(baseUrl + "/_synapse/admin/v1/register", Map.class).get("nonce");
    var mac = Mac.getInstance("HmacSHA1");
    mac.init(new SecretKeySpec(REGISTRATION_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
    var registrationMac =
        Hex.encodeHexString(
            mac.doFinal(
                (nonce + "\0testadmin\0" + ADMIN_PASSWORD + "\0admin")
                    .getBytes(StandardCharsets.UTF_8)));
    adminToken =
        (String)
            post(
                    "/_synapse/admin/v1/register",
                    Map.of(
                        "nonce", nonce,
                        "username", "testadmin",
                        "password", ADMIN_PASSWORD,
                        "admin", true,
                        "mac", registrationMac))
                .get("access_token");
    assertThat(adminToken).isNotBlank();
    awaitProfileIndex();
  }

  /**
   * A fresh Synapse database builds the unique index on {@code profiles.full_user_id} in a
   * background update, several seconds after startup. Until then reactivation fails with a 500
   * (sqlite: "ON CONFLICT clause does not match any PRIMARY KEY or UNIQUE constraint" in {@code
   * create_profile}). A production homeserver has had that index for a long time, so the test waits
   * for it instead of measuring Synapse's startup.
   */
  private static void awaitProfileIndex() throws Exception {
    var deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    while (true) {
      var pending =
          SYNAPSE.execInContainer(
              "python",
              "-c",
              "import sqlite3; c = sqlite3.connect('/data/homeserver.db'); print(c.execute("
                  + "\"SELECT COUNT(*) FROM background_updates"
                  + " WHERE update_name = 'profiles_full_user_id_key_idx'\").fetchone()[0])");
      if (pending.getExitCode() == 0 && "0".equals(pending.getStdout().trim())) {
        return;
      }
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException(
            "Synapse did not finish building its profile index: " + pending.getStderr());
      }
      Thread.sleep(500);
    }
  }

  @Test
  void anAccountDeactivatedWithoutErasureIsReactivatedWithTheNewDisplayName() throws Exception {
    var service = service();
    var userId = service.createUserId("kept-name", "first-secret", "Beratung 3");
    assertThat(userId).isEqualTo("@kept-name:" + SERVER_NAME);

    post("/_synapse/admin/v1/deactivate/" + userId, Map.of("erase", false));
    assertThat(adminView(userId)).containsEntry("deactivated", true).containsEntry("erased", false);

    assertThat(service.createUserId("kept-name", "second-secret", "Beratung 7")).isEqualTo(userId);
    assertThat(adminView(userId))
        .containsEntry("deactivated", false)
        .containsEntry("displayname", "Beratung 7");
  }

  @Test
  void anErasedAccountStaysErasedAndItsUsernameStaysTaken() throws Exception {
    var service = service();
    var userId = service.createUserId("erased-name", "first-secret", "Beratung 3");

    // The way ORISO deletes a consultant: deactivated and erased.
    post("/_synapse/admin/v1/deactivate/" + userId, Map.of("erase", true));

    assertThatThrownBy(() -> service.createUserId("erased-name", "second-secret", "Beratung 7"))
        .isInstanceOf(MatrixErasedAccountException.class);
    assertThat(adminView(userId)).containsEntry("deactivated", true).containsEntry("erased", true);
  }

  private static MatrixSynapseService service() {
    var config = new MatrixConfig();
    config.setApiUrl(baseUrl);
    config.setServerName(SERVER_NAME);
    config.setRegistrationSharedSecret(REGISTRATION_SECRET);
    config.setAdminUsername("testadmin");
    config.setAdminPassword(ADMIN_PASSWORD);
    return new MatrixSynapseService(
        config,
        HTTP,
        HTTP,
        mock(MatrixRoomClient.class),
        mock(MatrixMediaClient.class),
        MatrixIdentifierRedactor.withKey("public-disposable-log-pseudonym-fixture"));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> adminView(String userId) {
    return HTTP.exchange(
            baseUrl + "/_synapse/admin/v2/users/{userId}",
            HttpMethod.GET,
            new HttpEntity<>(headers()),
            Map.class,
            userId)
        .getBody();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> post(String path, Map<String, Object> body) {
    var response =
        HTTP.exchange(
            baseUrl + path, HttpMethod.POST, new HttpEntity<>(body, headers()), Map.class);
    return response.getBody() == null ? Map.of() : response.getBody();
  }

  private static HttpHeaders headers() {
    var headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (adminToken != null) {
      headers.setBearerAuth(adminToken);
    }
    return headers;
  }
}
