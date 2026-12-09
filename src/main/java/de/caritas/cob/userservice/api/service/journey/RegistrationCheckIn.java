package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM;
import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM_SCOPE_ID;

import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.JourneyRecord;
import de.caritas.cob.userservice.api.port.out.JourneyRecordRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient.MatchRequest;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/**
 * Checks a registration that ran the check-in of a journey (ADR-040) against the stored journey,
 * before anything is created: the conditions are evaluated again, the postcode is required only
 * where the check-in keeps it, and the chosen centre must fit. What the session keeps is then
 * reduced to the answers with the counsellor use.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RegistrationCheckIn {

  static final String REGISTRATION_TYPE = "AGENCY_COUNSELLING";

  private static final int MIN_AGE = 1;
  private static final int MAX_AGE = 120;

  static final Map<String, String> SESSION_GENDERS =
      Map.of("female", "FEMALE", "male", "MALE", "diverse", "DIVERS", "notStated", "NOT_PROVIDED");

  /**
   * The check-in as the person ran it: only the answers of shown steps, and what the person gave
   * before the session keeps less of it.
   */
  public record CheckIn(
      String journeyId,
      Map<String, Object> journey,
      Set<String> hidden,
      Set<String> hiddenQuestions,
      Map<String, Object> answers,
      Long mainTopicId,
      Collection<Long> topicIds,
      String age,
      String gender,
      String state,
      String postcode) {

    List<Map<String, Object>> shownSteps() {
      return StepConditions.departure(journey).stream()
          .filter(step -> !hidden.contains(step.get("id")))
          .toList();
    }

    List<Map<?, ?>> shownQuestions(Map<String, Object> step) {
      return JourneyQuestions.questions(step).stream()
          .filter(question -> !hiddenQuestions.contains(question.get("id")))
          .toList();
    }
  }

  private final @NonNull JourneyRecordRepository journeys;
  private final @NonNull AgencyMatchClient agencyMatch;

  /**
   * Checks the registration and adapts {@code user} to what the session may keep. Without a
   * journey, today's registration form: the postcode is required.
   *
   * @param opensEnquiry whether the registration opens an enquiry at the chosen centre
   */
  public Optional<CheckIn> prepare(UserDTO user, boolean opensEnquiry) {
    if (StringUtils.isBlank(user.getProcessJourneyId())) {
      if (opensEnquiry && !user.isConsultantSet() && journeyRoutes(user.getMainTopicId())) {
        throw new BadRequestException("The registration must run the journey of its topic");
      }
      requirePostcode(user);
      return Optional.empty();
    }
    var journey =
        journeys
            .findById(
                new JourneyRecord.Key(PLATFORM, PLATFORM_SCOPE_ID, user.getProcessJourneyId()))
            .filter(row -> REGISTRATION_TYPE.equals(row.getConversationType()))
            .map(JourneyService::bodyOf)
            .orElseThrow(() -> new BadRequestException("Unknown registration journey"));
    checkGivenFields(user);
    var multipleTopics = RegistrationEntry.isMultiple(registrationEntry());
    checkTopics(user, journey, multipleTopics);
    var given = user.getUserGender();
    var gender = given == null ? null : SESSION_GENDERS.getOrDefault(given, given);
    var departure = StepConditions.departure(journey);
    var answers = CheckInAnswers.validated(departure, user.getProcessAnswers());
    var givenAnswers =
        CheckInAnswers.merged(
            answers, CheckInAnswers.matchingOnly(departure, user.getMatchAnswers()));
    var hidden =
        StepConditions.hidden(
            journey,
            new StepConditions.Given(user.getMainTopicId(), user.getTopicIds(), givenAnswers));
    answers.keySet().removeAll(hidden.steps());
    var checkIn =
        new CheckIn(
            user.getProcessJourneyId(),
            journey,
            hidden.steps(),
            hidden.questions(),
            StepConditions.withoutQuestions(answers, hidden.questions()),
            user.getMainTopicId(),
            user.getTopicIds() == null ? List.of() : List.copyOf(user.getTopicIds()),
            user.getAge(),
            gender,
            user.getState(),
            StringUtils.trimToNull(user.getPostcode()));
    checkRequiredAnswered(checkIn, givenAnswers);
    var postcodeStep = shownCore(checkIn, "postcode");
    if (postcodeStep.map(AnswerUse::of).filter(AnswerUse::stored).isPresent()) {
      requirePostcode(user);
    }
    if (opensEnquiry) {
      checkCentre(user, checkIn);
    }
    keepForSession(user, checkIn, postcodeStep, multipleTopics);
    user.setUserGender(user.getUserGender() == null ? null : gender);
    return Optional.of(checkIn);
  }

  private boolean journeyRoutes(Long topicId) {
    return topicId != null && routedTopics().contains(topicId);
  }

  /** Every topic some platform registration journey runs for. */
  private Set<Long> routedTopics() {
    var topics = new HashSet<Long>();
    journeys.findByScopeAndScopeIdOrderByJourneyId(PLATFORM, PLATFORM_SCOPE_ID).stream()
        .filter(row -> REGISTRATION_TYPE.equals(row.getConversationType()))
        .map(JourneyService::bodyOf)
        .forEach(journey -> topics.addAll(JourneyRules.registrationTopics(journey)));
    return topics;
  }

  private Map<String, Object> registrationEntry() {
    return journeys
        .findById(new JourneyRecord.Key(PLATFORM, PLATFORM_SCOPE_ID, RegistrationEntry.ID))
        .filter(RegistrationEntry::isEntry)
        .map(JourneyService::bodyOf)
        .orElseGet(RegistrationEntry::defaultEntry);
  }

  /** A required question the person saw must carry an answer; a hidden one is not required. */
  private static void checkRequiredAnswered(CheckIn checkIn, Map<String, Object> given) {
    for (var step : checkIn.shownSteps()) {
      if (!"question".equals(step.get("kind"))) {
        continue;
      }
      var answered =
          given.get(step.get("id")) instanceof Map<?, ?> stepAnswer
                  && stepAnswer.get("questions") instanceof Map<?, ?> questions
              ? questions
              : Map.of();
      for (var question : checkIn.shownQuestions(step)) {
        // A free text used for nothing never travels, so the server cannot see its answer.
        var checkable =
            JourneyQuestions.isChoice(question)
                || (JourneyQuestions.isFreeText(question) && AnswerUse.of(question).stored());
        if (checkable
            && Boolean.TRUE.equals(question.get("required"))
            && !(answered.get(question.get("id")) instanceof Map<?, ?> answer
                && !answer.isEmpty())) {
          throw new BadRequestException(
              "The required question %s is not answered".formatted(question.get("id")));
        }
      }
    }
  }

  private static void checkGivenFields(UserDTO user) {
    var gender = user.getUserGender();
    if (gender != null
        && !SESSION_GENDERS.containsKey(gender)
        && !SESSION_GENDERS.containsValue(gender)) {
      throw new BadRequestException("Gender invalid");
    }
    if (user.getState() != null && !user.getState().matches(UserHelper.STATE_REGEXP)) {
      throw new BadRequestException("State invalid");
    }
    if (Boolean.TRUE.equals(user.getAgeInYears())
        && StringUtils.isNotBlank(user.getAge())
        && !isAgeInYears(user.getAge())) {
      throw new BadRequestException("Age invalid");
    }
  }

  private static boolean isAgeInYears(String age) {
    if (!StringUtils.isNumeric(age) || age.length() > 3) {
      return false;
    }
    var years = Integer.parseInt(age);
    return years >= MIN_AGE && years <= MAX_AGE;
  }

  /**
   * The main topic is one of the journey's registration route or of the link it came through: a
   * topic outside them would run a check-in the journey does not ask for. Ticked topics may also be
   * any topic another registration journey runs for, since several topics are asked before the
   * journey is known.
   */
  private void checkTopics(UserDTO user, Map<String, Object> journey, boolean multipleTopics) {
    var allowed = new HashSet<>(JourneyRules.registrationTopics(journey));
    var entry = user.getEntry();
    var viaLink = entry != null && entry.getSlug() != null;
    if (viaLink) {
      JourneyView.linkWithSlug(journey, entry.getSlug())
          .map(link -> link.get("topicIds"))
          .filter(List.class::isInstance)
          .ifPresent(
              ids ->
                  ((List<?>) ids)
                      .forEach(
                          id -> {
                            if (id instanceof Number number) {
                              allowed.add(number.longValue());
                            }
                          }));
    }
    var mainTopic = user.getMainTopicId();
    if (mainTopic != null && !allowed.contains(mainTopic)) {
      throw new BadRequestException("Topic not offered by the registration");
    }
    var ticked = user.getTopicIds() == null ? List.<Long>of() : user.getTopicIds();
    if (!allowed.containsAll(ticked)) {
      allowed.addAll(routedTopics());
      if (!allowed.containsAll(ticked)) {
        throw new BadRequestException("Topics not offered by the registration");
      }
    }
    if (multipleTopics && !viaLink && (mainTopic == null || !ticked.contains(mainTopic))) {
      throw new BadRequestException("The ticked topics must contain the main topic");
    }
  }

  private static void requirePostcode(UserDTO user) {
    if (StringUtils.isBlank(user.getPostcode())) {
      throw new BadRequestException("Postcode is required");
    }
  }

  /**
   * The centre is preselected by the link or the {@code aid} entry, or it must be one AgencyService
   * matches for the answers (decision 10). An outage of AgencyService never blocks a registration.
   */
  void checkCentre(UserDTO user, CheckIn checkIn) {
    var entry = user.getEntry();
    var agencyId = user.getAgencyId();
    if (entry != null && entry.getSlug() != null) {
      var link =
          JourneyView.linkWithSlug(checkIn.journey(), entry.getSlug())
              .orElseThrow(() -> new BadRequestException("Unknown link of the registration"));
      if (link.get("agencyId") instanceof Number linkAgency) {
        requireCentre(linkAgency.longValue() == Objects.requireNonNullElse(agencyId, -1L));
        return;
      }
    } else if (entry != null && entry.getAid() != null) {
      requireCentre(entry.getAid().equals(agencyId));
      return;
    }
    if (checkIn.mainTopicId() == null) {
      log.warn("Registration without a topic: the chosen centre is not matched");
      return;
    }
    var choices =
        choicesByQuestion(
            checkIn,
            CheckInAnswers.merged(
                checkIn.answers(),
                CheckInAnswers.matchingOnly(checkIn.shownSteps(), user.getMatchAnswers())));
    agencyMatch
        .matchingAgencyIds(
            new MatchRequest(
                checkIn.mainTopicId(),
                checkIn.postcode(),
                choices,
                questionVersions(checkIn, choices.keySet()),
                checkIn.topicIds()),
            TenantContext.getCurrentTenant())
        .ifPresent(fitting -> requireCentre(fitting.contains(agencyId)));
  }

  private static void requireCentre(boolean fits) {
    if (!fits) {
      throw new BadRequestException("The chosen Beratungsstelle does not fit the registration");
    }
  }

  /**
   * The chosen options per question of the shown steps, as the matching criteria read them; "Etwas
   * anderes" is no option a criterion can name.
   */
  static Map<String, List<String>> choicesByQuestion(CheckIn checkIn, Map<String, Object> answers) {
    var result = new LinkedHashMap<String, List<String>>();
    for (var step : checkIn.shownSteps()) {
      for (var question : checkIn.shownQuestions(step)) {
        var chosen = new ArrayList<String>();
        StepConditions.choices(answers, step.get("id"), question.get("id"))
            .forEach(
                choice -> {
                  if (choice instanceof String id && !JourneyQuestions.OTHER_OPTION.equals(id)) {
                    chosen.add(id);
                  }
                });
        if (!chosen.isEmpty()) {
          result.put(String.valueOf(question.get("id")), chosen);
        }
      }
    }
    return result;
  }

  /** A rule keeps the version of the question it was written for (ADR-040 decision 13). */
  static Map<String, Integer> questionVersions(CheckIn checkIn, Set<String> questionIds) {
    var result = new LinkedHashMap<String, Integer>();
    for (var step : checkIn.shownSteps()) {
      for (var question : checkIn.shownQuestions(step)) {
        var id = String.valueOf(question.get("id"));
        if (questionIds.contains(id)) {
          result.put(id, question.get("version") instanceof Number number ? number.intValue() : 1);
        }
      }
    }
    return result;
  }

  /**
   * The session keeps only what is for the counsellor: an answer for the statistics or only for the
   * matching is taken from the registration here (decisions 5 to 9).
   */
  private static void keepForSession(
      UserDTO user,
      CheckIn checkIn,
      Optional<Map<String, Object>> postcodeStep,
      boolean multipleTopics) {
    if (postcodeStep.map(AnswerUse::of).filter(AnswerUse::counsellor).isEmpty()) {
      // The session's postcode is required by the schema; 00000 is the live chat's.
      user.setPostcode("");
    }
    if (!keptForCounsellor(checkIn, "age")) {
      user.setAge(null);
      user.setAgeInYears(null);
    }
    if (!keptForCounsellor(checkIn, "gender")) {
      user.setUserGender(null);
    }
    if (!keptForCounsellor(checkIn, "state")) {
      user.setState(null);
    }
    // With several topics asked first, the topics add-on is skipped and does not decide.
    if (!multipleTopics
        && addon(checkIn.journey(), "topics").isPresent()
        && !keptForCounsellor(checkIn, "topics")) {
      user.setTopicIds(new ArrayList<>());
    }
  }

  /** Whether an add-on's answer reaches the session; one the check-in does not have stays. */
  private static boolean keptForCounsellor(CheckIn checkIn, String addon) {
    var step = addon(checkIn.journey(), addon);
    return step.isEmpty()
        || !checkIn.hidden().contains(step.get().get("id"))
            && AnswerUse.of(step.get()).counsellor();
  }

  static Optional<Map<String, Object>> addon(Map<String, Object> journey, String addon) {
    return StepConditions.departure(journey).stream()
        .filter(step -> "addon".equals(step.get("kind")) && addon.equals(step.get("addon")))
        .findFirst();
  }

  private static Optional<Map<String, Object>> shownCore(CheckIn checkIn, String core) {
    return checkIn.shownSteps().stream().filter(step -> core.equals(step.get("core"))).findFirst();
  }
}
