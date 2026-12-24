package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#2974 through the real controller and Spring Security: the counsellor on the case
 * can read what was discussed in an ended supervision; the advice seeker never learns of the room.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
@Transactional
class SupervisionHistoryIT {

  private static final String ROOM = "!ended-supervision:example";

  @Autowired private MockMvc mvc;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private SessionRepository sessionRepository;
  @Autowired private SessionSupervisorRepository sessionSupervisorRepository;

  @MockitoBean private AuthenticatedUser authenticatedUser;
  @MockitoBean private MatrixSynapseService matrixSynapseService;

  private Session session;
  private Consultant owner;
  private Consultant formerSupervisor;

  @BeforeEach
  void aCaseWithAnEndedSupervision() {
    var counsellors =
        StreamSupport.stream(consultantRepository.findAll().spliterator(), false)
            .filter(c -> c.getDeleteDate() == null)
            .limit(2)
            .toList();
    owner = counsellors.get(0);
    formerSupervisor = counsellors.get(1);
    session =
        StreamSupport.stream(sessionRepository.findAll().spliterator(), false)
            .filter(s -> s.getUser() != null)
            .findFirst()
            .orElseThrow();
    session.setConsultant(owner);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setMatrixRoomId("!client:example");
    sessionRepository.save(session);
    sessionSupervisorRepository.save(
        SessionSupervisor.builder()
            .session(session)
            .supervisorConsultant(formerSupervisor)
            .addedByConsultant(owner)
            .addedDate(LocalDateTime.of(2026, 11, 1, 9, 0))
            .removedDate(LocalDateTime.of(2026, 12, 1, 9, 0))
            .isActive(false)
            .matrixRoomId(ROOM)
            .build());
  }

  @Test
  void theCounsellorOnTheCaseGetsTheRoom_withoutAnyName() throws Exception {
    historyFor(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(1)))
        .andExpect(jsonPath("$[0].length()").value(2))
        .andExpect(jsonPath("$[0].matrixRoomId").value(ROOM))
        .andExpect(jsonPath("$[0].endedAt").isNotEmpty());
  }

  @Test
  void theFormerSupervisorIsRefused() throws Exception {
    historyFor(formerSupervisor).andExpect(status().isForbidden());
  }

  @Test
  void theAdviceSeekerOfTheCaseIsRefused() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn(session.getUser().getUserId());
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.USER.getValue()));

    for (var prefix : List.of("", "/service")) {
      history(prefix, AuthorityValue.USER_DEFAULT).andExpect(status().isForbidden());
      history(prefix, AuthorityValue.ANONYMOUS_DEFAULT).andExpect(status().isForbidden());
    }
  }

  private ResultActions historyFor(Consultant consultant) throws Exception {
    when(authenticatedUser.getUserId()).thenReturn(consultant.getId());
    when(authenticatedUser.getUsername()).thenReturn(consultant.getUsername());
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.CONSULTANT.getValue()));
    return history("", AuthorityValue.CONSULTANT_DEFAULT);
  }

  private ResultActions history(String prefix, String authority) throws Exception {
    return mvc.perform(
        get(prefix + "/users/sessions/{id}/supervisors/history", session.getId())
            .with(jwt().authorities(new SimpleGrantedAuthority(authority))));
  }
}
