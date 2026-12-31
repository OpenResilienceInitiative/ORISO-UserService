package de.caritas.cob.userservice.api.service.notification;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.email.OrisoEmailBrand;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantData;
import java.net.URI;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class SupervisorAddedEmailNotificationService {
  private static final DateTimeFormatter TIMESTAMP =
      DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm");

  private final @NonNull TenantSystemEmailRouteService emailRoutes;
  private final @NonNull TenantSystemEmailDelivery emailDelivery;
  private final @NonNull UserService userService;
  private final @NonNull TenantTemplateSupplier tenantTemplateSupplier;
  private final @NonNull OrisoEmailRenderer emailRenderer;
  private final @NonNull OrisoEmailBrand emailBrand;
  private final @NonNull TenantService tenantPolicies;
  private final @NonNull SessionRepository sessions;

  @Value("${system.notification.frontend.base-url}")
  private String publicFrontendBaseUrl;

  @Value("${multitenancy.enabled}")
  private boolean multitenancyEnabled;

  @Value("${identity.email-dummy-suffix}")
  private String emailDummySuffix;

  @Async
  public void notifySupervisorAdded(
      User sessionUser,
      Consultant supervisor,
      Long sessionId,
      TenantData tenantData,
      String accessToken) {
    sendSupervisorAdded(sessionUser, supervisor, sessionId, tenantData, true);
  }

  /**
   * ORISO-Frontend#2494 *6: a swap mails the supervisors as usual; the advice seeker gets at most
   * one mail, and only when the counsellor chose to tell them.
   */
  @Async
  public void notifySupervisorAdded(
      User sessionUser,
      Consultant supervisor,
      Long sessionId,
      TenantData tenantData,
      String accessToken,
      boolean includeAdviceSeeker) {
    sendSupervisorAdded(sessionUser, supervisor, sessionId, tenantData, includeAdviceSeeker);
  }

  private void sendSupervisorAdded(
      User sessionUser,
      Consultant supervisor,
      Long sessionId,
      TenantData tenantData,
      boolean includeAdviceSeeker) {
    var session = loadEmailableSession(sessionId);
    if (session == null) return;
    Long tenantId = resolveTenantId(tenantData, session, sessionUser, supervisor);
    var route = resolveRoute(tenantId, TenantSystemEmailDelivery.Purpose.SUPERVISOR_ADDED);
    if (route == null) {
      return;
    }
    String appUrl = resolveAppFrontendUrlSafely(tenantData, tenantId);
    String consultantChatUrl = buildSessionUrl(appUrl, sessionId, true);

    User recipientUser = resolveUserWithEmail(sessionUser);
    if (includeAdviceSeeker
        && hasValidUserEmail(recipientUser)
        && traegerAllowsAdviceSeekerEmail(tenantId, session)) {
      // Neither the case reference nor a session-specific route reaches the advice seeker's
      // copy: both name what happened as precisely as the anonymised statement text refuses to.
      renderAndSendTeamChange(
          tenantId,
          route,
          TenantSystemEmailDelivery.Purpose.SUPERVISOR_ADDED,
          recipientUser.getEmail(),
          "advice seeker",
          () -> {
            LanguageCode language = languageCodeOf(recipientUser);
            return renderTeamChange(
                language, askerStatementSupervisorJoined(language), appUrl, appUrl, null, tenantId);
          });
    }

    if (hasValidConsultantEmail(supervisor)) {
      renderAndSendTeamChange(
          tenantId,
          route,
          TenantSystemEmailDelivery.Purpose.SUPERVISOR_ADDED,
          supervisor.getEmail(),
          "counsellor",
          () -> {
            LanguageCode language = languageCodeOf(supervisor);
            return renderTeamChange(
                language,
                staffStatementSupervisorAdded(language),
                appUrl,
                consultantChatUrl,
                sessionId,
                tenantId);
          });
    }
  }

  @Async
  public void notifySupervisorRemoved(
      User sessionUser,
      Consultant supervisor,
      Long sessionId,
      TenantData tenantData,
      String accessToken) {
    sendSupervisorRemoved(sessionUser, supervisor, sessionId, tenantData, true);
  }

  /**
   * ORISO-Frontend#2494 *6: a swap mails the supervisors as usual; the advice seeker gets at most
   * one mail, and only when the counsellor chose to tell them.
   */
  @Async
  public void notifySupervisorRemoved(
      User sessionUser,
      Consultant supervisor,
      Long sessionId,
      TenantData tenantData,
      String accessToken,
      boolean includeAdviceSeeker) {
    sendSupervisorRemoved(sessionUser, supervisor, sessionId, tenantData, includeAdviceSeeker);
  }

  private void sendSupervisorRemoved(
      User sessionUser,
      Consultant supervisor,
      Long sessionId,
      TenantData tenantData,
      boolean includeAdviceSeeker) {
    var session = loadEmailableSession(sessionId);
    if (session == null) return;
    Long tenantId = resolveTenantId(tenantData, session, sessionUser, supervisor);
    var route = resolveRoute(tenantId, TenantSystemEmailDelivery.Purpose.SUPERVISOR_REMOVED);
    if (route == null) {
      return;
    }
    String appUrl = resolveAppFrontendUrlSafely(tenantData, tenantId);
    String consultantChatUrl = buildSessionUrl(appUrl, sessionId, true);

    User recipientUser = resolveUserWithEmail(sessionUser);
    if (includeAdviceSeeker
        && hasValidUserEmail(recipientUser)
        && traegerAllowsAdviceSeekerEmail(tenantId, session)) {
      renderAndSendTeamChange(
          tenantId,
          route,
          TenantSystemEmailDelivery.Purpose.SUPERVISOR_REMOVED,
          recipientUser.getEmail(),
          "advice seeker",
          () -> {
            LanguageCode language = languageCodeOf(recipientUser);
            return renderTeamChange(
                language, askerStatementSupervisorLeft(language), appUrl, appUrl, null, tenantId);
          });
    }

    if (hasValidConsultantEmail(supervisor)) {
      renderAndSendTeamChange(
          tenantId,
          route,
          TenantSystemEmailDelivery.Purpose.SUPERVISOR_REMOVED,
          supervisor.getEmail(),
          "counsellor",
          () -> {
            LanguageCode language = languageCodeOf(supervisor);
            return renderTeamChange(
                language,
                staffStatementSupervisorRemoved(language),
                appUrl,
                consultantChatUrl,
                sessionId,
                tenantId);
          });
    }
  }

  /**
   * FE#1876: tells the counsellor of the existing conversation that the asker started a second
   * accepted conversation on the same topic. Reuses the team-change card and the NEW_MESSAGE route,
   * and honours the counsellor's chat-message mail preference. The statement names neither the
   * topic nor the new centre.
   */
  @Async
  public void notifyTopicDuplicateStarted(
      Consultant counsellor, Long existingSessionId, TenantData tenantData) {
    if (loadEmailableSession(existingSessionId) == null
        || !hasValidConsultantEmail(counsellor)
        || !wantsChatMessageMails(counsellor)) {
      return;
    }
    Long tenantId = tenantData != null ? tenantData.getTenantId() : counsellor.getTenantId();
    var route = resolveRoute(tenantId, TenantSystemEmailDelivery.Purpose.NEW_MESSAGE);
    if (route == null) {
      return;
    }
    try {
      String appUrl = resolveAppFrontendUrlSafely(tenantData, tenantId);
      String chatUrl = buildSessionUrl(appUrl, existingSessionId, true);
      renderAndSendTeamChange(
          tenantId,
          route,
          TenantSystemEmailDelivery.Purpose.NEW_MESSAGE,
          counsellor.getEmail(),
          "counsellor",
          () -> {
            LanguageCode language = languageCodeOf(counsellor);
            return renderTeamChange(
                language,
                staffStatementTopicDuplicateStarted(language),
                appUrl,
                chatUrl,
                existingSessionId,
                tenantId);
          });
    } catch (RuntimeException failure) {
      log.warn(
          "Skipping topic duplicate mail for session {} ({})",
          existingSessionId,
          failure.getClass().getSimpleName());
    }
  }

  /**
   * ORISO-Frontend#2974: tells a counsellor that the circle or team chat of a colleague whose
   * account was deleted is theirs now. The mail names neither the chat nor the colleague. The admin
   * may belong to no centre organisation at all, so route and links come from the counsellor's own.
   */
  @Async
  public void notifyCircleTakenOver(Consultant newOwner, boolean teamChat) {
    if (!hasValidConsultantEmail(newOwner)) {
      return;
    }
    Long tenantId = newOwner.getTenantId();
    var purpose = TenantSystemEmailDelivery.Purpose.FREE_TEXT_NOTICE;
    var route = resolveRoute(tenantId, purpose);
    if (route == null) {
      return;
    }
    renderAndSendTeamChange(
        tenantId,
        route,
        purpose,
        newOwner.getEmail(),
        "counsellor",
        () -> {
          LanguageCode language = languageCodeOf(newOwner);
          String appUrl = ownFrontendUrl(tenantId);
          return renderTeamChange(
              language,
              staffStatementCircleTakenOver(language, teamChat),
              appUrl,
              appUrl,
              null,
              tenantId);
        });
  }

  private String ownFrontendUrl(Long tenantId) {
    return requireFrontendUrl(
        multitenancyEnabled
            ? tenantTemplateSupplier.getTenantBaseUrl(
                tenantPolicies.getRestrictedTenantDataFresh(tenantId))
            : publicFrontendBaseUrl,
        "tenant email URL");
  }

  // The counsellor's new-message mail rule (AdviceSeekerReplyEmailService): never saved = on.
  private boolean wantsChatMessageMails(Consultant counsellor) {
    return counsellor.getDeleteDate() == null
        && !Boolean.FALSE.equals(counsellor.getNotifyNewChatMessageFromAdviceSeeker())
        && (isBlank(counsellor.getNotificationsSettings())
            || (counsellor.isNotificationsEnabled()
                && Boolean.TRUE.equals(
                    de.caritas.cob.userservice.api.helper.EmailNotificationUtils
                        .deserializeNotificationSettingsDTOOrDefaultIfNull(counsellor)
                        .getNewChatMessageNotificationEnabled())));
  }

  @Async
  public void notifyEmailAddressChanged(
      String username,
      String newEmail,
      Long tenantId,
      TenantData tenantData,
      String accessToken,
      LanguageCode languageCode) {
    if (!isNotBlank(newEmail) || !isNotBlank(username) || tenantId == null) {
      return;
    }
    OrisoEmailRenderer.Tone tone = OrisoEmailRenderer.Tone.of(languageCode);
    var route = resolveRoute(tenantId, TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED);
    if (route == null) {
      return;
    }
    String appUrl = resolveAppFrontendUrlSafely(tenantData, tenantId);
    sendEmailSafely(
        tenantId,
        route,
        TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED,
        newEmail,
        renderEmailChanged(username, appUrl, tenantId, tone));
  }

  private Session loadEmailableSession(Long sessionId) {
    if (sessionId == null) return null;
    try {
      return sessions
          .findById(sessionId)
          .filter(session -> !AskerNotificationChannelPolicy.isLiveChat(session))
          .orElse(null);
    } catch (RuntimeException unavailable) {
      log.warn(
          "Team-change email session lookup failed ({})", unavailable.getClass().getSimpleName());
      return null;
    }
  }

  /**
   * Frontend#1979 (PO decision 2026-11-01): the advice seeker's team-change copy follows Admin >
   * Berechtigungen like every other advice-seeker mail.
   */
  private boolean traegerAllowsAdviceSeekerEmail(Long tenantId, Session session) {
    try {
      var tenant = tenantPolicies.getRestrictedTenantDataFresh(tenantId);
      if (tenant == null) {
        log.info("Team-change mail to the advice seeker skipped: e-mail policy unavailable");
        return false;
      }
      return AskerNotificationChannelPolicy.emailAllowed(session, tenant.getSettings());
    } catch (RuntimeException unavailable) {
      log.warn(
          "Team-change mail to the advice seeker skipped: e-mail policy lookup failed ({})",
          unavailable.getClass().getSimpleName());
      return false;
    }
  }

  /** The account may be registered with another Träger than the conversation's (FE#3066). */
  private Long resolveTenantId(
      TenantData tenantData, Session session, User sessionUser, Consultant supervisor) {
    if (tenantData != null) {
      return tenantData.getTenantId();
    }
    if (session.getTenantId() != null) {
      return session.getTenantId();
    }
    if (sessionUser != null && sessionUser.getTenantId() != null) {
      return sessionUser.getTenantId();
    }
    return supervisor != null ? supervisor.getTenantId() : null;
  }

  private User resolveUserWithEmail(User user) {
    if (user == null || hasValidUserEmail(user) || !isNotBlank(user.getUserId())) {
      return user;
    }
    return userService.getUser(user.getUserId()).orElse(user);
  }

  private boolean hasValidUserEmail(User user) {
    return user != null
        && isNotBlank(user.getEmail())
        && (emailDummySuffix == null || !user.getEmail().endsWith(emailDummySuffix));
  }

  private boolean hasValidConsultantEmail(Consultant consultant) {
    return consultant != null
        && isNotBlank(consultant.getEmail())
        && (emailDummySuffix == null || !consultant.getEmail().endsWith(emailDummySuffix));
  }

  private void sendEmailSafely(
      Long tenantId,
      TenantSystemEmailRouteService.Route route,
      TenantSystemEmailDelivery.Purpose purpose,
      String recipientEmail,
      OrisoEmailRenderer.RenderedEmail email) {
    try {
      emailDelivery.send(tenantId, route, purpose, recipientEmail, email);
    } catch (TenantSystemEmailRouteService.ConfigurationException ex) {
      log.error("System notification configuration for tenant {}: {}", tenantId, ex.getMessage());
    } catch (Exception ex) {
      log.error(
          "System notification delivery failed for tenant {}: {}",
          tenantId,
          ex.getClass().getSimpleName());
    }
  }

  private void renderAndSendTeamChange(
      Long tenantId,
      TenantSystemEmailRouteService.Route route,
      TenantSystemEmailDelivery.Purpose purpose,
      String recipientEmail,
      String recipientRole,
      Supplier<OrisoEmailRenderer.RenderedEmail> render) {
    try {
      sendEmailSafely(tenantId, route, purpose, recipientEmail, render.get());
    } catch (Exception ex) {
      log.error(
          "Failed to render team-change notification for {}: {}",
          recipientRole,
          ex.getClass().getSimpleName());
    }
  }

  private TenantSystemEmailRouteService.Route resolveRoute(
      Long tenantId, TenantSystemEmailDelivery.Purpose purpose) {
    if (tenantId == null) {
      return null;
    }
    try {
      // Account-security notices must not be muted by the tenant's notification preference.
      // The always-sent transport still validates explicit OWN settings without a fallback.
      return purpose == TenantSystemEmailDelivery.Purpose.EMAIL_ADDRESS_CHANGED
          ? emailRoutes.resolveTransport(tenantId)
          : emailRoutes.resolve(tenantId).orElse(null);
    } catch (TenantSystemEmailRouteService.ConfigurationException ex) {
      log.error("System notification configuration for tenant {}: {}", tenantId, ex.getMessage());
      return null;
    } catch (RuntimeException ex) {
      log.error(
          "System notification route failed for tenant {}: {}",
          tenantId,
          ex.getClass().getSimpleName());
      return null;
    }
  }

  private String resolveAppFrontendUrlSafely(TenantData tenantData, Long tenantId) {
    try {
      return resolveAppFrontendUrl(tenantData);
    } catch (RuntimeException failure) {
      log.warn(
          "Skipping system notification mail for tenant {}: frontend URL resolution failed ({})",
          tenantId,
          failure.getClass().getSimpleName());
      if (failure instanceof TenantSystemEmailRouteService.ConfigurationException configuration) {
        throw configuration;
      }
      throw new TenantSystemEmailRouteService.ConfigurationException(
          "Tenant email URL resolution failed");
    }
  }

  private String resolveAppFrontendUrl(TenantData tenantData) {
    if (tenantData == null) {
      return requireFrontendUrl(publicFrontendBaseUrl, "system.notification.frontend.base-url");
    }
    try {
      TenantContext.setCurrentTenantData(tenantData);
      List<de.caritas.cob.userservice.mailservice.generated.web.model.TemplateDataDTO> attributes =
          tenantTemplateSupplier.getTemplateAttributes();
      String resolved =
          attributes.stream()
              .filter(entry -> "url".equals(entry.getKey()))
              .map(
                  de.caritas.cob.userservice.mailservice.generated.web.model.TemplateDataDTO
                      ::getValue)
              .filter(value -> isNotBlank(value))
              .findFirst()
              .orElseThrow(
                  () ->
                      new TenantSystemEmailRouteService.ConfigurationException(
                          "Tenant email URL is missing"));
      String url = requireFrontendUrl(resolved, "tenant email URL");
      if (isLocalUrl(url)) {
        throw new TenantSystemEmailRouteService.ConfigurationException(
            "tenant email URL must be public");
      }
      return url;
    } finally {
      TenantContext.clear();
    }
  }

  private String requireFrontendUrl(String url, String setting) {
    if (!isNotBlank(url) || !isAbsoluteHttpUrl(url)) {
      throw new TenantSystemEmailRouteService.ConfigurationException(
          setting + " must be an absolute http(s) URL");
    }
    return url;
  }

  private boolean isAbsoluteHttpUrl(String url) {
    try {
      URI uri = URI.create(url.trim());
      return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
          && uri.getHost() != null
          && uri.getRawUserInfo() == null
          && uri.getRawQuery() == null
          && uri.getRawFragment() == null;
    } catch (IllegalArgumentException ex) {
      return false;
    }
  }

  private boolean isLocalUrl(String url) {
    try {
      URI uri = URI.create(url.trim());
      String host = uri.getHost();
      return host == null
          || "localhost".equalsIgnoreCase(host)
          || "127.0.0.1".equals(host)
          || "::1".equals(host)
          || "[::1]".equals(host);
    } catch (Exception ex) {
      return true;
    }
  }

  /**
   * Renders a team-change mail from the design system.
   *
   * <p>Replaces the hand-written 620px Arial card this class used to build inline. The five
   * parameters it took — headline, body, button text, footer text, theme colour — were the design
   * system's card written a second time, in string concatenation, where nobody could review it.
   */
  // Package-private so the anonymity rule can be asserted rather than assumed.
  //
  // appBaseUrl and ctaUrl are deliberately separate: appBaseUrl is always the plain app root,
  // used to build the settings/privacy/imprint/unsubscribe links, so those never inherit a
  // session-specific path. ctaUrl is where the button goes — the deep link into the session for
  // a counsellor's copy (operational detail is fine there), but the same plain app root for an
  // advice seeker's copy. A null sessionId renders as "—", the same "no reference" marker already
  // used when a change has no session at all.
  OrisoEmailRenderer.RenderedEmail renderTeamChange(
      LanguageCode languageCode,
      String statement,
      String appBaseUrl,
      String ctaUrl,
      Long sessionId,
      Long tenantId) {
    Map<String, String> values =
        new LinkedHashMap<>(emailBrand.valuesForTenant(appBaseUrl, tenantId));
    values.put("teamChangeStatement", statement);
    values.put("caseReference", sessionId == null ? "—" : "#" + sessionId);
    values.put("teamChangedAt", LocalDateTime.now().format(TIMESTAMP));
    values.put("appUrl", ctaUrl);
    return emailRenderer.render("team-aenderung", OrisoEmailRenderer.Tone.of(languageCode), values);
  }

  private OrisoEmailRenderer.RenderedEmail renderEmailChanged(
      String username, String appUrl, Long tenantId, OrisoEmailRenderer.Tone tone) {
    Map<String, String> values = new LinkedHashMap<>(emailBrand.valuesForTenant(appUrl, tenantId));
    values.put(
        "username",
        isBlank(username) ? username : new UsernameTranscoder().decodeUsername(username));
    return emailRenderer.render("email-geaendert", tone, values);
  }

  private String buildSessionUrl(String baseUrl, Long sessionId, boolean consultantView) {
    String safeBase = requireFrontendUrl(baseUrl, "notification frontend URL").trim();
    if (safeBase.endsWith("/")) {
      safeBase = safeBase.substring(0, safeBase.length() - 1);
    }
    String sessionPath = sessionId == null ? "" : String.valueOf(sessionId);
    String path =
        consultantView
            ? "/sessions/consultant/sessionView/session/" + sessionPath
            : "/sessions/user/view/session/" + sessionPath;
    return safeBase + path;
  }

  private LanguageCode languageCodeOf(User user) {
    if (user == null || user.getLanguageCode() == null) {
      throw new IllegalArgumentException("Advice seeker language is missing");
    }
    return user.getLanguageCode();
  }

  private LanguageCode languageCodeOf(Consultant consultant) {
    if (consultant == null || consultant.getLanguageCode() == null) {
      throw new IllegalArgumentException("Counsellor language is missing");
    }
    return consultant.getLanguageCode();
  }

  /** The seeker statement deliberately names nobody and carries no case reference. */
  String askerStatementSupervisorJoined(LanguageCode languageCode) {
    return switch (OrisoEmailRenderer.Tone.of(languageCode)) {
      case DE_FORMAL, DE_INFORMAL ->
          "Eine weitere Fachkraft unterstützt Ihre Beratung ab sofort mit.";
      case EN -> "Another member of staff is now supporting your counselling.";
      case FR -> "Un autre professionnel participe désormais à votre accompagnement.";
      case RU -> "Теперь в вашей консультации участвует ещё один специалист.";
      case TI -> "ካልእ ሰራሕተኛ ካብ ሕጂ ንደሓር ኣብ ምኽርኹም ይሕግዝ ኣሎ።";
      case TR -> "Artık başka bir uzman da danışmanlığınıza destek veriyor.";
    };
  }

  String askerStatementSupervisorLeft(LanguageCode languageCode) {
    return switch (OrisoEmailRenderer.Tone.of(languageCode)) {
      case DE_FORMAL, DE_INFORMAL -> "Eine Fachkraft unterstützt Ihre Beratung nicht mehr mit.";
      case EN -> "A member of staff is no longer supporting your counselling.";
      case FR -> "Un professionnel ne participe plus à votre accompagnement.";
      case RU -> "Один из специалистов больше не участвует в вашей консультации.";
      case TI -> "ሓደ ሰራሕተኛ ኣብ ምኽርኹም ደጊም ኣይሕግዝን እዩ።";
      case TR -> "Bir uzman artık danışmanlığınıza destek vermiyor.";
    };
  }

  String staffStatementSupervisorAdded(LanguageCode languageCode) {
    return switch (OrisoEmailRenderer.Tone.of(languageCode)) {
      case DE_FORMAL, DE_INFORMAL ->
          "Sie wurden als Supervisor-Berater:in zu diesem Vorgang hinzugefügt.";
      case EN -> "You were added as supervisor consultant to this case.";
      case FR -> "Vous avez été ajouté à ce dossier en tant que professionnel superviseur.";
      case RU -> "Вы добавлены к этому делу в качестве консультанта-супервизора.";
      case TI -> "ከም ተቆጻጻሪ ኣማኻሪ ናብዚ ጉዳይ ተወሲኽኩም ኣለኹም።";
      case TR -> "Bu vakaya süpervizör danışman olarak eklendiniz.";
    };
  }

  String staffStatementCircleTakenOver(LanguageCode languageCode, boolean teamChat) {
    return switch (OrisoEmailRenderer.Tone.of(languageCode)) {
      case DE_FORMAL, DE_INFORMAL ->
          teamChat
              ? "Sie leiten ab sofort einen internen Gruppenchat. Das Konto der bisherigen Leitung"
                  + " wurde gelöscht."
              : "Sie leiten ab sofort einen Gesprächskreis mit allen seinen Terminen. Das Konto der"
                  + " bisherigen Leitung wurde gelöscht.";
      case EN ->
          teamChat
              ? "You now lead an internal group chat. The account of the previous lead was deleted."
              : "You now lead a conversation circle with all its dates. The account of the previous"
                  + " lead was deleted.";
      case FR ->
          teamChat
              ? "Vous dirigez désormais une discussion de groupe interne. Le compte de la personne"
                  + " qui la dirigeait a été supprimé."
              : "Vous animez désormais un cercle de discussion avec toutes ses dates. Le compte de"
                  + " la personne qui l'animait a été supprimé.";
      case RU ->
          teamChat
              ? "Теперь вы ведёте внутренний групповой чат. Учётная запись прежнего ведущего удалена."
              : "Теперь вы ведёте круг общения со всеми его встречами. Учётная запись прежнего"
                  + " ведущего удалена.";
      case TI ->
          teamChat
              ? "ካብ ሕጂ ንደሓር ውሽጣዊ ቻት ጉጅለ ትመርሑ ኣለኹም። ኣካውንት ናይቲ ዝነበረ መራሒ ተደምሲሱ።"
              : "ካብ ሕጂ ንደሓር ክቢ ዝርርብ ምስ ኩሉ ቆጸራታቱ ትመርሑ ኣለኹም። ኣካውንት ናይቲ ዝነበረ መራሒ ተደምሲሱ።";
      case TR ->
          teamChat
              ? "Artık bir dahili grup sohbetini siz yönetiyorsunuz. Önceki yöneticinin hesabı"
                  + " silindi."
              : "Artık tüm tarihleriyle birlikte bir sohbet çemberini siz yönetiyorsunuz. Önceki"
                  + " yöneticinin hesabı silindi.";
    };
  }

  String staffStatementTopicDuplicateStarted(LanguageCode languageCode) {
    return switch (OrisoEmailRenderer.Tone.of(languageCode)) {
      case DE_FORMAL, DE_INFORMAL ->
          "Zum Thema dieses Vorgangs wurde eine weitere Beratung begonnen. Bitte klären Sie"
              + " gemeinsam, welche Beratung weitergeführt wird.";
      case EN ->
          "Another counselling on the topic of this case has started. Please agree together"
              + " which one continues.";
      case FR ->
          "Un autre accompagnement sur le thème de ce dossier a commencé. Veuillez convenir"
              + " ensemble lequel se poursuit.";
      case RU ->
          "По теме этого дела началась ещё одна консультация. Пожалуйста, договоритесь,"
              + " какая из них будет продолжена.";
      case TI -> "ብዛዕባ ኣርእስቲ እዚ ጉዳይ ካልእ ምኽሪ ተጀሚሩ ኣሎ። በጃኹም የናይ መን ከም ዝቕጽል ብሓባር ተሰማምዑ።";
      case TR ->
          "Bu vakanın konusunda başka bir danışmanlık başladı. Lütfen hangisinin devam edeceğini"
              + " birlikte kararlaştırın.";
    };
  }

  String staffStatementSupervisorRemoved(LanguageCode languageCode) {
    return switch (OrisoEmailRenderer.Tone.of(languageCode)) {
      case DE_FORMAL, DE_INFORMAL ->
          "Sie wurden als Supervisor-Berater:in aus diesem Vorgang entfernt.";
      case EN -> "You were removed as supervisor consultant from this case.";
      case FR -> "Vous avez été retiré de ce dossier en tant que professionnel superviseur.";
      case RU -> "Вы удалены из этого дела в качестве консультанта-супервизора.";
      case TI -> "ከም ተቆጻጻሪ ኣማኻሪ ካብዚ ጉዳይ ተኣሊኹም ኣለኹም።";
      case TR -> "Bu vakadan süpervizör danışman olarak çıkarıldınız.";
    };
  }
}
