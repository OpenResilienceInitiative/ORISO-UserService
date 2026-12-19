package de.caritas.cob.userservice.api.service.lifecycle;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.model.Session;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes lifecycle events (ADR-034) to the topic exchange {@code oriso.lifecycle}, so add-ons
 * can delete their own data when the UserService deleted a user or a session, link data stored
 * before a registration to the new account, and react to counsellor interactions in a session.
 *
 * <p>Delivery is best effort on purpose: the core deletion is the priority. A publishing failure is
 * logged at ERROR with the event id and type and never fails or rolls back the deletion. The price
 * is that an add-on may miss an event (broker down, missing permission) and keep orphaned data
 * until it reconciles on its own, e.g. through {@code GET /users/addon-context} answering 404.
 *
 * <p>Inside a transaction the event is sent only after the commit, so a deletion that is rolled
 * back never announces itself. Payloads carry ids only, never personal data.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LifecycleEventPublisher {

  public static final String USER_DELETED = "user.deleted";
  public static final String SESSION_DELETED = "session.deleted";
  public static final String USER_REGISTERED = "user.registered";
  public static final String SESSION_INTERACTION = "session.interaction";
  public static final String ROLE_ASKER = "asker";
  public static final String ROLE_CONSULTANT = "consultant";

  private static final Long LEGACY_TENANT = 1L;

  private final @NonNull AmqpTemplate amqpTemplate;
  private final ObjectMapper objectMapper = new ObjectMapper();

  @Value("${lifecycle.events.enabled:true}")
  private boolean lifecycleEventsEnabled;

  @Value("${lifecycle.rabbitmq.exchange.name:oriso.lifecycle}")
  private String exchangeName;

  /** The ids of a session, captured while its row still exists. */
  public record DeletedSession(Long tenantId, Long sessionId, String askerId, Long agencyId) {

    public static DeletedSession of(Session session) {
      var user = session.getUser();
      return new DeletedSession(
          session.getTenantId(),
          session.getId(),
          user == null ? null : user.getUserId(),
          session.getAgencyId());
    }
  }

  /**
   * Announces that an account was deleted.
   *
   * @param tenantId the tenant of the account, {@code null} for legacy rows of tenant one
   * @param userId the Keycloak id of the account
   * @param role {@link #ROLE_ASKER} or {@link #ROLE_CONSULTANT}
   */
  public void userDeleted(Long tenantId, String userId, String role) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("userId", userId);
    fields.put("role", role);
    publish(USER_DELETED, tenantId, fields);
  }

  /**
   * Announces that a session was deleted.
   *
   * @param session the ids of the deleted session
   */
  public void sessionDeleted(DeletedSession session) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("sessionId", session.sessionId());
    fields.put("askerId", session.askerId());
    fields.put("agencyId", session.agencyId());
    publish(SESSION_DELETED, session.tenantId(), fields);
  }

  /**
   * Announces a new advice seeker account that a registration add-on prepared.
   *
   * @param tenantId the tenant of the account, {@code null} for legacy tenant one
   * @param userId the Keycloak id of the account
   * @param registrationRef the opaque reference the add-on handed to the registration
   */
  public void userRegistered(Long tenantId, String userId, String registrationRef) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("userId", userId);
    fields.put("registrationRef", registrationRef);
    publish(USER_REGISTERED, tenantId, fields);
  }

  /**
   * Announces that a counsellor interacted with a session. Carries no content and no advice seeker
   * identifiers beyond the session id.
   *
   * @param interaction the ids of the interaction
   */
  public void sessionInteraction(SessionInteraction interaction) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("sessionId", interaction.sessionId());
    fields.put("agencyId", interaction.agencyId());
    fields.put("consultantId", interaction.consultantId());
    fields.put("interactionType", interaction.interactionType());
    if (interaction.appointmentId() != null) {
      fields.put("appointmentId", interaction.appointmentId());
    }
    publish(SESSION_INTERACTION, interaction.tenantId(), interaction.occurredAt(), fields);
  }

  /**
   * The ids of a counsellor interaction in a session. {@code appointmentId} is set for appointments
   * only and left out of the payload when empty.
   *
   * <p>An appointment interaction carries ids only, no time: appointment start, end and kind are
   * stored encrypted (ADR-042 §4) and stay out of the event by design (#1837, Frank, 19 Dec 2026).
   * Unlike every other event, its envelope has no {@code occurredAt}, so a consumer must treat that
   * field as optional for {@code interactionType=appointment}. The add-on reads the time through
   * the appointment API of the conversation ({@code GET /users/sessions/{sessionId}/appointments},
   * open to the conversation's counsellor and asker only). An appointment moved after it ended is
   * announced again with the same ids, so a consumer keys its entry by {@code appointmentId} and
   * reads the time anew each time. The delivery time still tells a subscriber roughly when the
   * appointment ended (the job runs every few minutes).
   */
  public record SessionInteraction(
      Long tenantId,
      Long sessionId,
      Long agencyId,
      String consultantId,
      String interactionType,
      Instant occurredAt,
      String appointmentId) {

    public static final String APPOINTMENT = "appointment";

    public SessionInteraction(
        Long tenantId,
        Long sessionId,
        Long agencyId,
        String consultantId,
        String interactionType,
        Instant occurredAt) {
      this(tenantId, sessionId, agencyId, consultantId, interactionType, occurredAt, null);
    }

    /** An appointment that has ended: ids only, no time (ADR-042 §4). */
    public static SessionInteraction appointment(
        Long tenantId, Long sessionId, Long agencyId, String consultantId, String appointmentId) {
      return new SessionInteraction(
          tenantId, sessionId, agencyId, consultantId, APPOINTMENT, null, appointmentId);
    }
  }

  private void publish(String type, Long tenantId, Map<String, Object> fields) {
    publish(type, tenantId, Instant.now(), fields);
  }

  private void publish(String type, Long tenantId, Instant occurredAt, Map<String, Object> fields) {
    if (!lifecycleEventsEnabled) {
      return;
    }
    var id = UUID.randomUUID().toString();
    try {
      var payload = new LinkedHashMap<String, Object>();
      payload.put("id", id);
      payload.put("type", type);
      if (occurredAt != null) {
        payload.put("occurredAt", occurredAt.toString());
      }
      payload.put("tenantId", tenantId == null ? LEGACY_TENANT : tenantId);
      payload.putAll(fields);
      var body = objectMapper.writeValueAsBytes(payload);
      if (TransactionSynchronizationManager.isSynchronizationActive()) {
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void afterCommit() {
                send(id, type, body);
              }
            });
      } else {
        send(id, type, body);
      }
    } catch (Exception e) {
      logFailure(id, type, e);
    }
  }

  private void send(String id, String type, byte[] body) {
    try {
      amqpTemplate.send(
          exchangeName,
          type,
          MessageBuilder.withBody(body)
              .setContentType(MessageProperties.CONTENT_TYPE_JSON)
              .setContentEncoding("UTF-8")
              .setMessageId(id)
              .setType(type)
              .build());
    } catch (Exception e) {
      logFailure(id, type, e);
    }
  }

  private static void logFailure(String id, String type, Exception e) {
    log.error("Could not publish lifecycle event {} of type {}", id, type, e);
  }
}
