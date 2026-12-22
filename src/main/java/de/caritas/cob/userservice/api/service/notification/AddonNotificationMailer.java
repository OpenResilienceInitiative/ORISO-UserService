package de.caritas.cob.userservice.api.service.notification;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsDTOOrDefaultIfNull;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.donotdisturb.DoNotDisturbService;
import de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier;
import de.caritas.cob.userservice.api.service.emailsupplier.TenantTemplateSupplier;
import de.caritas.cob.userservice.api.service.helper.MailService;
import de.caritas.cob.userservice.api.service.notification.AddonNotificationService.RecipientKind;
import de.caritas.cob.userservice.mailservice.generated.web.model.Dialect;
import de.caritas.cob.userservice.mailservice.generated.web.model.LanguageCode;
import de.caritas.cob.userservice.mailservice.generated.web.model.MailDTO;
import de.caritas.cob.userservice.mailservice.generated.web.model.MailsDTO;
import de.caritas.cob.userservice.mailservice.generated.web.model.TemplateDataDTO;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * E-mail for an important add-on notification. Uses the recipient's "new message" switch (ADR-024:
 * {@code newChatMessageNotificationEnabled} for advice seekers, the counsellor's new-message toggle
 * and settings for counsellors).
 *
 * <p>Without mail content of its own the add-on's notification is announced by the neutral
 * catalogue mail {@code mitteilung}, and no add-on text enters it. With content ({@link
 * AddonMailContent}, checked by {@link AddonNotificationService}) the mail {@code addon-nachricht}
 * carries the add-on's subject, text and button label in the recipient's language, with {@code
 * {{username}}} filled from the recipient's current name. Both go through the same gates.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AddonNotificationMailer {

  private static final Set<LanguageCode> INSTALLED_LANGUAGES =
      Set.of(
          LanguageCode.DE,
          LanguageCode.EN,
          LanguageCode.FR,
          LanguageCode.RU,
          LanguageCode.TI,
          LanguageCode.TR);

  private final UserRepository userRepository;
  private final ConsultantRepository consultantRepository;
  private final NotificationAccountEligibility accountEligibility;
  private final DoNotDisturbService doNotDisturb;
  private final TenantService tenants;
  private final TenantTemplateSupplier tenantTemplates;
  private final MailService mailService;
  private final UsernameTranscoder usernameTranscoder = new UsernameTranscoder();

  @Value("${identity.email-dummy-suffix:}")
  private String emailDummySuffix;

  @Value("${multitenancy.enabled}")
  private boolean multitenancyEnabled;

  @Value("${app.base.url}")
  private String applicationBaseUrl;

  /**
   * @param content the add-on's own mail, or {@code null} for the neutral {@code mitteilung}
   */
  @Async
  public void sendIfWanted(
      RecipientKind kind, String recipientUserId, Long tenantId, AddonMailContent content) {
    try {
      mailFor(kind, recipientUserId, tenantId, content)
          .ifPresent(
              mail -> mailService.sendEmailNotification(new MailsDTO().mails(List.of(mail))));
    } catch (RuntimeException failure) {
      log.error("Add-on notification mail failed for tenant {}", tenantId, failure);
    }
  }

  private record Recipient(
      String email,
      String username,
      com.neovisionaries.i18n.LanguageCode language,
      Dialect dialect,
      boolean adviceSeeker) {}

  Optional<MailDTO> mailFor(
      RecipientKind kind, String recipientUserId, Long tenantId, AddonMailContent content) {
    var recipient =
        kind == RecipientKind.ASKER
            ? userRepository
                .findByUserIdAndDeleteDateIsNull(recipientUserId)
                .filter(this::wantsMail)
                .map(
                    user ->
                        new Recipient(
                            user.getEmail(),
                            user.getUsername(),
                            user.getLanguageCode(),
                            user.getDialect(),
                            true))
            : consultantRepository
                .findByIdAndDeleteDateIsNull(recipientUserId)
                .filter(this::wantsMail)
                .map(
                    consultant ->
                        new Recipient(
                            consultant.getEmail(),
                            consultant.getUsername(),
                            consultant.getLanguageCode(),
                            consultant.getDialect(),
                            false));
    return recipient.flatMap(wanted -> mail(wanted, tenantId, content));
  }

  private boolean wantsMail(User user) {
    return user.isNotificationsEnabled()
        && !Boolean.FALSE.equals(
            deserializeNotificationSettingsDTOOrDefaultIfNull(user)
                .getNewChatMessageNotificationEnabled())
        && hasUsableAddress(user.getEmail())
        && accountEligibility.allows(user.getUserId());
  }

  private boolean wantsMail(Consultant consultant) {
    return !Boolean.FALSE.equals(consultant.getNotifyNewChatMessageFromAdviceSeeker())
        && (isBlank(consultant.getNotificationsSettings())
            || (consultant.isNotificationsEnabled()
                && Boolean.TRUE.equals(
                    deserializeNotificationSettingsDTOOrDefaultIfNull(consultant)
                        .getNewChatMessageNotificationEnabled())))
        && !doNotDisturb.isInDoNotDisturb(consultant.getId())
        && hasUsableAddress(consultant.getEmail())
        && accountEligibility.allows(consultant);
  }

  private Optional<MailDTO> mail(Recipient recipient, Long tenantId, AddonMailContent content) {
    var tenant = tenants.getRestrictedTenantDataFresh(tenantId);
    if (tenant == null || !tenantId.equals(tenant.getId())) {
      throw new IllegalStateException("Add-on notification tenant is unavailable");
    }
    if (recipient.adviceSeeker()
        && !AskerNotificationChannelPolicy.emailAllowed(
            ConversationType.AGENCY_COUNSELLING, tenant.getSettings())) {
      return Optional.empty();
    }
    var baseUrl =
        multitenancyEnabled ? tenantTemplates.getTenantBaseUrl(tenant) : applicationBaseUrl;
    var language = installedLanguage(recipient.language());
    var data = new ArrayList<TemplateDataDTO>();
    data.add(new TemplateDataDTO().key("tenantId").value(tenantId.toString()));
    data.add(new TemplateDataDTO().key("recipientTenantId").value(tenantId.toString()));
    data.add(new TemplateDataDTO().key("url").value(baseUrl));
    data.add(
        new TemplateDataDTO()
            .key("recipientRole")
            .value(recipient.adviceSeeker() ? "asker" : "consultant"));
    if (content != null) {
      var localized = content.localized(language.getValue(), displayName(recipient.username()));
      data.add(new TemplateDataDTO().key("subject").value(localized.subject()));
      data.add(new TemplateDataDTO().key("text").value(localized.text()));
      data.add(new TemplateDataDTO().key("actionLabel").value(localized.button()));
      data.add(
          new TemplateDataDTO()
              .key(localized.path().startsWith("/") ? "actionPath" : "actionUrl")
              .value(localized.path()));
    }
    return Optional.of(
        new MailDTO()
            .template(
                content == null
                    ? EmailSupplier.TEMPLATE_ADDON_NOTIFICATION
                    : EmailSupplier.TEMPLATE_ADDON_MESSAGE)
            .email(recipient.email())
            .language(language)
            .dialect(recipient.dialect() == null ? Dialect.FORMAL : recipient.dialect())
            .templateData(data));
  }

  /** The name the recipient sees in the app; stored names of advice seekers are encoded. */
  private String displayName(String username) {
    return isBlank(username) ? "" : usernameTranscoder.decodeUsername(username);
  }

  private static LanguageCode installedLanguage(com.neovisionaries.i18n.LanguageCode code) {
    if (code == null) {
      return LanguageCode.DE;
    }
    try {
      var language = LanguageCode.fromValue(code.toString());
      return INSTALLED_LANGUAGES.contains(language) ? language : LanguageCode.DE;
    } catch (IllegalArgumentException notInstalled) {
      return LanguageCode.DE;
    }
  }

  private boolean hasUsableAddress(String address) {
    return !isBlank(address) && (isBlank(emailDummySuffix) || !address.endsWith(emailDummySuffix));
  }
}
