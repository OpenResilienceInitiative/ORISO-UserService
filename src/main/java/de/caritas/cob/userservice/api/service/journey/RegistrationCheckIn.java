package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM;
import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM_SCOPE_ID;

import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.JourneyRecord;
import de.caritas.cob.userservice.api.port.out.JourneyRecordRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient.MatchRequest;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.Collection;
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
    var gender = SESSION_GENDERS.getOrDefault(user.getUserGender(), user.getUserGender());
    var hidden =
        StepConditions.hiddenStepIds(
            journey,
            new StepConditions.Given(
                user.getMainTopicId(), user.getTopicIds(), user.getProcessAnswers()));
    var answers = new LinkedHashMap<String, Object>();
    if (user.getProcessAnswers() != null) {
      user.getProcessAnswers()
          .forEach(
              (stepId, answer) -> {
                if (!hidden.contains(stepId)) {
                  answers.put(stepId, answer);
                }
              });
    }
    var checkIn =
        new CheckIn(
            user.getProcessJourneyId(),
            journey,
            hidden,
            answers,
            user.getMainTopicId(),
            user.getTopicIds() == null ? List.of() : List.copyOf(user.getTopicIds()),
            user.getAge(),
            gender,
            user.getState(),
            StringUtils.trimToNull(user.getPostcode()));
    var postcodeStep = shownCore(checkIn, "postcode");
    if (postcodeStep.map(AnswerUse::of).filter(AnswerUse::stored).isPresent()) {
      requirePostcode(user);
    }
    if (opensEnquiry) {
      checkCentre(user, checkIn);
    }
    keepForSession(user, checkIn, postcodeStep);
    user.setUserGender(user.getUserGender() == null ? null : gender);
    return Optional.of(checkIn);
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
    agencyMatch
        .matchingAgencyIds(
            new MatchRequest(
                checkIn.mainTopicId(),
                checkIn.postcode(),
                user.getMatchAnswers() != null
                    ? user.getMatchAnswers()
                    : choicesByQuestion(checkIn),
                checkIn.topicIds()),
            TenantContext.getCurrentTenant())
        .ifPresent(fitting -> requireCentre(fitting.contains(agencyId)));
  }

  private static void requireCentre(boolean fits) {
    if (!fits) {
      throw new BadRequestException("The chosen Beratungsstelle does not fit the registration");
    }
  }

  /** The chosen options per question of the shown steps, as the matching criteria read them. */
  static Map<String, List<String>> choicesByQuestion(CheckIn checkIn) {
    var result = new LinkedHashMap<String, List<String>>();
    for (var step : checkIn.shownSteps()) {
      if (step.get("questions") instanceof List<?> questions) {
        for (var question : questions) {
          if (question instanceof Map<?, ?> map) {
            var chosen = new ArrayList<String>();
            StepConditions.choices(checkIn.answers(), step.get("id"), map.get("id"))
                .forEach(
                    choice -> {
                      if (choice instanceof String text) {
                        chosen.add(text);
                      }
                    });
            if (!chosen.isEmpty()) {
              result.put(String.valueOf(map.get("id")), chosen);
            }
          }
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
      UserDTO user, CheckIn checkIn, Optional<Map<String, Object>> postcodeStep) {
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
    if (addon(checkIn.journey(), "topics").isPresent() && !keptForCounsellor(checkIn, "topics")) {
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
