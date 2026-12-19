package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionListService;
import java.util.List;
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

/**
 * #774 follow-up: the Live Chat queue is cross-tenant, and an accepted chat keeps the guest's
 * tenant. It must still be in the accepting counsellor's own conversations; otherwise it is in no
 * list at all while it is running.
 */
@SpringBootTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"multitenancy.enabled=true"})
@Import(TenantFixtures.class)
@WithTenant(AcceptedLiveChatOfAnotherTenantListIT.COUNSELLOR_TENANT)
class AcceptedLiveChatOfAnotherTenantListIT {

  static final long COUNSELLOR_TENANT = 1L;
  private static final long GUEST_TENANT = 2L;
  private static final long GUEST_AGENCY = 9801L;

  @Autowired private TenantFixtures fixtures;

  @Autowired private ConsultantSessionListService lists;

  @Autowired private SessionRepository sessionRepository;
  @Autowired private JdbcTemplate jdbcTemplate;

  private Consultant counsellor;

  @BeforeEach
  void seedCounsellor() {
    counsellor = fixtures.consultant(COUNSELLOR_TENANT);
  }

  @AfterEach
  void removeSeededRows() {
    fixtures.removeAll();
  }

  @Test
  void acceptedLiveChatOfAnotherTenantIsInTheCounsellorsOwnConversations() {
    var liveChat = acceptedSessionOfGuestTenant(RegistrationType.ANONYMOUS);

    // The cause: the counsellor's tenant hides the guest's session from the plain list query.
    assertThat(sessionRepository.findByConsultantAndStatus(counsellor, SessionStatus.IN_PROGRESS))
        .extracting(Session::getId)
        .doesNotContain(liveChat.getId());

    assertThat(listedSessionIds()).contains(liveChat.getId());
  }

  @Test
  void registeredSessionOfAnotherTenantStaysOutOfTheList() {
    var registered = acceptedSessionOfGuestTenant(RegistrationType.REGISTERED);

    assertThat(listedSessionIds()).doesNotContain(registered.getId());
  }

  private List<Long> listedSessionIds() {
    return lists
        .retrieveSessionsForAuthenticatedConsultant(
            counsellor, SessionListQueryParameter.builder().sessionStatus(2).count(100).build())
        .getSessions()
        .stream()
        .map(ConsultantSessionResponseDTO::getSession)
        .map(dto -> dto.getId())
        .toList();
  }

  private Session acceptedSessionOfGuestTenant(RegistrationType registrationType) {
    var session = fixtures.session(fixtures.adviceSeeker(GUEST_TENANT), GUEST_AGENCY, counsellor);
    // The column is write-once for the entity, and the fixture writes REGISTERED.
    jdbcTemplate.update(
        "UPDATE session SET registration_type = ? WHERE id = ?",
        registrationType.name(),
        session.getId());
    return session;
  }
}
