package de.caritas.cob.userservice.api.service.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SupervisionNoticeTemplate;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SupervisionNoticeTemplateRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * FE#1315: the advice seeker is told in her own room that a supervisor of the counselling centre
 * reads along. One notice per session, naming only the counselling centre, never blocking the
 * acceptance.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SupervisionActiveNoticeTest {

  private static final Long SESSION_ID = 42L;
  private static final Long AGENCY_ID = 7L;
  private static final String AGENCY_NAME = "Beratungsstelle Springfield";
  private static final ObjectMapper JSON = new ObjectMapper();

  @InjectMocks private SupervisionActiveNotice notice;

  @Mock private SessionRepository sessionRepository;
  @Mock private SupervisionNoticeTemplateRepository templateRepository;
  @Mock private AgencyService agencyService;
  @Mock private MatrixSessionSystemMessageService systemMessages;
  @Mock private SessionSupervisorRepository sessionSupervisorRepository;

  private Session session;

  @BeforeEach
  void setUp() {
    session = new Session();
    session.setId(SESSION_ID);
    session.setAgencyId(AGENCY_ID);
    session.setMatrixRoomId("!client:oriso");
    session.setLanguageCode(LanguageCode.de);
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(sessionRepository.claimSupervisionActiveNotice(eq(SESSION_ID), any())).thenReturn(1);
    when(agencyService.getAgency(AGENCY_ID))
        .thenReturn(new AgencyDTO().id(AGENCY_ID).name(AGENCY_NAME));
    when(templateRepository.findById(anyString())).thenReturn(Optional.empty());
    when(systemMessages.postSystemMessage(any(), anyString(), anyBoolean())).thenReturn(true);
    when(systemMessages.hasConsultantMatrixIdentity(session)).thenReturn(true);
    when(sessionSupervisorRepository.countBySessionIdAndIsActiveTrue(SESSION_ID)).thenReturn(1L);
  }

  @AfterEach
  void clearSynchronization() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void announce_Should_postOneSupervisionActiveSystemMessage_intoTheClientRoom_asTheCounsellor()
      throws Exception {
    notice.announce(SESSION_ID);

    var body = ArgumentCaptor.forClass(String.class);
    verify(systemMessages).postSystemMessage(eq(session), body.capture(), eq(true));
    assertThat(body.getValue()).startsWith("[SYSTEM_NOTIFICATION]");
    Map<String, Object> payload = payloadOf(body.getValue());
    assertThat(payload.get("type")).isEqualTo("SUPERVISION_ACTIVE");
    assertThat(payload.get("agencyName")).isEqualTo(AGENCY_NAME);
    assertThat((String) payload.get("description"))
        .startsWith("In dieser Beratung liest bei " + AGENCY_NAME + " eine erfahrene Supervisor:in")
        .doesNotContain("{{");
  }

  @Test
  void announce_Should_nameOnlyTheCounsellingCentre_neverAPerson() throws Exception {
    notice.announce(SESSION_ID);

    var body = ArgumentCaptor.forClass(String.class);
    verify(systemMessages).postSystemMessage(any(), body.capture(), anyBoolean());
    // The payload carries exactly these keys: no username, no supervisor, no consultant.
    assertThat(payloadOf(body.getValue()).keySet())
        .containsExactlyInAnyOrder("type", "agencyName", "description");
  }

  @Test
  void announce_Should_postNothing_whenTheSessionWasAlreadyAnnounced() {
    // A re-assignment or a case handover attaches the next standing supervisor: the claim finds
    // the marker set and the advice seeker is not told a second time.
    when(sessionRepository.claimSupervisionActiveNotice(eq(SESSION_ID), any())).thenReturn(0);

    notice.announce(SESSION_ID);

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
  }

  @Test
  void announce_Should_neverThrow_andKeepTheClaim_whenMatrixDoesNotConfirmTheMessage() {
    // The Matrix client turns a read timeout after Synapse stored the event into the same "error"
    // as a refusal. Releasing here could tell her twice; at most once wins.
    when(systemMessages.postSystemMessage(any(), anyString(), anyBoolean())).thenReturn(false);

    assertThatCode(() -> notice.announce(SESSION_ID)).doesNotThrowAnyException();

    verify(sessionRepository, never()).releaseSupervisionActiveNotice(any());
  }

  @Test
  void announce_Should_neverThrow_andReleaseTheClaim_whenTheAgencyCannotBeResolved() {
    when(agencyService.getAgency(AGENCY_ID)).thenThrow(new IllegalStateException("down"));

    assertThatCode(() -> notice.announce(SESSION_ID)).doesNotThrowAnyException();

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
    verify(sessionRepository).releaseSupervisionActiveNotice(SESSION_ID);
  }

  @Test
  void announce_Should_neverThrow_andReleaseTheClaim_whenThePostThrows() {
    // The Matrix send itself never throws (it reports every failure as an "error" map), so a throw
    // comes from before it (counsellor lookup, token login): nothing reached her.
    when(systemMessages.postSystemMessage(any(), anyString(), anyBoolean()))
        .thenThrow(new IllegalStateException("db blip"));

    assertThatCode(() -> notice.announce(SESSION_ID)).doesNotThrowAnyException();

    verify(sessionRepository).releaseSupervisionActiveNotice(SESSION_ID);
  }

  @Test
  void announce_Should_releaseTheClaim_withoutSending_whenTheSessionHasNoClientRoom() {
    session.setMatrixRoomId(null);

    notice.announce(SESSION_ID);

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
    verify(sessionRepository).releaseSupervisionActiveNotice(SESSION_ID);
  }

  @Test
  void announce_Should_releaseTheClaim_withoutSending_whenTheCounsellorHasNoMatrixAccount() {
    when(systemMessages.hasConsultantMatrixIdentity(session)).thenReturn(false);

    notice.announce(SESSION_ID);

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
    verify(sessionRepository).releaseSupervisionActiveNotice(SESSION_ID);
  }

  @Test
  void announce_Should_postNothing_andReleaseTheClaim_whenNoSupervisorReadsAlongAnyMore() {
    // An opt-out or a removal committed between the attach and the notice: telling her now would
    // be false, and the marker must stay free for a later real attach.
    when(sessionSupervisorRepository.countBySessionIdAndIsActiveTrue(SESSION_ID)).thenReturn(0L);

    notice.announce(SESSION_ID);

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
    verify(sessionRepository).releaseSupervisionActiveNotice(SESSION_ID);
  }

  @Test
  void announce_Should_postNothing_andReleaseTheClaim_whenTheSessionOptedOut() {
    session.setSupervisionOptedOut(true);

    notice.announce(SESSION_ID);

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
    verify(sessionRepository).releaseSupervisionActiveNotice(SESSION_ID);
  }

  @Test
  void announce_Should_postAtOnce_whenATransactionIsActiveWithoutSynchronization() {
    // Registering a callback would throw here and drop the notice.
    TransactionSynchronizationManager.setActualTransactionActive(true);

    notice.announce(SESSION_ID);

    verify(systemMessages).postSystemMessage(eq(session), anyString(), eq(true));
  }

  @Test
  void announce_Should_neverThrow_whenTheClaimItselfFails() {
    when(sessionRepository.claimSupervisionActiveNotice(eq(SESSION_ID), any()))
        .thenThrow(new IllegalStateException("db down"));

    assertThatCode(() -> notice.announce(SESSION_ID)).doesNotThrowAnyException();

    verify(systemMessages, never()).postSystemMessage(any(), anyString(), anyBoolean());
  }

  @Test
  void announce_Should_waitForTheCommit_whenATransactionIsActive() {
    // The supervisor row must be committed before she is told: a rolled-back attach tells nobody.
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);

    notice.announce(SESSION_ID);

    verify(sessionRepository, never()).claimSupervisionActiveNotice(any(), any());
    var synchronizations = TransactionSynchronizationManager.getSynchronizations();
    assertThat(synchronizations).hasSize(1);
    TransactionSynchronization synchronization = synchronizations.get(0);

    synchronization.afterCommit();

    verify(systemMessages).postSystemMessage(eq(session), anyString(), eq(true));
  }

  @Test
  void announce_Should_postAtOnce_inAnEmptySynchronizationScope() {
    // @Transactional(NEVER) on the accept endpoint opens a scope without a transaction: the attach
    // is already committed, and a later failure in that scope would skip afterCommit.
    TransactionSynchronizationManager.initSynchronization();

    notice.announce(SESSION_ID);

    assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
    verify(systemMessages).postSystemMessage(eq(session), anyString(), eq(true));
  }

  @Test
  void announce_Should_preferTheStoredTemplate_forTheSessionLanguage() throws Exception {
    when(templateRepository.findById("de"))
        .thenReturn(
            Optional.of(new SupervisionNoticeTemplate("de", "Freigegeben: {{agencyName}} liest.")));

    notice.announce(SESSION_ID);

    var body = ArgumentCaptor.forClass(String.class);
    verify(systemMessages).postSystemMessage(any(), body.capture(), anyBoolean());
    assertThat(payloadOf(body.getValue()).get("description"))
        .isEqualTo("Freigegeben: " + AGENCY_NAME + " liest.");
    // The app shows a stored (approved) wording as sent; the built-in draft it words itself.
    assertThat(payloadOf(body.getValue()).get("wording")).isEqualTo("STORED");
  }

  @ParameterizedTest
  @ValueSource(strings = {"de", "en", "fr", "ru", "ti", "tr"})
  void announce_Should_haveABuiltInDraft_forEveryChatLanguage(String language) throws Exception {
    session.setLanguageCode(LanguageCode.getByCode(language));

    notice.announce(SESSION_ID);

    var body = ArgumentCaptor.forClass(String.class);
    verify(systemMessages).postSystemMessage(any(), body.capture(), anyBoolean());
    var description = (String) payloadOf(body.getValue()).get("description");
    assertThat(description).contains(AGENCY_NAME).doesNotContain("{{");
    if (!"de".equals(language)) {
      assertThat(description).doesNotStartWith("In dieser Beratung");
    }
  }

  @Test
  void announce_Should_fallBackToGerman_forALanguageWithoutTemplate() throws Exception {
    session.setLanguageCode(LanguageCode.pl);

    notice.announce(SESSION_ID);

    var body = ArgumentCaptor.forClass(String.class);
    verify(systemMessages).postSystemMessage(any(), body.capture(), anyBoolean());
    assertThat((String) payloadOf(body.getValue()).get("description"))
        .startsWith("In dieser Beratung liest bei " + AGENCY_NAME);
  }

  // ORISO-Frontend#2926, decision 6b: the approved wording is stored per language and is never
  // sent to a session in another language. A German session getting the stored German text is
  // announce_Should_preferTheStoredTemplate_forTheSessionLanguage above.

  @Test
  void announce_Should_sendTheGermanBuiltInDraft_notTheStoredGermanText_toALanguageWithoutDraft()
      throws Exception {
    storeTemplate("de", "Freigegeben: {{agencyName}} liest.");
    session.setLanguageCode(LanguageCode.pl);

    Map<String, Object> payload = announcedPayload();

    assertThat((String) payload.get("description"))
        .startsWith("In dieser Beratung liest bei " + AGENCY_NAME)
        .doesNotContain("Freigegeben");
    assertThat(payload).doesNotContainKey("wording");
  }

  @Test
  void announce_Should_sendTheEnglishBuiltInDraft_whenOnlyGermanIsStored() throws Exception {
    storeTemplate("de", "Freigegeben: {{agencyName}} liest.");
    session.setLanguageCode(LanguageCode.en);

    Map<String, Object> payload = announcedPayload();

    assertThat((String) payload.get("description"))
        .startsWith("In this counselling session, an experienced supervisor at " + AGENCY_NAME);
    assertThat(payload).doesNotContainKey("wording");
  }

  @Test
  void announce_Should_sendTheStoredEnglishText_whenEnglishIsStored() throws Exception {
    storeTemplate("de", "Freigegeben: {{agencyName}} liest.");
    storeTemplate("en", "Approved: {{agencyName}} reads along.");
    session.setLanguageCode(LanguageCode.en);

    Map<String, Object> payload = announcedPayload();

    assertThat(payload.get("description")).isEqualTo("Approved: " + AGENCY_NAME + " reads along.");
    assertThat(payload.get("wording")).isEqualTo("STORED");
  }

  private void storeTemplate(String language, String text) {
    when(templateRepository.findById(language))
        .thenReturn(Optional.of(new SupervisionNoticeTemplate(language, text)));
  }

  private Map<String, Object> announcedPayload() throws Exception {
    notice.announce(SESSION_ID);
    var body = ArgumentCaptor.forClass(String.class);
    verify(systemMessages).postSystemMessage(any(), body.capture(), anyBoolean());
    return payloadOf(body.getValue());
  }

  private static Map<String, Object> payloadOf(String body) throws Exception {
    return JSON.readValue(
        body.substring("[SYSTEM_NOTIFICATION]".length()),
        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
  }
}
