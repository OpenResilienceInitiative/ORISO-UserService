package de.caritas.cob.userservice.api.service.matrix;

import static org.apache.commons.lang3.StringUtils.isBlank;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SupervisionNoticeTemplate;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SupervisionNoticeTemplateRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * ORISO-Frontend#1315 (ADR-008, addendum 2026-09-05): tells the advice seeker, in her own room,
 * that a supervisor of the counselling centre reads along. Posted once per session after a standing
 * supervisor was attached.
 *
 * <ul>
 *   <li><b>Names only the counselling centre.</b> The only placeholder is {@code {{agencyName}}};
 *       this class never learns who the supervisor is.
 *   <li><b>At most once per session.</b> {@link SessionRepository#claimSupervisionActiveNotice}
 *       sets a marker on the session before anything is sent, so a re-assignment or a case handover
 *       that attaches the next standing supervisor posts nothing. The claim is given back only when
 *       the notice certainly did not reach the room (no supervisor reads along any more, no client
 *       room or counsellor Matrix account, or a failure before the Matrix send).
 *   <li><b>Best-effort.</b> Nothing here throws to the caller: the case stays accepted and
 *       supervised whatever happens to the notice.
 * </ul>
 *
 * <p>Wording: a stored {@link SupervisionNoticeTemplate} for the session language wins over the
 * built-in draft below and is marked {@code "wording":"STORED"}, so the web app shows it as sent;
 * for the draft the app uses its own catalogue (reader's language and register). A stored text is
 * never sent to a session in another language; a language without its own draft gets the German
 * draft. <b>The built-in wording is a draft until the data protection officer signs it off</b>
 * (ADR-008 leaves the disclosure wording to the DPO); fr/ru/ti/tr are machine-drafted and need
 * native review.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SupervisionActiveNotice {

  public static final String TYPE = "SUPERVISION_ACTIVE";
  static final String STORED_WORDING = "STORED";
  static final String AGENCY_NAME_PLACEHOLDER = "{{agencyName}}";
  private static final String FALLBACK_LANGUAGE = "de";
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Built-in DRAFT wording per chat language, pending the data protection officer. */
  static final Map<String, String> DEFAULT_TEMPLATES =
      Map.of(
          "de",
          "In dieser Beratung liest bei {{agencyName}} eine erfahrene Supervisor:in mit. Das gehört"
              + " zur Arbeitsweise der Beratungsstelle und dient deiner Sicherheit. Sie schreibt dir"
              + " nicht und ist im Chat nicht sichtbar; sie unterstützt deine Berater:in fachlich."
              + " Mehr dazu findest du in den Datenschutzhinweisen der Beratungsstelle.",
          "en",
          "In this counselling session, an experienced supervisor at {{agencyName}} is reading"
              + " along. This is part of how the counselling centre works and is there for your"
              + " safety. They do not write to you and are not visible in the chat; they support"
              + " your counsellor professionally. You can find more in the counselling centre's"
              + " privacy notice.",
          "fr",
          "Dans cette consultation, un·e superviseur·e expérimenté·e de {{agencyName}} lit les"
              + " échanges. Cela fait partie du fonctionnement du centre de conseil et sert votre"
              + " sécurité. Cette personne ne vous écrit pas et n'est pas visible dans le chat ;"
              + " elle soutient votre conseiller·ère sur le plan professionnel. Vous trouverez plus"
              + " d'informations dans la politique de confidentialité du centre de conseil.",
          "ru",
          "В этой консультации опытный супервизор из {{agencyName}} читает переписку. Это часть"
              + " работы консультационного центра и служит вашей безопасности. Супервизор не пишет"
              + " вам и не виден в чате; он профессионально поддерживает вашего консультанта."
              + " Подробнее — в политике конфиденциальности консультационного центра.",
          "ti",
          "ኣብዚ ምኽሪ ካብ {{agencyName}} ተመኩሮ ዘለዎ ሱፐርቫይዘር ነቲ ዕላል የንብብ። እዚ ኣካል ናይ ኣሰራርሓ"
              + " ማእከል ምኽሪ ኮይኑ ንድሕንነትኩም እዩ። ሱፐርቫይዘር ኣይጽሕፈልኩምን፡ ኣብ ቻት ድማ ኣይርአን፤"
              + " ንኣማኻሪኹም ብሞያ ይድግፍ። ተወሳኺ ሓበሬታ ኣብ መምርሒ ብሕትና ናይ ማእከል ምኽሪ ክትረኽቡ"
              + " ትኽእሉ ኢኹም።",
          "tr",
          "Bu danışmanlıkta {{agencyName}} bünyesinden deneyimli bir süpervizör yazışmaları"
              + " okuyor. Bu, danışma merkezinin çalışma biçiminin bir parçasıdır ve güvenliğiniz"
              + " içindir. Süpervizör size yazmaz ve sohbette görünmez; danışmanınızı mesleki olarak"
              + " destekler. Daha fazla bilgiyi danışma merkezinin gizlilik bildiriminde"
              + " bulabilirsiniz.");

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull SupervisionNoticeTemplateRepository templateRepository;
  private final @NonNull AgencyService agencyService;
  private final @NonNull MatrixSessionSystemMessageService systemMessages;
  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;

  /**
   * Tells the advice seeker of this session that a supervisor reads along, unless she was told
   * already. Inside a transaction it waits for the commit, so a rolled-back attach tells nobody.
   * Never throws.
   *
   * @param sessionId the session whose standing supervisor was just attached
   */
  public void announce(Long sessionId) {
    try {
      // Only a real transaction can still roll the attach back. An empty synchronization scope
      // (e.g. @Transactional(NEVER) on the accept endpoint) committed the attach already, and a
      // later failure there would skip afterCommit and leave her untold.
      if (TransactionSynchronizationManager.isActualTransactionActive()
          && TransactionSynchronizationManager.isSynchronizationActive()) {
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void afterCommit() {
                postOnce(sessionId);
              }
            });
        return;
      }
      postOnce(sessionId);
    } catch (RuntimeException exception) {
      logSkipped(sessionId, exception);
    }
  }

  private void postOnce(Long sessionId) {
    boolean claimed = false;
    try {
      if (sessionId == null
          || sessionRepository.claimSupervisionActiveNotice(sessionId, LocalDateTime.now()) != 1) {
        return;
      }
      claimed = true;
      Session session = sessionRepository.findById(sessionId).orElse(null);
      String body = canPost(session) ? body(session) : null;
      if (body == null) {
        release(sessionId);
        return;
      }
      // postSystemMessage throws only before the Matrix send, which reports every failure as an
      // "error" result instead. A throw therefore means nothing reached her: the catch below gives
      // the claim back.
      if (!systemMessages.postSystemMessage(session, body, true)) {
        // Kept claimed: the Matrix client reports a read timeout after Synapse stored the event
        // the same way as a refusal, so "not accepted" may still mean "she has it". At most once
        // wins over at least once here.
        log.warn(
            "Supervision notice for session {} may not have reached the room; not retried",
            sessionId);
      }
    } catch (RuntimeException exception) {
      if (claimed) {
        release(sessionId);
      }
      logSkipped(sessionId, exception);
    }
  }

  /**
   * Whether the notice can and still should go out: a supervisor still reads along (an opt-out or a
   * removal may have committed since the attach), and the client room and the counsellor's Matrix
   * account exist, so a refusal for those reasons does not use up the one notice.
   */
  private boolean canPost(Session session) {
    if (session == null) {
      return false;
    }
    if (Boolean.TRUE.equals(session.getSupervisionOptedOut())
        || sessionSupervisorRepository.countBySessionIdAndIsActiveTrue(session.getId()) == 0) {
      log.info(
          "Supervision notice for session {} skipped: no supervisor reads along", session.getId());
      return false;
    }
    if (isBlank(session.getMatrixRoomId())
        || !systemMessages.hasConsultantMatrixIdentity(session)) {
      log.warn(
          "Supervision notice for session {} skipped: no client room or counsellor Matrix account",
          session.getId());
      return false;
    }
    return true;
  }

  private String body(Session session) {
    String agencyName =
        Optional.ofNullable(agencyService.getAgency(session.getAgencyId()))
            .map(AgencyDTO::getName)
            .orElse(null);
    if (isBlank(agencyName)) {
      log.warn(
          "Supervision notice for session {} skipped: counselling centre {} has no name",
          session.getId(),
          session.getAgencyId());
      return null;
    }
    var payload = new LinkedHashMap<String, Object>();
    payload.put("type", TYPE);
    payload.put("agencyName", agencyName);
    Wording wording = wordingFor(languageOf(session));
    payload.put("description", wording.text().replace(AGENCY_NAME_PLACEHOLDER, agencyName));
    if (wording.stored()) {
      // The app shows a stored (approved) wording as sent; the built-in draft it words in the
      // reader's language and register itself.
      payload.put("wording", STORED_WORDING);
    }
    try {
      return MatrixSessionSystemMessageService.SYSTEM_NOTIFICATION_PREFIX
          + JSON.writeValueAsString(payload);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("Cannot encode the supervision notice", exception);
    }
  }

  /** The text for a language, and whether an operator stored it (else the built-in draft). */
  private record Wording(String text, boolean stored) {
    static Wording draft(String text) {
      return new Wording(text, false);
    }
  }

  /**
   * A stored text is used only for its own language (ORISO-Frontend#2926, decision 6b): the
   * approved German wording never reaches a session in another language. Without a stored text the
   * session gets the built-in draft for its language, else the German draft.
   */
  private Wording wordingFor(String language) {
    return stored(language)
        .map(text -> new Wording(text, true))
        .orElseGet(
            () ->
                Wording.draft(
                    DEFAULT_TEMPLATES.getOrDefault(
                        language, DEFAULT_TEMPLATES.get(FALLBACK_LANGUAGE))));
  }

  private Optional<String> stored(String language) {
    return templateRepository
        .findById(language)
        .map(SupervisionNoticeTemplate::getTemplate)
        .filter(text -> !isBlank(text));
  }

  private static String languageOf(Session session) {
    return session.getLanguageCode() == null
        ? FALLBACK_LANGUAGE
        : session.getLanguageCode().name().toLowerCase(Locale.ROOT);
  }

  private void release(Long sessionId) {
    try {
      sessionRepository.releaseSupervisionActiveNotice(sessionId);
    } catch (RuntimeException exception) {
      log.warn(
          "Could not release the supervision notice claim of session {} ({})",
          sessionId,
          exception.getClass().getSimpleName());
    }
  }

  private static void logSkipped(Long sessionId, RuntimeException exception) {
    log.warn(
        "Supervision notice for session {} not posted; the case stays accepted and supervised ({})",
        sessionId,
        exception.getClass().getSimpleName());
  }
}
