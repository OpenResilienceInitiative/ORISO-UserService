package de.caritas.cob.userservice.api.service.handshake;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakAuthClient;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.HandshakeSession;
import de.caritas.cob.userservice.api.model.HandshakeSession.HandshakeStatus;
import de.caritas.cob.userservice.api.port.out.HandshakeSessionRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.IdentitySecondFactor;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a refused confirmation leaves in the database, with real transactions: the refusal is an
 * exception, and the attempt counter and the audit entry must outlive it.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(
    properties = {"spring.profiles.active=testing", "handshake.max-confirm-attempts=3"})
@Import(HandshakeService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class HandshakeConfirmRejectionIT {

  private static final String COUNTERPART = "counterpart";
  private static final long TENANT = 7L;

  @Autowired private HandshakeService handshakes;
  @Autowired private HandshakeSessionRepository sessions;
  @Autowired private JdbcTemplate jdbc;

  @MockitoBean private KeycloakAuthClient keycloak;
  @MockitoBean private IdentityClient identity;
  @MockitoBean private IdentityClientConfig identityConfig;
  @MockitoBean private IdentitySecondFactor secondFactor;
  @MockitoBean private ScheduledTaskClaimService claims;
  @MockitoBean private HandshakeCompletionHandler handler;

  private final String id = UUID.randomUUID().toString();

  @BeforeEach
  void setUp() {
    when(keycloak.verifyIgnoringOtp(any(), eq("right"))).thenReturn(true);
    when(handler.supports(any())).thenReturn(true);
  }

  @AfterEach
  void tearDown() {
    jdbc.update("DELETE FROM handshake_audit_event WHERE handshake_id = ?", id);
    sessions.deleteById(id);
  }

  @Test
  void aWrongPasswordIsCountedAndAuditedAlthoughTheConfirmationIsRefused() {
    pending(nowInUtc().plusMinutes(5));

    refusedWithWrongPassword();

    assertThat(sessions.findById(id).orElseThrow().getConfirmAttempts()).isEqualTo(1);
    assertThat(events()).containsExactly("CONFIRM_REJECTED");
  }

  @Test
  void theHandshakeLocksAtTheAttemptLimitEvenForTheRightPassword() {
    pending(nowInUtc().plusMinutes(5));

    refusedWithWrongPassword();
    refusedWithWrongPassword();
    refusedWithWrongPassword();

    assertThat(status()).isEqualTo(HandshakeStatus.EXPIRED);
    assertThat(events()).containsExactly("CONFIRM_REJECTED", "CONFIRM_REJECTED", "CONFIRM_LOCKED");
    assertThatThrownBy(() -> handshakes.confirm(counterpart(TENANT), id, "right"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void aCounterpartOfAnotherTenantIsAudited() {
    pending(nowInUtc().plusMinutes(5));

    assertThatThrownBy(() -> handshakes.confirm(counterpart(8L), id, "right"))
        .isInstanceOf(ForbiddenException.class);

    assertThat(status()).isEqualTo(HandshakeStatus.PENDING);
    assertThat(events()).containsExactly("CONFIRM_REJECTED");
  }

  @Test
  void aCounterpartWithoutTheRequiredRoleIsAudited() {
    pending(nowInUtc().plusMinutes(5));
    var counsellor = counterpart(TENANT);
    counsellor.setRoles(Set.of("consultant"));

    assertThatThrownBy(() -> handshakes.confirm(counsellor, id, "right"))
        .isInstanceOf(ForbiddenException.class);

    assertThat(status()).isEqualTo(HandshakeStatus.PENDING);
    assertThat(events()).containsExactly("CONFIRM_REJECTED");
  }

  @Test
  void aLapsedHandshakeIsClosedAndAuditedWhenSomeoneStillConfirmsIt() {
    pending(nowInUtc().minusSeconds(1));

    assertThatThrownBy(() -> handshakes.confirm(counterpart(TENANT), id, "right"))
        .isInstanceOf(BadRequestException.class);

    assertThat(status()).isEqualTo(HandshakeStatus.EXPIRED);
    assertThat(events()).containsExactly("SESSION_NOT_ESTABLISHED");
  }

  /** The other half: when the action itself fails, nothing of the confirmation may stay. */
  @Test
  void aConfirmationWhoseActionIsRefusedStaysPending() {
    pending(nowInUtc().plusMinutes(5));
    doThrow(new ForbiddenException("action refused")).when(handler).onConfirmed(any());

    assertThatThrownBy(() -> handshakes.confirm(counterpart(TENANT), id, "right"))
        .isInstanceOf(ForbiddenException.class);

    assertThat(status()).isEqualTo(HandshakeStatus.PENDING);
    assertThat(events()).isEmpty();
  }

  private void refusedWithWrongPassword() {
    assertThatThrownBy(() -> handshakes.confirm(counterpart(TENANT), id, "wrong"))
        .isInstanceOf(ForbiddenException.class);
  }

  private void pending(LocalDateTime expiry) {
    sessions.save(
        HandshakeSession.builder()
            .id(id)
            .purpose(HandshakePurpose.IDENTITY_GRANT)
            .initiatorId("initiator")
            .counterpartId(COUNTERPART)
            .status(HandshakeStatus.PENDING)
            .createDate(nowInUtc().minusMinutes(1))
            .expiryDate(expiry)
            .tenantId(TENANT)
            .build());
  }

  private HandshakeStatus status() {
    return sessions.findById(id).orElseThrow().getStatus();
  }

  private List<String> events() {
    return jdbc.queryForList(
        "SELECT event FROM handshake_audit_event WHERE handshake_id = ? ORDER BY id",
        String.class,
        id);
  }

  private static AuthenticatedUser counterpart(long tenantId) {
    var user = new AuthenticatedUser();
    user.setUserId(COUNTERPART);
    user.setUsername(COUNTERPART);
    user.setTenantId(tenantId);
    user.setRoles(Set.of("agency-admin"));
    return user;
  }
}
