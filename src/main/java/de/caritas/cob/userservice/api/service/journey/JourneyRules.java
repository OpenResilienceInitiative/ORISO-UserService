package de.caritas.cob.userservice.api.service.journey;

import java.text.Normalizer;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules a stored journey must keep, the same ones the Admin applies before it saves (ADR-036
 * decisions 36 to 39, amended by ADR-040). The server does not trust the Admin: a journey or layer
 * that breaks a rule is refused with {@link IllegalArgumentException}, which the controller answers
 * with 400.
 *
 * <p>Journeys are handled as the JSON the Admin edits ({@code Map<String, Object>}); only the
 * fields the rules need are read, everything else is stored as it came.
 */
public final class JourneyRules {

  public static final List<String> PHASES = List.of("departure", "flight", "arrival");

  /** What Träger and Beratungsstelle may change: on board and arrival, never the check-in. */
  public static final List<String> LOWER_LEVEL_PHASES = List.of("flight", "arrival");

  static final Set<String> CONVERSATION_TYPES =
      Set.of("AGENCY_COUNSELLING", "LIVE_CHAT", "SELF_HELP", "INTERNAL_GROUP");

  private static final Set<String> STEP_KINDS =
      Set.of("core", "addon", "question", "rating", "panel", "message");

  /** Groups have no check-in: nobody registers into a group through a journey. */
  private static final Set<String> WITHOUT_DEPARTURE = Set.of("SELF_HELP", "INTERNAL_GROUP");

  public static final Pattern ID = Pattern.compile("[A-Za-z0-9:._@-]{1,64}");
  private static final Pattern SLUG = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
  private static final int MAX_SLUG = 64;

  private static final Set<String> ADDONS =
      Set.of("age", "state", "accountCompletion", "gender", "topics", "language");

  /** Add-ons that may share a check-in screen with a neighbouring step. */
  private static final Set<String> LINKABLE_ADDONS =
      Set.of("age", "gender", "language", "state", "topics");

  private static final Pattern OPTION_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

  /** The check-in steps the Admin marks "Must": no check-in of the type may lack them. */
  private static final Map<String, List<String>> MUST_CHECK_IN_STEPS =
      Map.of(
          "AGENCY_COUNSELLING", List.of("topic", "username", "consent"),
          "LIVE_CHAT", List.of("topic", "consent"));

  /** The cores the Frontend shows together on its last check-in screen, the account page. */
  private static final Set<String> ACCOUNT_CORES = Set.of("username", "consent", "email");

  private static final Set<String> HANDOVER_FIELDS = Set.of("headline", "subline", "cta", "cards");
  private static final Set<String> HANDOVER_CARD_FIELDS =
      Set.of("id", "title", "text", "artwork", "image");
  private static final int MAX_HANDOVER_CARDS = 6;
  private static final int MAX_HANDOVER_TEXT = 500;

  /** The pictures of the Frontend's artwork catalogue a handover card may show. */
  private static final Set<String> HANDOVER_ARTWORK =
      Set.of(
          "process.write",
          "process.counsellor",
          "process.reply",
          "liveChat.wait",
          "liveChat.consent",
          "liveChat.anonymous",
          "selfHelp.format",
          "selfHelp.alias",
          "selfHelp.dates",
          "whyLocal.localHelp",
          "whyLocal.stateLaw",
          "whyLocal.anonymous",
          "whyLocal.inPerson");

  private JourneyRules() {}

  /** Checks a whole platform journey whose id is {@code journeyId}. */
  public static void checkJourney(String journeyId, Map<String, Object> journey) {
    require(journey != null, "journey missing");
    require(Objects.equals(journey.get("id"), journeyId), "journey id must match the path");
    var type = journey.get("conversationType");
    require(
        type instanceof String && CONVERSATION_TYPES.contains(type), "unknown conversation type");
    var phases = asMap(journey.get("phases"), "phases");
    require(phases.keySet().stream().allMatch(PHASES::contains), "unknown phase");
    var stepIds = new HashSet<String>();
    for (var phase : PHASES) {
      var steps = steps(phases.get(phase), phase);
      if (phase.equals("departure") && WITHOUT_DEPARTURE.contains(type)) {
        require(steps.isEmpty(), "this conversation type has no check-in");
      }
      checkSteps(phase, steps, stepIds);
    }
    checkQuestions(phases);
    StepConditions.check(journey);
    checkUses(steps(phases.get("departure"), "departure"));
    var routes = asMap(journey.get("routes"), "routes");
    var registration = list(routes.get("registration"), "routes.registration");
    require(
        registration.stream()
            .allMatch(
                id ->
                    (id instanceof Integer || id instanceof Long) && ((Number) id).longValue() > 0),
        "registration topics must be topic ids");
    require(
        registration.isEmpty() || "AGENCY_COUNSELLING".equals(type),
        "only Mailberatung has a registration route");
    var linkIds = new HashSet<String>();
    for (var entry : list(routes.get("links"), "routes.links")) {
      var link = asMap(entry, "link");
      require(link.get("id") instanceof String id && ID.matcher(id).matches(), "link id invalid");
      require(linkIds.add((String) link.get("id")), "link id used twice");
      var slug = link.get("slug");
      require(slug == null || slug instanceof String s && isSlug(s), "link slug invalid");
      require(link.get("name") == null || link.get("name") instanceof String, "link name invalid");
      require(
          link.get("agencyId") == null
              || (link.get("agencyId") instanceof Integer || link.get("agencyId") instanceof Long)
                  && ((Number) link.get("agencyId")).longValue() > 0,
          "link centre invalid");
    }
    checkMustSteps((String) type, steps(phases.get("departure"), "departure"));
    if ("AGENCY_COUNSELLING".equals(type)) {
      checkCentreBeforeConsent(
          steps(phases.get("departure"), "departure"),
          registration,
          list(routes.get("links"), "routes.links"));
    }
    checkTopicFirst(steps(phases.get("departure"), "departure"));
    checkAccountLast(steps(phases.get("departure"), "departure"));
    checkHandover(journey.get("handover"), type);
  }

  private static void checkMustSteps(String type, List<Object> departure) {
    if (departure.isEmpty()) {
      return;
    }
    for (var core : MUST_CHECK_IN_STEPS.getOrDefault(type, List.of())) {
      require(indexOfCore(departure, core) >= 0, "the check-in must contain the step " + core);
    }
  }

  /** The registration starts with the topic (ADR-040 decision 1, T1). */
  private static void checkTopicFirst(List<Object> departure) {
    var topic = indexOfCore(departure, "topic");
    if (topic > 0) {
      throw new IllegalArgumentException(
          "the topic step must be the first step of the check-in: "
              + ((Map<?, ?>) departure.get(topic)).get("id"));
    }
  }

  /** The account page is the last check-in screen (ADR-040 round 3, A1). */
  private static void checkAccountLast(List<Object> departure) {
    var accountSeen = false;
    for (var entry : departure) {
      var step = (Map<?, ?>) entry;
      var isAccount = "core".equals(step.get("kind")) && ACCOUNT_CORES.contains(step.get("core"));
      require(
          isAccount || !accountSeen,
          "no step can follow the account steps of the check-in: " + step.get("id"));
      accountSeen |= isAccount;
    }
  }

  /** The screen after the registration (ADR-040 round 3, C). */
  private static void checkHandover(Object value, Object conversationType) {
    if (value == null) {
      return;
    }
    require(
        "AGENCY_COUNSELLING".equals(conversationType),
        "only Mailberatung has a screen after the registration");
    var handover = asMap(value, "handover");
    require(
        HANDOVER_FIELDS.containsAll(handover.keySet()),
        "handover has unknown fields: " + handover.keySet());
    checkHandoverText(handover.get("headline"), "handover headline");
    checkHandoverText(handover.get("subline"), "handover subline");
    checkHandoverText(handover.get("cta"), "handover cta");
    if (handover.get("cards") == null) {
      return;
    }
    var cards = list(handover.get("cards"), "handover cards");
    require(
        !cards.isEmpty() && cards.size() <= MAX_HANDOVER_CARDS,
        "handover needs 1 to " + MAX_HANDOVER_CARDS + " cards");
    var cardIds = new HashSet<String>();
    for (var entry : cards) {
      var card = asMap(entry, "handover card");
      require(
          card.get("id") instanceof String id && OPTION_ID.matcher(id).matches(),
          "handover card id invalid: " + card.get("id"));
      var id = (String) card.get("id");
      require(cardIds.add(id), "handover card id used twice: " + id);
      require(
          HANDOVER_CARD_FIELDS.containsAll(card.keySet()),
          "handover card has unknown fields: " + id);
      require(card.get("title") != null, "handover card needs a title: " + id);
      checkHandoverText(card.get("title"), "handover card title " + id);
      require(
          ((Map<?, ?>) card.get("title"))
              .values().stream().anyMatch(text -> !((String) text).isBlank()),
          "handover card needs a title: " + id);
      checkHandoverText(card.get("text"), "handover card text " + id);
      require(
          card.get("artwork") == null || HANDOVER_ARTWORK.contains(card.get("artwork")),
          "handover card artwork unknown: " + id);
      require(
          card.get("artwork") == null || card.get("image") == null,
          "handover card has both an artwork and an image: " + id);
      require(
          card.get("image") == null || JourneyImageService.isId(card.get("image")),
          "handover card image unknown: " + id);
    }
  }

  public static Map<String, String> handoverImages(Map<String, Object> journey) {
    var images = new LinkedHashMap<String, String>();
    if (!(journey.get("handover") instanceof Map<?, ?> handover)
        || !(handover.get("cards") instanceof List<?> cards)) {
      return images;
    }
    for (var entry : cards) {
      if (entry instanceof Map<?, ?> card && card.get("image") instanceof String image) {
        images.put(String.valueOf(card.get("id")), image);
      }
    }
    return images;
  }

  /** A text in each language, as elsewhere in the journey; absent means the default. */
  private static void checkHandoverText(Object value, String name) {
    if (value == null) {
      return;
    }
    require(
        value instanceof Map<?, ?> texts
            && texts.keySet().stream().allMatch(String.class::isInstance)
            && texts.values().stream().allMatch(String.class::isInstance),
        name + " must be a text per language");
    require(
        ((Map<?, ?>) value)
            .values().stream().allMatch(text -> ((String) text).length() <= MAX_HANDOVER_TEXT),
        name + " is longer than " + MAX_HANDOVER_TEXT + " characters");
  }

  /**
   * Question ids name an answer in records, statistics and centre criteria, so one id means one
   * question in the whole journey; option ids are read the same way.
   */
  private static void checkQuestions(Map<String, Object> phases) {
    var questionIds = new HashSet<Object>();
    for (var phase : PHASES) {
      for (var step : steps(phases.get(phase), phase)) {
        for (var question : JourneyQuestions.questions((Map<?, ?>) step)) {
          require(
              question.get("id") == null || questionIds.add(question.get("id")),
              "question id used twice: " + question.get("id"));
          checkOptions(question);
        }
      }
    }
  }

  private static void checkOptions(Map<?, ?> question) {
    var ids = new HashSet<String>();
    for (var id : JourneyQuestions.optionIds(question)) {
      require(
          id instanceof String text
              && OPTION_ID.matcher(text).matches()
              && !JourneyQuestions.OTHER_OPTION.equals(text),
          "option id invalid");
      require(ids.add((String) id), "option id used twice: " + id);
    }
  }

  /**
   * Topic and centre are known before the consent (ADR-014 decision 5, ADR-040 decision 14): a
   * check-in that anyone can reach without a preselected centre chooses one before the consent.
   */
  private static void checkCentreBeforeConsent(
      List<Object> steps, List<Object> registration, List<Object> links) {
    if (steps.isEmpty()) {
      return;
    }
    var everyEntryFixesCentre =
        registration.isEmpty()
            && links.stream()
                .allMatch(link -> link instanceof Map<?, ?> map && map.get("agencyId") != null);
    if (everyEntryFixesCentre) {
      return;
    }
    var agency = indexOfCore(steps, "agency");
    var consent = indexOfCore(steps, "consent");
    require(
        agency >= 0 && (consent < 0 || agency < consent),
        "the check-in must choose the Beratungsstelle before the consent");
  }

  /** A free text answer is never kept for the statistics (ADR-040 decision 7). */
  private static void checkUses(List<Object> departure) {
    for (var entry : departure) {
      var step = (Map<?, ?>) entry;
      checkUseShape(step);
      if (step.get("questions") instanceof List<?> questions) {
        for (var question : questions) {
          if (question instanceof Map<?, ?> map) {
            checkUseShape(map);
            require(
                !(JourneyQuestions.isFreeText(map) && AnswerUse.of(map).statistics()),
                "a free text answer cannot be used for the statistics");
          }
        }
      }
    }
  }

  private static void checkUseShape(Map<?, ?> holder) {
    var use = holder.get("use");
    require(
        use == null
            || use instanceof Map<?, ?> map
                && map.values().stream().allMatch(Boolean.class::isInstance),
        "answer use invalid");
  }

  /**
   * A question keeps its id only with the same meaning (ADR-036 decision 38): its version never
   * goes back, and changing what an answer is used for raises it, so stored answers, statistics and
   * centre criteria keep reading the version they were given for.
   */
  public static void checkQuestionChanges(Map<String, Object> journey, Map<String, Object> stored) {
    var before = questionsById(stored);
    questionsById(journey)
        .forEach(
            (id, question) -> {
              var old = before.get(id);
              if (old == null) {
                return;
              }
              require(
                  versionOf(question) >= versionOf(old),
                  "a question version cannot go back: " + id);
              if (!AnswerUse.of(old).equals(AnswerUse.of(question))) {
                require(
                    versionOf(question) > versionOf(old),
                    "changing what an answer is used for raises the question version");
              }
            });
  }

  private static Map<String, Map<?, ?>> questionsById(Map<String, Object> journey) {
    var questions = new LinkedHashMap<String, Map<?, ?>>();
    if (journey == null || !(journey.get("phases") instanceof Map<?, ?> phases)) {
      return questions;
    }
    for (var steps : phases.values()) {
      if (steps instanceof List<?> list) {
        for (var step : list) {
          if (step instanceof Map<?, ?> map) {
            for (var question : JourneyQuestions.questions(map)) {
              if (question.get("id") != null) {
                questions.put(map.get("id") + "/" + question.get("id"), question);
              }
            }
          }
        }
      }
    }
    return questions;
  }

  private static long versionOf(Map<?, ?> question) {
    return question.get("version") instanceof Number number ? number.longValue() : 1;
  }

  /** Checks the layer of a Träger or Beratungsstelle: only on-board and arrival steps. */
  public static void checkLayer(Map<String, Object> phases) {
    require(phases != null, "phases missing");
    require(
        phases.keySet().stream().allMatch(LOWER_LEVEL_PHASES::contains),
        "a Träger or Beratungsstelle may change on board and arrival only");
    var stepIds = new HashSet<String>();
    for (var entry : phases.entrySet()) {
      checkSteps(entry.getKey(), steps(entry.getValue(), entry.getKey()), stepIds);
    }
  }

  /**
   * Gives every link of {@code journey} without a slug its slug, unique among {@code taken}, and
   * keeps the slug a link already had in {@code stored}: an address once saved never changes
   * (decision 39). {@code taken} holds the slugs of every other platform journey.
   */
  @SuppressWarnings("unchecked")
  public static void fixSlugs(
      Map<String, Object> journey, Map<String, Object> stored, Collection<String> takenElsewhere) {
    var before = slugsById(stored);
    var taken = new HashSet<>(takenElsewhere);
    var links = list(asMap(journey.get("routes"), "routes").get("links"), "routes.links");
    // Slugs this journey keeps or brings come first, so a new link never takes one of them.
    for (var entry : links) {
      var link = (Map<String, Object>) entry;
      var kept = before.get((String) link.get("id"));
      if (kept != null) {
        require(
            link.get("slug") == null || kept.equals(link.get("slug")),
            "a saved link address cannot change");
        link.put("slug", kept);
      }
      var slug = (String) link.get("slug");
      if (slug != null) {
        require(taken.add(slug), "link address already used: " + slug);
      }
    }
    for (var entry : links) {
      var link = (Map<String, Object>) entry;
      if (link.get("slug") == null) {
        var name = link.get("name") instanceof String text ? text : "";
        var slug = freeSlug(slugOf(name), taken);
        taken.add(slug);
        link.put("slug", slug);
      }
    }
  }

  /** The slugs of a journey's links, by link id. */
  @SuppressWarnings("unchecked")
  public static Map<String, String> slugsById(Map<String, Object> journey) {
    var slugs = new LinkedHashMap<String, String>();
    if (journey == null || !(journey.get("routes") instanceof Map<?, ?> routes)) {
      return slugs;
    }
    if (routes.get("links") instanceof List<?> links) {
      for (var entry : links) {
        if (entry instanceof Map<?, ?> link
            && link.get("id") instanceof String id
            && link.get("slug") instanceof String slug) {
          slugs.put(id, slug);
        }
      }
    }
    return slugs;
  }

  /** The topics whose registration runs this journey. */
  public static Set<Long> registrationTopics(Map<String, Object> journey) {
    var topics = new HashSet<Long>();
    if (journey != null
        && journey.get("routes") instanceof Map<?, ?> routes
        && routes.get("registration") instanceof List<?> ids) {
      ids.forEach(
          id -> {
            if (id instanceof Number number) {
              topics.add(number.longValue());
            }
          });
    }
    return topics;
  }

  /** The step ids of a journey, for the rule that no two journeys share one. */
  public static Set<String> stepIds(Map<String, Object> journey) {
    var ids = new HashSet<String>();
    if (journey.get("phases") instanceof Map<?, ?> phases) {
      for (var steps : phases.values()) {
        if (steps instanceof List<?> list) {
          for (var step : list) {
            if (step instanceof Map<?, ?> map && map.get("id") instanceof String id) {
              ids.add(id);
            }
          }
        }
      }
    }
    return ids;
  }

  static String slugOf(String name) {
    var text =
        (name == null ? "" : name)
            .toLowerCase()
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("ß", "ss");
    var plain =
        Normalizer.normalize(text, Normalizer.Form.NFKD)
            .replaceAll("[^a-z0-9]+", "-")
            .replaceAll("^-+|-+$", "");
    if (plain.length() > MAX_SLUG - 4) {
      plain = plain.substring(0, MAX_SLUG - 4).replaceAll("-+$", "");
    }
    return plain.isEmpty() ? "link" : plain;
  }

  private static String freeSlug(String base, Set<String> taken) {
    if (!taken.contains(base)) {
      return base;
    }
    var number = 2;
    while (taken.contains(base + "-" + number)) {
      number++;
    }
    return base + "-" + number;
  }

  static boolean isSlug(String slug) {
    return slug.length() <= MAX_SLUG && SLUG.matcher(slug).matches();
  }

  private static void checkSteps(String phase, List<Object> steps, Set<String> stepIds) {
    for (var index = 0; index < steps.size(); index++) {
      var step = asMap(steps.get(index), "step");
      require(step.get("id") instanceof String id && ID.matcher(id).matches(), "step id invalid");
      require(stepIds.add((String) step.get("id")), "step id used twice: " + step.get("id"));
      var kind = step.get("kind");
      require(kind instanceof String && STEP_KINDS.contains(kind), "unknown step kind");
      require(
          !"addon".equals(kind)
              || step.get("addon") instanceof String addon && ADDONS.contains(addon),
          "unknown add-on: " + step.get("addon"));
      require(
          !(phase.equals("departure") && kind.equals("message")),
          "a chat message cannot be part of the check-in");
      if (!phase.equals("departure")) {
        StepConditions.requireNoCondition(phase, step);
      }
      checkWithPrevious(phase, step, index == 0 ? null : steps.get(index - 1));
    }
  }

  /** Check-in steps may share a screen with the step before them (ADR-040, screens). */
  private static void checkWithPrevious(String phase, Map<String, Object> step, Object previous) {
    var withPrevious = step.get("withPrevious");
    var id = step.get("id");
    require(
        withPrevious == null || withPrevious instanceof Boolean,
        "withPrevious must be true or false: " + id);
    if (!Boolean.TRUE.equals(withPrevious)) {
      return;
    }
    require(phase.equals("departure"), "only check-in steps can share a screen: " + id);
    require(previous != null, "the first check-in step cannot share a screen: " + id);
    require(
        isLinkable(step) && isLinkable((Map<?, ?>) previous),
        "this step cannot share a screen with the step before it: " + id);
  }

  private static boolean isLinkable(Map<?, ?> step) {
    return switch (String.valueOf(step.get("kind"))) {
      case "question" -> true;
      case "addon" -> LINKABLE_ADDONS.contains(step.get("addon"));
      case "core" -> "postcode".equals(step.get("core"));
      default -> false;
    };
  }

  private static int indexOfCore(List<Object> steps, String core) {
    for (var index = 0; index < steps.size(); index++) {
      if (steps.get(index) instanceof Map<?, ?> step && core.equals(step.get("core"))) {
        return index;
      }
    }
    return -1;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object value, String name) {
    require(value instanceof Map, name + " must be an object");
    return (Map<String, Object>) value;
  }

  private static List<Object> steps(Object value, String phase) {
    return value == null ? List.of() : list(value, "phases." + phase);
  }

  @SuppressWarnings("unchecked")
  private static List<Object> list(Object value, String name) {
    if (value == null) {
      return List.of();
    }
    require(value instanceof List, name + " must be a list");
    return (List<Object>) value;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
