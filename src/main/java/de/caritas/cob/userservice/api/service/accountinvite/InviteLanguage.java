package de.caritas.cob.userservice.api.service.accountinvite;

import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.InviteEmailDelivery;
import de.caritas.cob.userservice.api.model.InviteEmailTemplate;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.port.out.InviteEmailTemplateRepository;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The language an invitee was addressed in: the language of the template that the newest delivered
 * invitation e-mail used.
 *
 * <p>Keycloak writes the one-time-code e-mails in the account's {@code locale} attribute. Accounts
 * created from an invite get {@code de} by default, so an invitee addressed in English received the
 * codes in German (T-W5). The result is reduced to a language the Keycloak e-mail theme speaks.
 */
@Component
@RequiredArgsConstructor
public class InviteLanguage {

  /** The languages of the {@code oriso} Keycloak e-mail theme. */
  static final Set<String> CODE_MAIL_LANGUAGES = Set.of("de", "en", "fr", "ru", "ti", "tr");

  private final @NonNull InviteEmailDeliveryRepository deliveryRepository;
  private final @NonNull InviteEmailTemplateRepository templateRepository;

  /**
   * Reads in its own transaction: the caller runs inside the registration transaction and treats
   * this as best effort, so a failed read must not mark that transaction rollback-only (which would
   * fail its commit after the new identity account already exists).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public Optional<String> of(AccountInvite invite) {
    if (invite == null || invite.getId() == null) {
      return Optional.empty();
    }
    return deliveryRepository.findByAccountInviteIdOrderByCreateDateDesc(invite.getId()).stream()
        .filter(delivery -> delivery.getStatus() == InviteEmailDeliveryStatus.SENT)
        .findFirst()
        .map(InviteEmailDelivery::getTemplateId)
        .flatMap(templateRepository::findById)
        .map(InviteEmailTemplate::getLanguage)
        .map(InviteLanguage::primaryLanguage)
        .filter(CODE_MAIL_LANGUAGES::contains);
  }

  private static String primaryLanguage(String language) {
    return Objects.requireNonNull(language).trim().split("[,;@_-]", 2)[0].toLowerCase(Locale.ROOT);
  }
}
