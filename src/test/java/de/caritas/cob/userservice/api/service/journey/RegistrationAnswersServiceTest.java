package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.JOURNEY;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.journey;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.relativeAnswers;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.use;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.RegistrationAnswers;
import de.caritas.cob.userservice.api.model.RegistrationStatisticsAnswer;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.RegistrationAnswersRepository;
import de.caritas.cob.userservice.api.port.out.RegistrationStatisticsAnswerRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.journey.RegistrationCheckIn.CheckIn;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RegistrationAnswersServiceTest {

  @Mock private RegistrationAnswersRepository answers;
  @Mock private RegistrationStatisticsAnswerRepository statistics;
  @Mock private SessionRepository sessions;
  @Mock private ConsultantAgencyRepository consultantAgencies;
  @Mock private CaseHandoverService caseHandovers;
  @Mock private AuthenticatedUser caller;
  @Mock private TopicService topics;
  @InjectMocks private RegistrationAnswersService service;

  private static CheckIn relative(Map<String, Object> journey) {
    return new CheckIn(
        JOURNEY,
        journey,
        Set.of(),
        Set.of(),
        relativeAnswers(),
        3L,
        List.of(3L),
        "52",
        "FEMALE",
        null,
        "12345");
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> answersOf(Map<String, Object> body) {
    return (List<Map<String, Object>>) body.get("answers");
  }

  @Test
  void theRecordHoldsOnlyTheAnswersForTheCounsellorFrozenInEveryLanguage() {
    var body = RegistrationAnswersService.frozen(relative(journey()), Map.of());
    var answers = answersOf(body);
    assertThat(answers)
        .extracting(answer -> answer.get("questionId"))
        .containsExactly("j1:age", "reason", "relativesText");
    assertThat(answers.get(0)).containsEntry("text", "52").containsEntry("addon", "age");
    assertThat(answers.get(1))
        .containsEntry("version", 2)
        .containsEntry("question", Map.of("de", "Frage reason", "en", "Question reason"))
        .containsEntry("choices", List.of(Map.of("de", "relative-de")))
        .containsEntry("text", "my brother");
    assertThat(body.toString()).doesNotContain("gambling").doesNotContain("FEMALE");
  }

  @Test
  void theRecordLeavesOutHiddenSteps() {
    var checkIn = relative(journey());
    var hidden =
        new CheckIn(
            checkIn.journeyId(),
            checkIn.journey(),
            Set.of("j1:relatives"),
            Set.of(),
            checkIn.answers(),
            3L,
            List.of(3L),
            "52",
            "FEMALE",
            null,
            null);
    assertThat(answersOf(RegistrationAnswersService.frozen(hidden, Map.of())))
        .extracting(answer -> answer.get("questionId"))
        .doesNotContain("relativesText");
  }

  /** The relative's check-in where the reason step also asked a question hidden for them. */
  @SuppressWarnings("unchecked")
  private static CheckIn withHiddenQuestion() {
    var journey = journey();
    var reason =
        (Map<String, Object>)
            phase(journey, "departure").stream()
                .filter(step -> "j1:reason".equals(((Map<?, ?>) step).get("id")))
                .findFirst()
                .orElseThrow();
    var since =
        CheckInFixtures.questionOf(
            "since", "single", use(true, true), CheckInFixtures.reasonIs("self"), "long");
    reason.put(
        "questions", List.of(((List<Map<String, Object>>) reason.get("questions")).get(0), since));
    var answers = new java.util.LinkedHashMap<>(relativeAnswers());
    answers.put(
        "j1:reason",
        Map.of(
            "questions",
            Map.of(
                "reason", Map.of("choices", List.of("relative")),
                "since", Map.of("choices", List.of("long")))));
    return new CheckIn(
        JOURNEY,
        journey,
        Set.of(),
        Set.of("since"),
        answers,
        3L,
        List.of(3L),
        "52",
        "FEMALE",
        null,
        null);
  }

  @Test
  void theRecordAndTheStatisticsLeaveOutHiddenQuestions() {
    var checkIn = withHiddenQuestion();
    assertThat(answersOf(RegistrationAnswersService.frozen(checkIn, Map.of())))
        .extracting(answer -> answer.get("questionId"))
        .contains("reason")
        .doesNotContain("since");
    assertThat(RegistrationAnswersService.statisticsRows(checkIn, 7L, LocalDateTime.now()))
        .extracting(RegistrationStatisticsAnswer::getQuestionId)
        .contains("reason")
        .doesNotContain("since");
  }

  @Test
  void statisticsRowsHoldOptionIdsWithoutTextAndWithoutWhoAnswered() {
    var now = LocalDateTime.of(2026, 12, 2, 10, 0);
    var rows = RegistrationAnswersService.statisticsRows(relative(journey()), 7L, now);
    assertThat(rows)
        .extracting(RegistrationStatisticsAnswer::getQuestionId)
        .containsExactly("j1:age", "j1:gender", "reason");
    var reason = rows.get(2);
    assertThat(reason.getMonth()).isEqualTo("2026-12");
    assertThat(reason.getTopicId()).isEqualTo(3L);
    assertThat(reason.getTenantId()).isEqualTo(7L);
    assertThat(reason.getQuestionVersion()).isEqualTo(2);
    assertThat(reason.getOptionIds()).isEqualTo("relative,__other");
    assertThat(rows.get(1).getOptionIds()).isEqualTo("FEMALE");
    assertThat(rows.toString()).doesNotContain("my brother");
  }

  @Test
  void aPostcodeForTheStatisticsBecomesARow() {
    var journey = journey();
    phase(journey, "departure").stream()
        .map(step -> (Map<String, Object>) step)
        .filter(step -> "postcode".equals(step.get("core")))
        .forEach(step -> step.put("use", use(false, true)));
    var rows =
        RegistrationAnswersService.statisticsRows(relative(journey), null, LocalDateTime.now());
    assertThat(rows)
        .filteredOn(row -> row.getQuestionId().equals("j1:postcode"))
        .extracting(RegistrationStatisticsAnswer::getOptionIds)
        .containsExactly("12345");
  }

  @Test
  void keepStoresTheRecordAndTheRows() {
    service.keep(relative(journey()), 11L, "user", 7L);
    var record = ArgumentCaptor.forClass(RegistrationAnswers.class);
    verify(answers).save(record.capture());
    assertThat(record.getValue().getSessionId()).isEqualTo(11L);
    assertThat(record.getValue().getJourneyId()).isEqualTo(JOURNEY);
    assertThat(record.getValue().getBody()).contains("He plays every night.");
    var rows = ArgumentCaptor.forClass(List.class);
    verify(statistics).saveAll(rows.capture());
    assertThat(rows.getValue()).hasSize(3);
  }

  @Test
  void keepNeverFailsTheRegistration() {
    when(answers.save(any())).thenThrow(new IllegalStateException("database gone"));
    service.keep(relative(journey()), 11L, "user", 7L);
    verify(statistics).saveAll(any());
  }

  @Test
  void theCounsellorOfTheSessionReadsTheRecordAndOthersAreRefused() {
    var counsellor = new Consultant();
    counsellor.setId("c1");
    var session = new Session();
    session.setId(11L);
    session.setConsultant(counsellor);
    when(sessions.findById(11L)).thenReturn(Optional.of(session));
    when(caller.isConsultant()).thenReturn(true);
    when(answers.findById(11L))
        .thenReturn(
            Optional.of(
                new RegistrationAnswers(
                    11L, "user", JOURNEY, "{\"answers\":[]}", LocalDateTime.now())));

    when(caller.getUserId()).thenReturn("c1");
    assertThat(service.forSession(11L)).isPresent();

    when(caller.getUserId()).thenReturn("c2");
    assertThatThrownBy(() -> service.forSession(11L)).isInstanceOf(ForbiddenException.class);
  }
}
