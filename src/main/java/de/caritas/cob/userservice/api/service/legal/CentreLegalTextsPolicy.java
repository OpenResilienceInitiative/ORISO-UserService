package de.caritas.cob.userservice.api.service.legal;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.CENTRE_LEGAL_TEXTS_MISSING;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import java.util.Locale;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;

/**
 * ORISO-Frontend#3068: new counselling only starts in a centre that published its own privacy
 * policy, imprint and consent text. AgencyService decides that and reports it with the centre; this
 * class refuses the work. An AgencyService that does not report it yet blocks nothing.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class CentreLegalTextsPolicy {

  /** True when no topic of the centre may start new counselling. */
  public static boolean isBlocked(AgencyDTO agency) {
    return Boolean.TRUE.equals(agency.getLegalTextsMissing());
  }

  /** True when the centre, or this topic of it, may not start new counselling. */
  public static boolean isBlocked(AgencyDTO agency, Long topicId) {
    return isBlocked(agency)
        || topicId != null
            && agency.getLegallyBlockedTopicIds() != null
            && agency.getLegallyBlockedTopicIds().contains(topicId);
  }

  /** Refuses with 403 and {@code X-Reason: CENTRE_LEGAL_TEXTS_MISSING}. */
  public static void requireReleased(AgencyDTO agency, Long topicId) {
    if (agency != null && isBlocked(agency, topicId)) {
      throw refusal();
    }
  }

  /**
   * {@link #requireReleased} for a case that opens now. At a partly blocked centre the topic
   * decides, so it must be one the centre serves and has released.
   */
  public static void requireReleasedTopic(AgencyDTO agency, Long topicId) {
    var blockedTopics = agency == null ? null : agency.getLegallyBlockedTopicIds();
    if (blockedTopics != null
        && !blockedTopics.isEmpty()
        && (topicId == null
            || agency.getTopicIds() == null
            || !agency.getTopicIds().contains(topicId))) {
      throw refusal();
    }
    requireReleased(agency, topicId);
  }

  /** The refusal, worded in the language of the request: German, otherwise English. */
  public static CustomValidationHttpStatusException refusal() {
    var german = Locale.GERMAN.getLanguage().equals(LocaleContextHolder.getLocale().getLanguage());
    return new CustomValidationHttpStatusException(
        CENTRE_LEGAL_TEXTS_MISSING,
        HttpStatus.FORBIDDEN,
        german
            ? "Diese Beratungsstelle ist wegen einer rechtlichen Umstellung beim Datenschutz"
                + " vorübergehend gesperrt. Sie nimmt neue Beratungen an, sobald sie ihre eigenen"
                + " Rechtstexte veröffentlicht hat."
            : "This counselling centre is temporarily blocked because of a legal and data"
                + " protection reset. It takes new counselling once it has published its own legal"
                + " texts.");
  }
}
