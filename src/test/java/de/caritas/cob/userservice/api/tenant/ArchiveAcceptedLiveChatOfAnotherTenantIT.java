package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.service.archive.SessionArchiveService;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * #774 follow-up, like {@link FinishAcceptedLiveChatOfAnotherTenantIT}: a counsellor who accepted a
 * Live Chat from another Träger's queue must be able to archive it. The session keeps the guest's
 * tenant, so the counsellor's tenant did not find it and "Archivieren" answered 404.
 */
@SpringBootTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"multitenancy.enabled=true"})
@Import(TenantFixtures.class)
@WithTenant(ArchiveAcceptedLiveChatOfAnotherTenantIT.COUNSELLOR_TENANT)
class ArchiveAcceptedLiveChatOfAnotherTenantIT {

  static final long COUNSELLOR_TENANT = 1L;
  private static final long GUEST_TENANT = 2L;
  private static final long GUEST_AGENCY = 9802L;

  @Autowired private TenantFixtures fixtures;
  @Autowired private SessionArchiveService archiveService;
  @Autowired private JdbcTemplate jdbcTemplate;

  @MockitoBean private AuthenticatedUser caller;
  @MockitoBean private KeycloakService keycloakService;
  @MockitoBean private MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  private Consultant counsellor;

  @BeforeEach
  void seedCounsellor() {
    counsellor = fixtures.consultant(COUNSELLOR_TENANT);
  }

  @AfterEach
  void removeSeededRows() {
    Tenants.acrossAll(() -> jdbcTemplate.update("DELETE FROM live_chat_account_claim"));
    fixtures.removeAll();
  }

  @Test
  void theAssignedCounsellorArchivesTheLiveChatOfAnotherTenantAndEndsItForTheGuest() {
    var liveChat = acceptedSessionOfGuestTenant(RegistrationType.ANONYMOUS, counsellor);
    actAs(counsellor);

    archiveService.archiveSession(liveChat.getId());

    assertThat(statusOf(liveChat)).isEqualTo(SessionStatus.IN_ARCHIVE.getValue());
    // Ended for the guest as "Beenden" does: the guest's access ends.
    verify(keycloakService).deactivateUser(liveChat.getUser().getUserId());
    assertThat(Tenants.acting()).as("the caller's tenant is restored").isEqualTo(COUNSELLOR_TENANT);

    // Brought back, it is an ended chat: the clean-up still takes it.
    archiveService.dearchiveSession(liveChat.getId());

    assertThat(statusOf(liveChat)).isEqualTo(SessionStatus.DONE.getValue());
  }

  @Test
  void anotherCounsellorCannotArchiveIt() {
    var liveChat = acceptedSessionOfGuestTenant(RegistrationType.ANONYMOUS, counsellor);
    actAs(fixtures.consultant(COUNSELLOR_TENANT));

    assertThatThrownBy(() -> archiveService.archiveSession(liveChat.getId()))
        .isInstanceOf(NotFoundException.class);

    assertThat(statusOf(liveChat)).isEqualTo(SessionStatus.IN_PROGRESS.getValue());
  }

  @Test
  void aRegisteredSessionOfAnotherTenantStaysOutOfReach() {
    var registered = acceptedSessionOfGuestTenant(RegistrationType.REGISTERED, counsellor);
    actAs(counsellor);

    assertThatThrownBy(() -> archiveService.archiveSession(registered.getId()))
        .isInstanceOf(NotFoundException.class);

    assertThat(statusOf(registered)).isEqualTo(SessionStatus.IN_PROGRESS.getValue());
  }

  private void actAs(Consultant consultant) {
    when(caller.isConsultant()).thenReturn(true);
    when(caller.getUserId()).thenReturn(consultant.getId());
  }

  private Integer statusOf(Session session) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM session WHERE id = ?", Integer.class, session.getId());
  }

  private Session acceptedSessionOfGuestTenant(
      RegistrationType registrationType, Consultant advisor) {
    var session = fixtures.session(fixtures.adviceSeeker(GUEST_TENANT), GUEST_AGENCY, advisor);
    // The column is write-once for the entity, and the fixture writes REGISTERED.
    jdbcTemplate.update(
        "UPDATE session SET registration_type = ? WHERE id = ?",
        registrationType.name(),
        session.getId());
    return session;
  }
}
