package de.caritas.cob.userservice.api.service.accountinvite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.InviteEmailDelivery;
import de.caritas.cob.userservice.api.model.InviteEmailTemplate;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.port.out.InviteEmailTemplateRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * T-W5 (Dev flow test, 30 Nov): a Träger admin invited with an English e-mail got the one-time code
 * e-mails in German. Keycloak writes those mails in the account's {@code locale}; the invite's
 * language is the language of the template its last delivered invitation used.
 */
@ExtendWith(MockitoExtension.class)
class InviteLanguageTest {

  private static final long INVITE_ID = 7L;

  @Mock private InviteEmailDeliveryRepository deliveryRepository;
  @Mock private InviteEmailTemplateRepository templateRepository;

  private InviteLanguage inviteLanguage;
  private final AccountInvite invite = AccountInvite.builder().id(INVITE_ID).build();

  @BeforeEach
  void setUp() {
    inviteLanguage = new InviteLanguage(deliveryRepository, templateRepository);
  }

  @Test
  void takesTheLanguageOfTheTemplateTheNewestSentInvitationUsed() {
    givenDeliveries(
        delivery(11L, 30L, InviteEmailDeliveryStatus.SENT, 2),
        delivery(10L, 31L, InviteEmailDeliveryStatus.SENT, 1));
    givenTemplate(30L, "en");

    assertThat(inviteLanguage.of(invite)).contains("en");
  }

  @Test
  void ignoresAFailedNewerDelivery() {
    givenDeliveries(
        delivery(11L, 30L, InviteEmailDeliveryStatus.FAILED, 2),
        delivery(10L, 31L, InviteEmailDeliveryStatus.SENT, 1));
    givenTemplate(31L, "en");

    assertThat(inviteLanguage.of(invite)).contains("en");
  }

  @ParameterizedTest
  @CsvSource({
    "en-GB,en",
    "DE,de",
    "de@informal,de",
    "de-du,de",
    "tr,tr",
    "ti,ti",
    "fr,fr",
    "ru,ru"
  })
  void reducesTheTemplateLanguageToALanguageTheCodeMailSpeaks(String template, String expected) {
    givenDeliveries(delivery(10L, 30L, InviteEmailDeliveryStatus.SENT, 1));
    givenTemplate(30L, template);

    assertThat(inviteLanguage.of(invite)).contains(expected);
  }

  @Test
  void hasNoLanguageForAnUnsupportedTemplateLanguage() {
    givenDeliveries(delivery(10L, 30L, InviteEmailDeliveryStatus.SENT, 1));
    givenTemplate(30L, "xx");

    assertThat(inviteLanguage.of(invite)).isEmpty();
  }

  @Test
  void hasNoLanguageWithoutASentInvitationOrWithADeletedTemplate() {
    givenDeliveries();
    assertThat(inviteLanguage.of(invite)).isEmpty();

    givenDeliveries(delivery(10L, 30L, InviteEmailDeliveryStatus.SENT, 1));
    when(templateRepository.findById(30L)).thenReturn(Optional.empty());
    assertThat(inviteLanguage.of(invite)).isEmpty();

    givenDeliveries(delivery(10L, null, InviteEmailDeliveryStatus.SENT, 1));
    assertThat(inviteLanguage.of(invite)).isEmpty();
  }

  @Test
  void hasNoLanguageForAnInviteWithoutId() {
    assertThat(inviteLanguage.of(AccountInvite.builder().build())).isEmpty();
    assertThat(inviteLanguage.of(null)).isEmpty();
  }

  private void givenDeliveries(InviteEmailDelivery... deliveries) {
    when(deliveryRepository.findByAccountInviteIdOrderByCreateDateDesc(INVITE_ID))
        .thenReturn(List.of(deliveries));
  }

  private void givenTemplate(long id, String language) {
    when(templateRepository.findById(id))
        .thenReturn(Optional.of(InviteEmailTemplate.builder().id(id).language(language).build()));
  }

  private static InviteEmailDelivery delivery(
      Long id, Long templateId, InviteEmailDeliveryStatus status, int minutesAgoInverse) {
    return InviteEmailDelivery.builder()
        .id(id)
        .accountInviteId(INVITE_ID)
        .templateId(templateId)
        .status(status)
        .createDate(LocalDateTime.of(2026, 11, 30, 10, minutesAgoInverse))
        .build();
  }
}
