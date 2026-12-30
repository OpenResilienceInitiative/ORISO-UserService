package de.caritas.cob.userservice.api.adapters.matrix.config;

import jakarta.validation.constraints.AssertTrue;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/** Configuration for Matrix Synapse integration. */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties(prefix = "matrix")
public class MatrixConfig {

  // No defaults: MATRIX_API_URL, MATRIX_REGISTRATION_SHARED_SECRET and MATRIX_SERVER_NAME come from
  // the environment; ConfigurationValidator refuses to start without the URL and the secret.
  private String apiUrl;
  private String registrationSharedSecret;
  private String serverName;
  private String adminUsername;
  private String adminPassword;

  /**
   * Externally provisioned Synapse admin token used only by availability GET requests. The token
   * itself has admin privileges; this path never logs in, registers accounts or renews it.
   */
  private String availabilityAdminAccessToken;

  /**
   * Q6 (ORISO-Frontend#2337): new rooms are always created encrypted. The property is kept so
   * deployments that set it to {@code true} keep working, but {@code false} is refused at startup:
   * otherwise counselling chats would silently be created unencrypted. The Helm chart refuses it as
   * well; this covers a service started any other way.
   */
  @AssertTrue(
      message =
          "matrix.encryptionEnabled (MATRIX_ENCRYPTION_ENABLED) must not be false: new counselling"
              + " rooms must be created encrypted (ORISO-Frontend#2337). Remove the override or"
              + " set it to true.")
  private boolean encryptionEnabled = true;

  /**
   * When {@code true}, consultant live-chat availability is derived from real-time Matrix presence.
   * Set to {@code false} when presence must be treated as unavailable, for example when consultant
   * clients do not keep a Matrix sync open.
   */
  private boolean presenceEnabled = true;

  /**
   * Maximum time since a consultant's last Matrix activity for them to still count as "available"
   * for live chat. Matrix presence is sticky (a closed client lingers as {@code online}/{@code
   * unavailable} for a long time), so availability is based on {@code last_active_ago} rather than
   * the presence string alone. Defaults to 5 minutes.
   */
  private long presenceActiveThresholdMs = 300_000L;

  /**
   * Gets the full API URL for a given endpoint.
   *
   * @param endpoint the endpoint path
   * @return the full URL
   */
  public String getApiUrl(String endpoint) {
    return apiUrl + endpoint;
  }
}
