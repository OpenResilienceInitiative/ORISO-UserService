package de.caritas.cob.userservice.api.config.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ReplicaSafetyInventoryContractTest {

  private static final Set<String> REQUIRED_COMPONENTS =
      Set.of(
          "email-template-cache",
          "agency-holding-room-repair-guard",
          "matrix-access-token-cache",
          "matrix-feed-signal-coalescer",
          "internal-group-chat-recipient-scope-cache",
          "matrix-browser-login-locks",
          "matrix-sync-token-cache",
          "matrix-presence-cache",
          "matrix-admin-token-cache",
          "matrix-impersonation-token-cache",
          "matrix-room-session-map",
          "matrix-room-users-map",
          "matrix-sync-loop",
          "notification-active-view-map",
          "caffeine-cache-manager",
          "agency-cache",
          "consulting-type-cache",
          "application-settings-cache",
          "email-branding-cache",
          "tenant-cache",
          "tenant-admin-cache",
          "topics-cache",
          "operator-dpa-content-cache",
          "platform-operator-organisation-cache",
          "traeger-organisation-cache",
          "account-invite-reservation-release-scheduler",
          "account-invite-expiry-number-release-scheduler",
          "account-invite-dpa-reconciliation-scheduler",
          "matrix-displayname-reconciliation",
          "dpa-signed-notice-admin-recovery",
          "dpa-signed-notice-exact-outbox",
          "case-handover-policy-cache-refresh",
          "live-chat-queue-policy-refresh",
          "expired-live-chat-queue-cleanup",
          "case-handover-co-access-expiry",
          "case-handover-matrix-repair",
          "agency-enquiry-access-revocation",
          "agency-department-membership",
          "enquiry-rejection-repair",
          "inquiry-acceptance-notice-retry",
          "call-share-link-sweep",
          "direct-invitation-expiry-sweep",
          "enquiry-notification-scheduler",
          "group-chat-deactivation-scheduler",
          "group-chat-admission-retry",
          "group-chat-admission-matrix-repair",
          "pending-session-deletion-scheduler",
          "calendar-appointment-room-expiry",
          "group-chat-matrix-cleanup",
          "anonymous-deactivation-scheduler",
          "personal-appointment-reminders",
          "group-chat-reminder-scheduler",
          "appointment-request-expiry-scheduler",
          "absence-appointment-sweep-scheduler",
          "calendar-conflict-sweep-scheduler",
          "absence-yearly-check-scheduler",
          "session-interaction-debounce",
          "group-appointment-mail-scheduler",
          "service-notice-mail-scheduler",
          "inactive-account-notification-scheduler",
          "account-deletion-scheduler",
          "due-advice-seeker-deletion-scheduler",
          "account-inactivity-expiry",
          "account-inactivity-bootstrap",
          "anonymous-deletion-scheduler",
          "registered-only-deletion-scheduler",
          "temporary-account-deletion-scheduler",
          "handshake-expiry-scheduler",
          "support-room-expiry-scheduler",
          "reply-email-delivery-scheduler",
          "reply-email-tenant-rotation",
          "event-notification-retention-scheduler",
          "statistics-feature-gate-cache",
          "statistics-retention-scheduler",
          "deleted-unit-invite-retry-scheduler",
          "account-invite-retention-scheduler",
          "team-discussion-retention-scheduler",
          "call-observation-retention-scheduler",
          "call-binding-retention-scheduler",
          "case-handover-retention-scheduler",
          "team-discussion-orphan-cleanup-scheduler",
          "agency-deletion-audit-pull-scheduler",
          "team-discussion-access-repair",
          "consultant-chat-identity-backfill",
          "consultant-chat-identity-backfill-state",
          "team-session-read-only-repair",
          "case-sharing-model-snapshot",
          "statistics-dashboard-snapshot-scheduler",
          "calendar-import-scheduler",
          "calendar-visibility-policy-cache",
          "live-chat-acceptance-cache",
          "appointment-statistics-scheduler",
          "appointment-retention-scheduler",
          "appointment-key-rotation-scheduler",
          "appointment-data-key-cache",
          "appointment-statistics-walk-cursor",
          "appointment-statistics-deferred-tenants",
          "appointment-encryption-maintenance-scheduler",
          "anonymous-deletion-error-mail-fallback");

  @Test
  void shouldInventoryEveryKnownReplicaLocalComponentWithAnActionableSignal() throws Exception {
    var resource =
        getClass().getClassLoader().getResourceAsStream("replica-safety-components.json");

    assertThat(resource).as("replica-safety inventory").isNotNull();

    var objectMapper = new ObjectMapper();
    var catalog = objectMapper.readTree(resource);
    assertThat(catalog.path("targetArchitecture").asText())
        .isEqualTo(
            "Matrix chat + ORISO frontend + ORISO-controlled Element Call/MatrixRTC fork + LiveKit");
    List<Map<String, Object>> components =
        objectMapper.convertValue(catalog.path("components"), new TypeReference<>() {});
    var ids =
        components.stream()
            .map(component -> (String) component.get("id"))
            .collect(Collectors.toSet());

    assertThat(ids).containsExactlyInAnyOrderElementsOf(REQUIRED_COMPONENTS);
    assertThat(ids).hasSameSizeAs(components);
    assertThat(components)
        .allSatisfy(
            component -> {
              assertThat(component)
                  .containsKeys(
                      "id",
                      "kind",
                      "source",
                      "owner",
                      "risk",
                      "decision",
                      "components",
                      "signals",
                      "status");
              assertThat(component.get("id")).asString().isNotBlank();
              assertThat(component.get("source")).asString().isNotBlank();
              assertThat(component.get("owner")).asString().isNotBlank();
              assertThat(component.get("decision")).asString().isNotBlank();
              assertThat((List<?>) component.get("components")).isNotEmpty();
              assertThat((List<?>) component.get("signals")).isNotEmpty();
              assertThat(component.get("kind")).isIn("local-state", "scheduler");
              assertThat(component.get("risk"))
                  .isIn("performance", "correctness", "duplicate-side-effect");
              assertThat(component.get("status")).isIn("safe", "bounded", "blocker");
              assertThat(component.toString().toLowerCase())
                  .doesNotContain("rocket.chat", "rocketchat", "jitsi");
            });
  }
}
