package de.caritas.cob.userservice.api.service.journey;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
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
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/**
 * Keeps what a person answered in the check-in of a registration (ADR-040 decisions 6 and 7): one
 * frozen record per session for its counsellors, and anonymous rows for the statistics. The
 * questions are read from the stored journey, not from the request, and frozen in every language
 * they had: a later edit never changes what was answered.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RegistrationAnswersService {

  static final String OTHER_OPTION = "__other";

  /** The languages the public topic service names topics in. */
  private static final List<String> TOPIC_LANGUAGES = List.of("de", "en");

  static final Map<String, Map<String, String>> GENDERS =
      Map.of(
          "MALE", Map.of("de", "Männlich", "en", "Male"),
          "FEMALE", Map.of("de", "Weiblich", "en", "Female"),
          "DIVERS", Map.of("de", "Divers", "en", "Diverse"),
          "NOT_PROVIDED", Map.of("de", "Keine Angabe", "en", "Not stated"));

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<LinkedHashMap<String, Object>> AS_MAP =
      new TypeReference<>() {};

  private final @NonNull RegistrationAnswersRepository answers;
  private final @NonNull RegistrationStatisticsAnswerRepository statistics;
  private final @NonNull SessionRepository sessions;
  private final @NonNull ConsultantAgencyRepository consultantAgencies;
  private final @NonNull CaseHandoverService caseHandovers;
  private final @NonNull AuthenticatedUser caller;
  private final @NonNull TopicService topics;

  /**
   * Stores the record and the statistics rows of the registration that opened {@code sessionId}.
   * Never fails the registration: what cannot be stored is logged and left out.
   */
  public void keep(CheckIn checkIn, Long sessionId, String userId, Long tenantId) {
    if (checkIn == null || sessionId == null) {
      return;
    }
    try {
      var body = frozen(checkIn, topicNames(checkIn));
      if (!((List<?>) body.get("answers")).isEmpty()) {
        answers.save(
            new RegistrationAnswers(
                sessionId, userId, checkIn.journeyId(), write(body), LocalDateTime.now()));
      }
    } catch (RuntimeException unexpected) {
      log.warn("Registration answers of session {} not kept", sessionId, unexpected);
    }
    try {
      var rows = statisticsRows(checkIn, tenantId, LocalDateTime.now());
      if (!rows.isEmpty()) {
        statistics.saveAll(rows);
      }
    } catch (RuntimeException unexpected) {
      log.warn("Registration statistics of session {} not kept", sessionId, unexpected);
    }
  }

  /** The record of a conversation, for a counsellor who may see it. */
  public Optional<Map<String, Object>> forSession(Long sessionId) {
    var session =
        sessions
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session %s not found", sessionId));
    if (!maySee(session)) {
      throw new ForbiddenException("Only the counsellors of the conversation see its answers.");
    }
    return answers.findById(sessionId).map(row -> read(row.getBody()));
  }

  private boolean maySee(Session session) {
    if (!caller.isConsultant()) {
      return false;
    }
    var counsellor = session.getConsultant();
    if (counsellor != null) {
      return Objects.equals(counsellor.getId(), caller.getUserId())
          || caseHandovers.hasActiveCoAccess(session.getId(), caller.getUserId());
    }
    return session.getAgencyId() != null
        && consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
            caller.getUserId(), session.getAgencyId());
  }

  /** The answers with the counsellor use, of the shown steps, in the order of the check-in. */
  static Map<String, Object> frozen(CheckIn checkIn, Map<Long, Map<String, String>> topicNames) {
    var result = new ArrayList<Map<String, Object>>();
    for (var step : checkIn.shownSteps()) {
      if ("addon".equals(step.get("kind"))) {
        if (AnswerUse.of(step).counsellor()) {
          addonAnswer(step, checkIn, topicNames).ifPresent(result::add);
        }
        continue;
      }
      if (!(step.get("questions") instanceof List<?> questions)) {
        continue;
      }
      for (var entry : questions) {
        if (entry instanceof Map<?, ?> question
            && AnswerUse.of(question).counsellor()
            && answerTo(checkIn, step, question) instanceof Map<?, ?> answer) {
          questionAnswer(question, answer).ifPresent(result::add);
        }
      }
    }
    var body = new LinkedHashMap<String, Object>();
    body.put("journeyName", checkIn.journey().getOrDefault("name", ""));
    body.put("answers", result);
    return body;
  }

  /**
   * One row per answer with the statistics use: the chosen option ids, never a text; that "Etwas
   * anderes" was chosen is kept as {@link #OTHER_OPTION}.
   */
  static List<RegistrationStatisticsAnswer> statisticsRows(
      CheckIn checkIn, Long tenantId, LocalDateTime now) {
    var rows = new ArrayList<RegistrationStatisticsAnswer>();
    var month = YearMonth.from(now).toString();
    for (var step : checkIn.shownSteps()) {
      if ("addon".equals(step.get("kind")) || "core".equals(step.get("kind"))) {
        if (AnswerUse.of(step).statistics()) {
          var values = addonValues(step, checkIn);
          if (!values.isEmpty()) {
            rows.add(row(month, checkIn, tenantId, step.get("id"), 1, values, now));
          }
        }
        continue;
      }
      if (!(step.get("questions") instanceof List<?> questions)) {
        continue;
      }
      for (var entry : questions) {
        if (entry instanceof Map<?, ?> question
            && AnswerUse.of(question).statistics()
            && answerTo(checkIn, step, question) instanceof Map<?, ?> answer) {
          var options = chosenOptionIds(question, answer);
          if (!options.isEmpty()) {
            var version = question.get("version") instanceof Number number ? number.intValue() : 1;
            rows.add(row(month, checkIn, tenantId, question.get("id"), version, options, now));
          }
        }
      }
    }
    return rows;
  }

  private static RegistrationStatisticsAnswer row(
      String month,
      CheckIn checkIn,
      Long tenantId,
      Object questionId,
      int version,
      List<String> optionIds,
      LocalDateTime now) {
    return RegistrationStatisticsAnswer.builder()
        .month(month)
        .topicId(checkIn.mainTopicId())
        .tenantId(tenantId)
        .questionId(String.valueOf(questionId))
        .questionVersion(version)
        .optionIds(String.join(",", optionIds))
        .createDate(now)
        .build();
  }

  /** What an add-on or the postcode step asked, as values without free text. */
  private static List<String> addonValues(Map<String, Object> step, CheckIn checkIn) {
    var value =
        switch (String.valueOf(
            "core".equals(step.get("kind")) ? step.get("core") : step.get("addon"))) {
          case "age" -> StringUtils.isNumeric(checkIn.age()) ? checkIn.age() : null;
          case "gender" -> checkIn.gender();
          case "state" -> checkIn.state();
          case "postcode" -> checkIn.postcode();
          case "language" -> languageOf(step, checkIn);
          case "topics" ->
              checkIn.topicIds().isEmpty()
                  ? null
                  : String.join(",", checkIn.topicIds().stream().map(String::valueOf).toList());
          default -> null;
        };
    return StringUtils.isBlank(value) ? List.of() : List.of(value);
  }

  private static String languageOf(Map<String, Object> step, CheckIn checkIn) {
    return checkIn.answers().get(step.get("id")) instanceof Map<?, ?> answer
            && answer.get("language") instanceof String language
        ? language
        : null;
  }

  private static Object answerTo(CheckIn checkIn, Map<String, Object> step, Map<?, ?> question) {
    return checkIn.answers().get(step.get("id")) instanceof Map<?, ?> stepAnswers
            && stepAnswers.get("questions") instanceof Map<?, ?> byQuestion
        ? byQuestion.get(question.get("id"))
        : null;
  }

  private static List<String> chosenOptionIds(Map<?, ?> question, Map<?, ?> answer) {
    var known = new ArrayList<Object>();
    if (question.get("options") instanceof List<?> options) {
      options.forEach(
          option -> {
            if (option instanceof Map<?, ?> map) {
              known.add(map.get("id"));
            }
          });
    }
    if (Boolean.TRUE.equals(question.get("other"))) {
      known.add(OTHER_OPTION);
    }
    var chosen = new ArrayList<String>();
    if (answer.get("choices") instanceof List<?> choices) {
      choices.forEach(
          choice -> {
            if (choice instanceof String id && known.contains(id) && !chosen.contains(id)) {
              chosen.add(id);
            }
          });
    }
    return chosen;
  }

  private static Optional<Map<String, Object>> addonAnswer(
      Map<String, Object> step, CheckIn checkIn, Map<Long, Map<String, String>> topicNames) {
    List<Object> chosen = new ArrayList<>();
    String text = null;
    switch (String.valueOf(step.get("addon"))) {
      case "age" -> text = StringUtils.trimToNull(checkIn.age());
      case "gender" -> {
        if (GENDERS.containsKey(checkIn.gender())) {
          chosen.add(GENDERS.get(checkIn.gender()));
        }
      }
      case "topics" ->
          checkIn
              .topicIds()
              .forEach(
                  id ->
                      chosen.add(
                          topicNames.getOrDefault(id, Map.of("de", "#" + id, "en", "#" + id))));
      case "state" -> text = StringUtils.trimToNull(checkIn.state());
      case "language" -> text = languageOf(step, checkIn);
      default -> {
        return Optional.empty();
      }
    }
    if (chosen.isEmpty() && text == null) {
      return Optional.empty();
    }
    var frozen = new LinkedHashMap<String, Object>();
    frozen.put("questionId", step.get("id"));
    frozen.put("version", 1);
    frozen.put("addon", step.get("addon"));
    frozen.put("question", step.get("title"));
    frozen.put("choices", chosen);
    if (text != null) {
      frozen.put("text", text);
    }
    return Optional.of(frozen);
  }

  private static Optional<Map<String, Object>> questionAnswer(
      Map<?, ?> question, Map<?, ?> answer) {
    var text = answer.get("text") instanceof String value && !value.isBlank() ? value : null;
    var chosen = new ArrayList<Object>();
    if (answer.get("choices") instanceof List<?> choices
        && question.get("options") instanceof List<?> options) {
      for (var choice : choices) {
        options.stream()
            .filter(
                option -> option instanceof Map<?, ?> map && Objects.equals(map.get("id"), choice))
            .findFirst()
            .ifPresent(option -> chosen.add(((Map<?, ?>) option).get("label")));
      }
    }
    if (chosen.isEmpty() && text == null) {
      return Optional.empty();
    }
    var frozen = new LinkedHashMap<String, Object>();
    frozen.put("questionId", question.get("id"));
    frozen.put("version", question.get("version") instanceof Number number ? number : 1);
    frozen.put("question", question.get("label"));
    frozen.put("choices", chosen);
    if (text != null) {
      frozen.put("text", text);
    }
    return Optional.of(frozen);
  }

  /** Topic names in every language the public topic service gives them in. */
  private Map<Long, Map<String, String>> topicNames(CheckIn checkIn) {
    var names = new LinkedHashMap<Long, Map<String, String>>();
    if (!hasTopicsForCounsellor(checkIn)) {
      return names;
    }
    for (var language : TOPIC_LANGUAGES) {
      try {
        topics
            .getActiveTopicsIn(language)
            .forEach(
                topic -> {
                  if (topic.getId() != null && topic.getName() != null) {
                    names
                        .computeIfAbsent(topic.getId(), id -> new LinkedHashMap<>())
                        .put(language, topic.getName().trim());
                  }
                });
      } catch (RuntimeException unavailable) {
        log.warn("Topic names in {} for registration answers unavailable", language, unavailable);
      }
    }
    return names;
  }

  private static boolean hasTopicsForCounsellor(CheckIn checkIn) {
    Collection<Long> ticked = checkIn.topicIds();
    return !ticked.isEmpty()
        && checkIn.shownSteps().stream()
            .anyMatch(
                step -> StepConditions.isTopicsAddon(step) && AnswerUse.of(step).counsellor());
  }

  private static String write(Map<String, Object> body) {
    try {
      return MAPPER.writeValueAsString(body);
    } catch (Exception unwritable) {
      throw new IllegalStateException("Registration answers not writable", unwritable);
    }
  }

  private static Map<String, Object> read(String body) {
    try {
      return MAPPER.readValue(body, AS_MAP);
    } catch (Exception unreadable) {
      throw new IllegalStateException("Registration answers not readable", unreadable);
    }
  }
}
