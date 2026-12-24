package de.caritas.cob.userservice.api.config.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

class ReplicaSafetyMetricsTest {

  @Test
  void shouldExposeConfiguredCeilingAndInventoryWithoutSensitiveTags() throws Exception {
    var registry = new SimpleMeterRegistry();

    newMetrics(registry, 2, 1);

    assertThat(registry.get("userservice.replica.configured").gauge().value()).isEqualTo(2);
    assertThat(registry.get("userservice.replica.supported.max").gauge().value()).isEqualTo(1);
    assertThat(registry.get("userservice.replica.constraint.violated").gauge().value())
        .isEqualTo(1);
    assertThat(
            registry
                .get("userservice.replica.local_state.components")
                .tag("status", "blocker")
                .gauge()
                .value())
        .isEqualTo(9);
    assertThat(
            registry
                .get("userservice.replica.local_state.risks")
                .tag("risk", "duplicate-side-effect")
                .gauge()
                .value())
        // +1 (ORISO-Admin#1366): the in-memory error mail limit of DeleteUserAnonymousService.
        // +1 (US#1737): the per-replica holding-room repair guard of
        // AgencyPreAssignmentRoomService.
        .isEqualTo(4);
    assertThat(
            registry
                .get("userservice.replica.local_state")
                .tags(
                    "component",
                    "matrix-browser-login-locks",
                    "owner",
                    "identity-profile",
                    "risk",
                    "correctness",
                    "status",
                    "blocker")
                .gauge()
                .value())
        .isEqualTo(1);
    assertThat(
            registry
                .get("userservice.scheduler.registered")
                .tags(
                    "task",
                    "EnquiryNotificationScheduler.sendEmailNotificationsForOpenEnquiries()",
                    "owner",
                    "notifications",
                    "risk",
                    "duplicate-side-effect",
                    "status",
                    "bounded")
                .gauge()
                .value())
        .isEqualTo(1);
    assertThat(
            registry
                .get("userservice.scheduler.registered")
                .tags(
                    "task",
                    "GroupChatMatrixCleanupScheduler.retryRepairs()",
                    "owner",
                    "sessions-group-chat",
                    "risk",
                    "duplicate-side-effect",
                    "status",
                    "bounded")
                .gauge()
                .value())
        .isEqualTo(1);
    assertThat(
            registry
                .get("userservice.scheduler.registered")
                .tags(
                    "task",
                    "DpaInviteReconciliation.reconcile()",
                    "owner",
                    "agency-tenant",
                    "risk",
                    "correctness",
                    "status",
                    "safe")
                .gauge()
                .value())
        .isEqualTo(1);
    assertThat(registry.getMeters())
        .allSatisfy(
            meter ->
                assertThat(meter.getId().getTags().toString().toLowerCase())
                    .doesNotContain(
                        "@alice",
                        "!room:",
                        "user-123",
                        "message-123",
                        "secret",
                        "access-token-value"));
  }

  private ReplicaSafetyMetrics newMetrics(
      SimpleMeterRegistry registry, int configured, int supported) {
    return new ReplicaSafetyMetrics(
        registry, new ObjectMapper(), new DefaultResourceLoader(), configured, supported);
  }
}
