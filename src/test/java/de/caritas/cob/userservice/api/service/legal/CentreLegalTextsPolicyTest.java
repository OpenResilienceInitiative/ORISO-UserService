package de.caritas.cob.userservice.api.service.legal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;

/** ORISO-Frontend#3068: no new counselling in a centre without its own published legal texts. */
class CentreLegalTextsPolicyTest {

  @AfterEach
  void resetLocale() {
    LocaleContextHolder.resetLocaleContext();
  }

  @Test
  void refusesABlockedCentreWithForbiddenAndTheReason() {
    var refusal = refusalFor(new AgencyDTO().legalTextsMissing(true), null);

    assertThat(refusal.getHttpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo("CENTRE_LEGAL_TEXTS_MISSING");
  }

  @Test
  void refusesOnlyTheBlockedTopicOfAReleasedCentre() {
    var agency = new AgencyDTO().legalTextsMissing(false).legallyBlockedTopicIds(List.of(7L));

    assertThat(refusalFor(agency, 7L)).isNotNull();
    assertThatCode(() -> CentreLegalTextsPolicy.requireReleased(agency, 8L))
        .doesNotThrowAnyException();
  }

  @Test
  void allowsACentreWhoseAgencyServiceDoesNotReportTheStateYet() {
    assertThatCode(() -> CentreLegalTextsPolicy.requireReleased(new AgencyDTO(), 7L))
        .doesNotThrowAnyException();
  }

  @Test
  void wordsTheRefusalInGermanAndOtherwiseInEnglish() {
    LocaleContextHolder.setLocale(Locale.GERMANY);
    assertThat(CentreLegalTextsPolicy.refusal()).hasMessageContaining("rechtlichen Umstellung");

    LocaleContextHolder.setLocale(Locale.FRENCH);
    assertThat(CentreLegalTextsPolicy.refusal())
        .hasMessageContaining("legal and data protection reset");
  }

  private static CustomValidationHttpStatusException refusalFor(AgencyDTO agency, Long topicId) {
    return catchThrowableOfType(
        CustomValidationHttpStatusException.class,
        () -> CentreLegalTextsPolicy.requireReleased(agency, topicId));
  }
}
