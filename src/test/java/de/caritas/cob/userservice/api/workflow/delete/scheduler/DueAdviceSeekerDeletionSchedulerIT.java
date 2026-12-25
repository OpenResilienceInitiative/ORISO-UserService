package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.DeletionSetting;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DeletionSettingRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import de.caritas.cob.userservice.api.workflow.delete.service.WorkflowErrorMailService;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * ORISO-Frontend#2974 with the real settings, lifecycle, claim and database: the platform admin's
 * window decides when a deleted account and its chats go.
 */
@SpringBootTest
@TestPropertySource(
    properties = {"spring.profiles.active=testing", "user.account.due.deleteworkflow.cron=-"})
@AutoConfigureTestDatabase(replace = Replace.NONE)
class DueAdviceSeekerDeletionSchedulerIT {

  private static final String KEY = "deletion.adviceSeekerAccount.readWindow";
  private static final String ROOM = "!counselling:matrix.test";

  @Autowired private DueAdviceSeekerDeletionScheduler scheduler;
  @Autowired private DeletionLifecycleService lifecycle;
  @Autowired private DeletionSettingRepository settings;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private ConsultantRepository consultants;
  @Autowired private CaseHandoverRequestRepository handovers;

  @MockitoBean private KeycloakService keycloakService;
  @MockitoBean private MatrixSynapseService matrixSynapseService;
  @MockitoBean private WorkflowErrorMailService workflowErrorMailService;

  private User seeker;
  private Long sessionId;
  private User otherSeeker;
  private Long otherSessionId;

  @BeforeEach
  void anAdviceSeekerWithAChat() {
    when(matrixSynapseService.purgeRoom(ROOM)).thenReturn(true);
    seeker = anAdviceSeeker();
    otherSeeker = anAdviceSeeker();
    otherSessionId = aChatOf(otherSeeker, "!other:matrix.test");
    sessionId = aChatOf(seeker, ROOM);
  }

  private User anAdviceSeeker() {
    var user = new User(UUID.randomUUID().toString(), null, "enc.seeker", "seeker@test.de", true);
    user.setTenantId(1L);
    user.setLanguageCode(LanguageCode.de);
    return users.save(user);
  }

  private Long aChatOf(User user, String room) {
    return sessions
        .save(
            Session.builder()
                .user(user)
                .consultingTypeId(1)
                .registrationType(RegistrationType.REGISTERED)
                .postcode("12345")
                .agencyId(1L)
                .languageCode(LanguageCode.de)
                .isConsultantDirectlySet(false)
                .status(SessionStatus.IN_PROGRESS)
                .matrixRoomId(room)
                .build())
        .getId();
  }

  @AfterEach
  void cleanUp() {
    handovers.findAll().stream()
        .filter(
            handover -> List.of(sessionId, otherSessionId).contains(handover.getSession().getId()))
        .forEach(handovers::delete);
    sessions.deleteAllById(List.of(sessionId, otherSessionId));
    users.deleteAllById(List.of(seeker.getUserId(), otherSeeker.getUserId()));
    settings.deleteById(KEY);
  }

  @Test
  void theAccountAndItsChatStayUntilTheWindowIsOver_andGoWithTheNextRun() {
    store("PT1M");
    delete();

    scheduler.deleteDue();
    assertThat(users.findById(seeker.getUserId())).isPresent();
    assertThat(sessions.findById(sessionId)).isPresent();
    verify(matrixSynapseService, never()).purgeRoom(ROOM);

    letTheWindowPass();
    scheduler.deleteDue();

    assertThat(users.findById(seeker.getUserId())).isEmpty();
    assertThat(sessions.findById(sessionId)).isEmpty();
    verify(matrixSynapseService).purgeRoom(ROOM);
  }

  @Test
  void immediatelyMeansTheNextRun() {
    store("PT0S");
    delete();

    scheduler.deleteDue();

    assertThat(users.findById(seeker.getUserId())).isEmpty();
    assertThat(sessions.findById(sessionId)).isEmpty();
  }

  @Test
  void aShorterSettingDoesNotPullARunningDeletionForward() {
    store("P7D");
    delete();
    store("PT0S");

    scheduler.deleteDue();

    assertThat(users.findById(seeker.getUserId())).isPresent();
    assertThat(sessions.findById(sessionId)).isPresent();
  }

  /**
   * The handover row points at the chat and the database refuses to delete a chat with one, so the
   * row has to go first; otherwise the account would stay for good.
   */
  @Test
  void anAccountWhoseChatWasHandedOverGoesToo() {
    var ownHandover = recordAHandover(sessionId);
    var someoneElsesHandover = recordAHandover(otherSessionId);
    store("PT0S");
    delete();

    scheduler.deleteDue();

    assertThat(handovers.findById(ownHandover)).isEmpty();
    assertThat(handovers.findById(someoneElsesHandover)).isPresent();
    assertThat(sessions.findById(otherSessionId)).isPresent();
    assertThat(sessions.findById(sessionId)).isEmpty();
    assertThat(users.findById(seeker.getUserId())).isEmpty();
    verify(workflowErrorMailService, never()).buildAndSendErrorMail(anyList());
  }

  private Long recordAHandover(Long chatId) {
    var colleague = consultants.findAll().iterator().next();
    return handovers
        .save(
            CaseHandoverRequest.builder()
                .session(sessions.findById(chatId).orElseThrow())
                .requesterConsultant(colleague)
                .reasonCode("ILLNESS")
                .reasonLabel("ILLNESS")
                .explanation("")
                .status(CaseHandoverRequest.Status.GRANTED)
                .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
                .clientConsentRequired(false)
                .clientConsent(CaseHandoverConsentMode.NONE)
                .policyAuthority("TENANT")
                .auditOutcome("GRANTED")
                .createdAt(LocalDateTime.now(ZoneOffset.UTC))
                .tenantId(1L)
                .build())
        .getId();
  }

  private void store(String window) {
    settings.save(new DeletionSetting(KEY, window, null, null));
  }

  private void delete() {
    var user = users.findById(seeker.getUserId()).orElseThrow();
    lifecycle.beginUserDeletion(user, user.getUserId());
    users.save(user);
  }

  private void letTheWindowPass() {
    var user = users.findById(seeker.getUserId()).orElseThrow();
    user.setDeletionReadOnlyUntil(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
    users.save(user);
  }
}
