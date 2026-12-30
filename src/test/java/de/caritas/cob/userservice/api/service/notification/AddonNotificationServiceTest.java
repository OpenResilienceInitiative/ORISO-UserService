package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonNotificationRequestDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.notification.AddonNotificationService.RecipientKind;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AddonNotificationServiceTest {

  private static final String ASKER_ID = "8d3c3c2e-4a8e-4b8a-9f43-6c0a0c7d1f10";
  private static final String CONSULTANT_ID = "c0ffee00-4a8e-4b8a-9f43-6c0a0c7d1f10";

  @Mock private UserRepository userRepository;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private EventNotificationService eventNotificationService;
  @Mock private AddonNotificationMailer mailer;
  @InjectMocks private AddonNotificationService service;

  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    var asker = new User();
    asker.setUserId(ASKER_ID);
    asker.setTenantId(1L);
    when(userRepository.findByUserIdForUpdate(ASKER_ID)).thenReturn(Optional.of(asker));
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setTenantId(1L);
    when(consultantRepository.findActiveByIdForUpdate(CONSULTANT_ID))
        .thenReturn(Optional.of(consultant));
    when(eventNotificationService.createAddonNotification(
            anyString(), anyLong(), anyString(), anyString(), anyString(), any(), any()))
        .thenReturn(42L);
  }

  @Test
  void storesTheEventWithTheFullPayloadAsParams() throws Exception {
    var id = service.create(askerRequest(true));

    assertThat(id).isEqualTo(42L);
    var params = ArgumentCaptor.forClass(String.class);
    verify(eventNotificationService)
        .createAddonNotification(
            eq(ASKER_ID),
            eq(1L),
            eq("Neues Tool freigegeben"),
            eq("Ihre Beraterin hat ein Tool freigegeben."),
            params.capture(),
            eq("/addons/digisucht-tools/goals"),
            isNull());
    JsonNode json = objectMapper.readTree(params.getValue());
    assertThat(json.get("addon").asText()).isEqualTo("digisucht-tools");
    assertThat(json.get("appId").asText()).isEqualTo("goals");
    assertThat(json.get("slot").asText()).isEqualTo("asker.navigation");
    assertThat(json.get("sessionId").isNull()).isTrue();
    assertThat(json.get("important").asBoolean()).isTrue();
    assertThat(json.get("title").get("en").asText()).isEqualTo("New tool released");
    assertThat(json.get("text").get("de").asText())
        .isEqualTo("Ihre Beraterin hat ein Tool freigegeben.");
  }

  @Test
  void importantNotificationAsksTheMailerWhichAppliesThePreferences() {
    service.create(askerRequest(true));

    verify(mailer).sendIfWanted(RecipientKind.ASKER, ASKER_ID, 1L, null);
  }

  @Test
  void mailWaitsForTheCommitOfTheNotification() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      service.create(askerRequest(true));

      verify(mailer, never()).sendIfWanted(any(), anyString(), anyLong(), any());
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(TransactionSynchronization::afterCommit);
      verify(mailer).sendIfWanted(RecipientKind.ASKER, ASKER_ID, 1L, null);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void rolledBackNotificationSendsNoMail() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      service.create(askerRequest(true));

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
      verify(mailer, never()).sendIfWanted(any(), anyString(), anyLong(), any());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void fullMailExecutorKeepsTheNotification() {
    doThrow(new TaskRejectedException("queue full"))
        .when(mailer)
        .sendIfWanted(any(), anyString(), anyLong(), any());

    assertThat(service.create(askerRequest(true))).isEqualTo(42L);
  }

  @Test
  void unimportantNotificationNeverReachesTheMailer() {
    service.create(askerRequest(false));

    verifyNoInteractions(mailer);
  }

  @Test
  void consultantSessionSlotKeepsTheSessionAndLeavesThePathToTheClient() {
    service.create(
        request(CONSULTANT_ID, 1L, "consultant.session", 7L, false, de("Titel"), de("Text")));

    verify(eventNotificationService)
        .createAddonNotification(
            eq(CONSULTANT_ID), eq(1L), eq("Titel"), eq("Text"), anyString(), isNull(), eq(7L));
  }

  @Test
  void unknownRecipientIsNotFound() {
    assertThatThrownBy(
            () ->
                service.create(
                    request("unknown", 1L, "asker.navigation", null, true, de("T"), de("X"))))
        .isInstanceOf(NotFoundException.class);
    verifyNoInteractions(mailer);
  }

  @Test
  void askerMarkedForDeletionReceivesNothing() {
    var deleting = new User();
    deleting.setUserId("deleting");
    deleting.setTenantId(1L);
    deleting.setDeleteDate(LocalDateTime.now());
    when(userRepository.findByUserIdForUpdate("deleting")).thenReturn(Optional.of(deleting));

    assertThatThrownBy(
            () ->
                service.create(
                    request("deleting", 1L, "asker.navigation", null, true, de("T"), de("X"))))
        .isInstanceOf(NotFoundException.class);
    verify(eventNotificationService, never())
        .createAddonNotification(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void recipientOfAnotherTenantIsRejected() {
    assertThatThrownBy(
            () ->
                service.create(
                    request(ASKER_ID, 2L, "asker.navigation", null, true, de("T"), de("X"))))
        .isInstanceOf(BadRequestException.class);
    verify(eventNotificationService, never())
        .createAddonNotification(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void recipientWithoutTenantCountsAsLegacyTenantOne() {
    var legacy = new User();
    legacy.setUserId("legacy");
    when(userRepository.findByUserIdForUpdate("legacy")).thenReturn(Optional.of(legacy));

    service.create(request("legacy", 1L, "asker.navigation", null, false, de("T"), de("X")));

    verify(eventNotificationService)
        .createAddonNotification(eq("legacy"), eq(1L), any(), any(), any(), any(), any());
  }

  @Test
  void slotMustFitTheRecipientsRole() {
    assertThatThrownBy(
            () ->
                service.create(
                    request(ASKER_ID, 1L, "consultant.navigation", null, false, de("T"), de("X"))))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void sessionSlotsNeedASessionId() {
    assertThatThrownBy(
            () ->
                service.create(
                    request(
                        CONSULTANT_ID,
                        1L,
                        "consultant.asker-profile",
                        null,
                        false,
                        de("T"),
                        de("X"))))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void rejectsUnknownSlotsAndMalformedNames() {
    assertBadRequest(request(ASKER_ID, 1L, "admin.page", null, false, de("T"), de("X")));
    assertBadRequest(
        new AddonNotificationRequestDTO(
            ASKER_ID, 1L, "Bad Name", "goals", "asker.navigation", null, false, de("T"), de("X")));
    assertBadRequest(
        new AddonNotificationRequestDTO(
            ASKER_ID,
            1L,
            "digisucht-tools",
            "../x",
            "asker.navigation",
            null,
            false,
            de("T"),
            de("X")));
    assertBadRequest(request(ASKER_ID, null, "asker.navigation", null, false, de("T"), de("X")));
  }

  @Test
  void germanTitleAndTextAreRequired() {
    assertBadRequest(
        request(ASKER_ID, 1L, "asker.navigation", null, false, Map.of("en", "Title"), de("Text")));
    assertBadRequest(request(ASKER_ID, 1L, "asker.navigation", null, false, de("Title"), Map.of()));
  }

  @Test
  void enforcesTheLengthLimits() {
    service.create(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("t".repeat(120)), de("x")));
    service.create(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("t"), de("x".repeat(500))));

    assertBadRequest(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("t".repeat(121)), de("x")));
    assertBadRequest(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("t"), de("x".repeat(501))));
  }

  @Test
  void rejectsMarkupAndControlCharacters() {
    assertBadRequest(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("<b>Neu</b>"), de("x")));
    assertBadRequest(
        request(
            ASKER_ID,
            1L,
            "asker.navigation",
            null,
            false,
            de("Titel"),
            de("<img src=x onerror=alert(1)>")));
    assertBadRequest(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("Zeile\nZwei"), de("x")));
    assertBadRequest(
        request(ASKER_ID, 1L, "asker.navigation", null, false, de("Titel"), de("a‮b")));
  }

  @Test
  void textMayContainLineBreaksAndIsTrimmed() {
    service.create(
        request(
            ASKER_ID,
            1L,
            "asker.navigation",
            null,
            false,
            de("  „Ziele“ freigegeben "),
            de("Erste Zeile\r\nZweite Zeile")));

    verify(eventNotificationService)
        .createAddonNotification(
            any(),
            any(),
            eq("„Ziele“ freigegeben"),
            eq("Erste Zeile\nZweite Zeile"),
            any(),
            any(),
            any());
  }

  @Test
  void storesTheActionsWithTheirLabelsTargetsAndParams() throws Exception {
    var yes =
        action(
            "Ja, dokumentieren", "consultant.session", Map.of("reminder", "r-1", "answer", "yes"));
    var no = action("Nein", "consultant.session", null);

    service.create(consultantRequest(42L, List.of(yes, no)));

    var params = ArgumentCaptor.forClass(String.class);
    verify(eventNotificationService)
        .createAddonNotification(any(), any(), any(), any(), params.capture(), any(), any());
    JsonNode actions = objectMapper.readTree(params.getValue()).get("actions");
    assertThat(actions).hasSize(2);
    assertThat(actions.get(0).get("label").get("de").asText()).isEqualTo("Ja, dokumentieren");
    assertThat(actions.get(0).get("target").get("appId").asText()).isEqualTo("documentation");
    assertThat(actions.get(0).get("target").get("slot").asText()).isEqualTo("consultant.session");
    assertThat(actions.get(0).get("target").get("params").get("reminder").asText())
        .isEqualTo("r-1");
    assertThat(actions.get(0).get("target").get("params").get("answer").asText()).isEqualTo("yes");
    assertThat(actions.get(1).get("target").get("params").isEmpty()).isTrue();
  }

  @Test
  void storesNoActionsKeyWithoutActions() throws Exception {
    service.create(askerRequest(false));

    var params = ArgumentCaptor.forClass(String.class);
    verify(eventNotificationService)
        .createAddonNotification(any(), any(), any(), any(), params.capture(), any(), any());
    assertThat(objectMapper.readTree(params.getValue()).has("actions")).isFalse();
  }

  @Test
  void limitsTheActions() {
    var ok = action("Ja", "consultant.session", null);
    assertBadRequest(consultantRequest(42L, List.of(ok, ok, ok)));
    assertBadRequest(
        consultantRequest(42L, List.of(action("x".repeat(41), "consultant.session", null))));
    assertBadRequest(
        consultantRequest(42L, List.of(action("<b>Ja</b>", "consultant.session", null))));
    assertBadRequest(
        consultantRequest(
            42L,
            List.of(new AddonNotificationRequestDTO.Action(Map.of("en", "Yes"), ok.target()))));
    assertBadRequest(
        consultantRequest(42L, List.of(new AddonNotificationRequestDTO.Action(de("Ja"), null))));
  }

  @Test
  void actionsLeadOnlyWhereTheRecipientCanGo() {
    assertBadRequest(consultantRequest(42L, List.of(action("Ja", "asker.navigation", null))));
    assertBadRequest(consultantRequest(42L, List.of(action("Ja", "admin.page", null))));
    assertBadRequest(
        request(
            CONSULTANT_ID,
            1L,
            "consultant.navigation",
            null,
            false,
            de("T"),
            de("X"),
            List.of(action("Ja", "consultant.session", null))));
  }

  @Test
  void actionParamsAreAFewIdsOnly() {
    assertBadRequest(
        consultantRequest(
            42L, List.of(action("Ja", "consultant.session", Map.of("name", "Erika Muster")))));
    assertBadRequest(
        consultantRequest(
            42L, List.of(action("Ja", "consultant.session", Map.of("Reminder", "1")))));
    assertBadRequest(
        consultantRequest(
            42L, List.of(action("Ja", "consultant.session", Map.of("id", "x".repeat(65))))));
    assertBadRequest(
        consultantRequest(
            42L,
            List.of(
                action(
                    "Ja",
                    "consultant.session",
                    Map.of("a", "1", "b", "2", "c", "3", "d", "4", "e", "5", "f", "6")))));
  }

  private static AddonNotificationRequestDTO.Action action(
      String label, String slot, Map<String, String> params) {
    return new AddonNotificationRequestDTO.Action(
        de(label), new AddonNotificationRequestDTO.Target("documentation", slot, params));
  }

  private static AddonNotificationRequestDTO consultantRequest(
      Long sessionId, List<AddonNotificationRequestDTO.Action> actions) {
    return request(
        CONSULTANT_ID,
        1L,
        "consultant.session",
        sessionId,
        true,
        de("Termin dokumentieren"),
        de("Der Termin ist vorbei."),
        actions);
  }

  private static AddonNotificationRequestDTO request(
      String userId,
      Long tenantId,
      String slot,
      Long sessionId,
      boolean important,
      Map<String, String> title,
      Map<String, String> text,
      List<AddonNotificationRequestDTO.Action> actions) {
    return new AddonNotificationRequestDTO(
        userId,
        tenantId,
        "documentation",
        "documentation",
        slot,
        sessionId,
        important,
        title,
        text,
        actions);
  }

  private void assertBadRequest(AddonNotificationRequestDTO request) {
    assertThatThrownBy(() -> service.create(request)).isInstanceOf(BadRequestException.class);
  }

  @Test
  void ownMailReachesTheMailerWithTheNotificationsPageAsTarget() {
    service.create(askerMailRequest(true, invitation()));

    var content = ArgumentCaptor.forClass(AddonMailContent.class);
    verify(mailer).sendIfWanted(eq(RecipientKind.ASKER), eq(ASKER_ID), eq(1L), content.capture());
    assertThat(content.getValue().subject())
        .containsEntry("de", "Feedback zur Beratung")
        .containsEntry("en", "Feedback on your counselling");
    assertThat(content.getValue().text())
        .containsEntry("de", "Hallo {{username}},\n\nbitte nehmen Sie an der Befragung teil.");
    assertThat(content.getValue().button()).containsEntry("de", "Zur Befragung");
    assertThat(content.getValue().path()).isEqualTo("/addons/digisucht-tools/goals");
  }

  @Test
  void ownMailLeadsToTheFirstActionWithItsParams() {
    var action =
        new AddonNotificationRequestDTO.Action(
            de("Öffnen"),
            new AddonNotificationRequestDTO.Target(
                "surveys", "asker.navigation", Map.of("surveyId", "s:1", "step", "2")));
    service.create(
        new AddonNotificationRequestDTO(
            ASKER_ID,
            1L,
            "digisucht-tools",
            "goals",
            "asker.navigation",
            null,
            true,
            de("Titel"),
            de("Text"),
            List.of(action),
            invitation()));

    var content = ArgumentCaptor.forClass(AddonMailContent.class);
    verify(mailer).sendIfWanted(any(), anyString(), anyLong(), content.capture());
    assertThat(content.getValue().path())
        .isEqualTo("/addons/digisucht-tools/surveys?addonParams=step%3D2%26surveyId%3Ds%253A1");
  }

  @Test
  void ownMailOfACaseSlotOpensTheCaseWithTheAddon() {
    service.create(
        new AddonNotificationRequestDTO(
            CONSULTANT_ID,
            1L,
            "digisucht-tools",
            "goals",
            "consultant.session",
            77L,
            true,
            de("Titel"),
            de("Text"),
            null,
            invitation()));

    var content = ArgumentCaptor.forClass(AddonMailContent.class);
    verify(mailer).sendIfWanted(any(), anyString(), anyLong(), content.capture());
    assertThat(content.getValue().path())
        .isEqualTo(
            "/sessions/consultant/sessionView/session/77"
                + "?addon=digisucht-tools%2Fgoals%2Fconsultant.session");
  }

  @Test
  void webPathMatchesTheWebAppsLinksForEverySlot() {
    assertThat(
            AddonNotificationService.webPath(
                "a", "b", AddonNotificationService.Slot.CONSULTANT_NAVIGATION, null, Map.of()))
        .isEqualTo("/addons/a/b");
    assertThat(
            AddonNotificationService.webPath(
                "a", "b", AddonNotificationService.Slot.CONSULTANT_SESSION, 5L, Map.of("id", "x")))
        .isEqualTo(
            "/sessions/consultant/sessionView/session/5?addon=a%2Fb%2Fconsultant.session"
                + "&addonParams=id%3Dx");
    assertThat(
            AddonNotificationService.webPath(
                "a",
                "b",
                AddonNotificationService.Slot.CONSULTANT_ASKER_PROFILE,
                5L,
                Map.of("id", "x")))
        .isEqualTo("/sessions/consultant/sessionView/session/5/userProfile");
  }

  @Test
  void ownMailIsRefusedOnAnUnimportantNotification() {
    assertThatThrownBy(() -> service.create(askerMailRequest(false, invitation())))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("important");
    verifyNoInteractions(eventNotificationService, mailer);
  }

  @Test
  void ownMailNeedsSubjectTextAndButtonInGerman() {
    assertRefused(
        new AddonNotificationRequestDTO.Email(null, de("Text"), de("Los")), "email.subject");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), Map.of("en", "Text"), de("Los")),
        "email.text.de is required");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), de("Text"), null), "email.button");
  }

  @Test
  void ownMailAllowsHttpsLinksAndAddresses() {
    service.create(
        askerMailRequest(
            true,
            new AddonNotificationRequestDTO.Email(
                de("Neu auf example.org"),
                de(
                    "Mehr unter https://example.org/info?a=1, www.example.org oder team@example.org."),
                de("Los"))));

    var content = ArgumentCaptor.forClass(AddonMailContent.class);
    verify(mailer).sendIfWanted(any(), anyString(), anyLong(), content.capture());
    assertThat(content.getValue().text().get("de")).contains("https://example.org/info?a=1");
  }

  @Test
  void ownMailRefusesLinksThatAreNotPlainHttps() {
    for (var text :
        List.of(
            "Bitte hier: http://example.org/umfrage",
            "Bitte hier: ftp://example.org",
            "Öffnen Sie javascript:alert(1)",
            "Bild: data:text/html;base64,AAAA",
            "Login: https://bank.example@evil.example/")) {
      assertRefused(
          new AddonNotificationRequestDTO.Email(de("Betreff"), de(text), de("Los")),
          "may contain links only as https addresses");
    }
  }

  @Test
  void ownMailButtonMayLeadToTheAddonsOwnHttpsAddress() {
    service.create(
        askerMailRequest(
            true,
            new AddonNotificationRequestDTO.Email(
                de("Betreff"), de("Text"), de("Los"), "https://umfrage.example.org/s/17?x=1")));

    var content = ArgumentCaptor.forClass(AddonMailContent.class);
    verify(mailer).sendIfWanted(any(), anyString(), anyLong(), content.capture());
    assertThat(content.getValue().path()).isEqualTo("https://umfrage.example.org/s/17?x=1");
  }

  @Test
  void ownMailButtonRefusesAnythingButAPlainHttpsAddress() {
    for (var url :
        List.of(
            "http://example.org",
            "javascript:alert(1)",
            "https://user@example.org/",
            "https://example.org/a b",
            "//example.org",
            "https://" + "a".repeat(2000) + ".org")) {
      assertRefused(
          new AddonNotificationRequestDTO.Email(de("Betreff"), de("Text"), de("Los"), url),
          "email.url must be an https address");
    }
  }

  @Test
  void ownMailKeepsOrdinaryProse() {
    service.create(
        askerMailRequest(
            true,
            new AddonNotificationRequestDTO.Email(
                de("Ihre Meinung z.B. zur Beratung"),
                de("Es dauert ca. 10 Min., d.h. bis 12:30 Uhr. Danke! Ihr e.V.-Team"),
                de("Los"))));

    verify(mailer).sendIfWanted(any(), anyString(), anyLong(), any(AddonMailContent.class));
  }

  @Test
  void ownMailRefusesMarkupAndForeignPlaceholders() {
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), de("<b>Hallo</b>"), de("Los")),
        "email.text.de must be plain text");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), de("Hallo {{loginUrl}}"), de("Los")),
        "email.text.de may contain no placeholder but {{username}}");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Hallo {{username}}"), de("Text"), de("Los")),
        "email.subject.de may contain no placeholder");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), de("Text"), de("Los {{username}}")),
        "email.button.de may contain no placeholder");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff\nBcc: x"), de("Text"), de("Los")),
        "email.subject.de must be plain text");
  }

  @Test
  void ownMailIsLimitedInLength() {
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("B".repeat(121)), de("Text"), de("Los")),
        "longer than 120");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), de("T".repeat(2001)), de("Los")),
        "longer than 2000");
    assertRefused(
        new AddonNotificationRequestDTO.Email(de("Betreff"), de("Text"), de("L".repeat(41))),
        "longer than 40");
  }

  private void assertRefused(AddonNotificationRequestDTO.Email email, String message) {
    assertThatThrownBy(() -> service.create(askerMailRequest(true, email)))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining(message);
    verifyNoInteractions(eventNotificationService, mailer);
  }

  private static AddonNotificationRequestDTO.Email invitation() {
    var subject = new LinkedHashMap<String, String>();
    subject.put("de", "Feedback zur Beratung");
    subject.put("en", "Feedback on your counselling");
    return new AddonNotificationRequestDTO.Email(
        subject,
        de("Hallo {{username}},\r\n\r\nbitte nehmen Sie an der Befragung teil."),
        de("Zur Befragung"));
  }

  private static AddonNotificationRequestDTO askerMailRequest(
      boolean important, AddonNotificationRequestDTO.Email email) {
    return new AddonNotificationRequestDTO(
        ASKER_ID,
        1L,
        "digisucht-tools",
        "goals",
        "asker.navigation",
        null,
        important,
        de("Neue Befragung"),
        de("Bitte nehmen Sie teil."),
        null,
        email);
  }

  private static AddonNotificationRequestDTO askerRequest(boolean important) {
    var title = new LinkedHashMap<String, String>();
    title.put("de", "Neues Tool freigegeben");
    title.put("en", "New tool released");
    return request(
        ASKER_ID,
        1L,
        "asker.navigation",
        null,
        important,
        title,
        de("Ihre Beraterin hat ein Tool freigegeben."));
  }

  private static AddonNotificationRequestDTO request(
      String userId,
      Long tenantId,
      String slot,
      Long sessionId,
      boolean important,
      Map<String, String> title,
      Map<String, String> text) {
    return new AddonNotificationRequestDTO(
        userId, tenantId, "digisucht-tools", "goals", slot, sessionId, important, title, text);
  }

  private static Map<String, String> de(String value) {
    return Map.of("de", value);
  }
}
