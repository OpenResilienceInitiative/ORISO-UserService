package de.caritas.cob.userservice.api.admin.service.consultant.update;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;

import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.adapters.web.dto.TopicPermissionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO;
import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.TopicPermission;
import de.caritas.cob.userservice.api.port.out.AccountInviteRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteProvisioningStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTopicPermissionService;
import de.caritas.cob.userservice.api.service.accountinvite.EmailVerificationStatus;
import de.caritas.cob.userservice.api.service.accountinvite.TwoFactorGateStatus;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
public class ConsultantUpdateServiceIT extends ConsultantUpdateServiceBase {

  protected String VALID_CONSULTANT_ID = "5674839f-d0a3-47e2-8f9c-bb49fc2ddbbe";

  @Test
  public void updateConsultant_Should_returnUpdatedPersistedConsultant_When_inputDataIsValid() {
    super.updateConsultant_Should_returnUpdatedPersistedConsultant_When_inputDataIsValid();
  }

  @Test
  public void updateConsultant_Should_persistPersonalInfo_With_nullUntouchedAndBlankClearing() {
    super.updateConsultant_Should_persistPersonalInfo_With_nullUntouchedAndBlankClearing();
  }

  @Test
  public void updateConsultant_Should_persistBothDisplayNames_With_nullUntouchedAndBlankClearing() {
    super.updateConsultant_Should_persistBothDisplayNames_With_nullUntouchedAndBlankClearing();
  }

  @Test
  public void updateConsultant_Should_persistAvatar_With_nullUntouchedAndBlankIdClearing() {
    super.updateConsultant_Should_persistAvatar_With_nullUntouchedAndBlankIdClearing();
  }

  @Test
  public void updateConsultant_Should_dropMotifId_When_kindIsNotIcon() {
    super.updateConsultant_Should_dropMotifId_When_kindIsNotIcon();
  }

  @Test
  public void updateConsultant_Should_keepLanguages_When_sameLanguagesAreSavedTwice() {
    // The profile sends the stored languages with every public-link-name save. The slug check
    // queries the consultant table, which flushes; the second save used to fail there because the
    // managed Language row had been swapped for a new object with the same id.
    var update = new UpdateAdminConsultantDTO();
    update.setAbsent(false);
    update.setFirstname("first");
    update.setLastname("last");
    update.setEmail("languages-twice@address.de");
    update.formalLanguage(true);
    update.setLanguages(List.of("de", "en"));
    update.setPublicSlug("languages-twice-a");

    consultantUpdateService.updateConsultant(VALID_CONSULTANT_ID, update, false);
    update.setLanguages(List.of("de"));
    update.setPublicSlug("languages-twice-b");
    var afterSecond = consultantUpdateService.updateConsultant(VALID_CONSULTANT_ID, update, false);
    update.setPublicSlug("languages-twice-c");
    var afterThird = consultantUpdateService.updateConsultant(VALID_CONSULTANT_ID, update, false);

    assertThat(
        afterSecond.getLanguages().stream().map(l -> l.getLanguageCode().name()).toList(),
        contains("de"));
    assertThat(
        afterThird.getLanguages().stream().map(l -> l.getLanguageCode().name()).toList(),
        contains("de"));
  }

  @Test
  public void updateConsultant_Should_throwCustomResponseException_When_absenceIsInvalid() {
    super.updateConsultant_Should_throwCustomResponseException_When_absenceIsInvalid();
  }

  @Test
  public void updateConsultant_Should_throwCustomResponseException_When_newEmailIsInvalid() {
    super.updateConsultant_Should_throwCustomResponseException_When_newEmailIsInvalid();
  }

  // --- topic permission ---------------------------------------------------------------------

  @Autowired private AccountInviteRepository accountInviteRepository;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private AccountInviteTopicPermissionService topicPermissionService;

  private static final String CREATED_INVITE_RECIPIENT = "topic-permission-sync@example.org";

  private TopicPermission originalTopicPermission;
  private String originalFirstName;
  private String originalLastName;
  private String originalEmail;
  private boolean originalAbsent;
  private String originalAbsenceMessage;
  private boolean originalLanguageFormal;

  // No transaction rolls back here, and the seeded consultant is shared with other classes.
  @BeforeEach
  void rememberSeededConsultant() {
    var consultant = consultantRepository.findById(VALID_CONSULTANT_ID).orElseThrow();
    originalTopicPermission = consultant.getTopicPermission();
    originalFirstName = consultant.getFirstName();
    originalLastName = consultant.getLastName();
    originalEmail = consultant.getEmail();
    // minimalUpdate() also writes these three.
    originalAbsent = consultant.isAbsent();
    originalAbsenceMessage = consultant.getAbsenceMessage();
    originalLanguageFormal = consultant.isLanguageFormal();
  }

  @AfterEach
  void restoreSeededConsultant() {
    accountInviteRepository.findAll().stream()
        .filter(invite -> CREATED_INVITE_RECIPIENT.equals(invite.getRecipientEmail()))
        .forEach(accountInviteRepository::delete);
    var consultant = consultantRepository.findById(VALID_CONSULTANT_ID).orElseThrow();
    consultant.setTopicPermission(originalTopicPermission);
    consultant.setFirstName(originalFirstName);
    consultant.setLastName(originalLastName);
    consultant.setEmail(originalEmail);
    consultant.setAbsent(originalAbsent);
    consultant.setAbsenceMessage(originalAbsenceMessage);
    consultant.setLanguageFormal(originalLanguageFormal);
    consultantRepository.save(consultant);
  }

  @Test
  void updateConsultant_Should_setTheTopicPermission_And_keepItWhenTheRequestOmitsIt() {
    var withPermission = minimalUpdate();
    withPermission.setTopicPermission(TopicPermissionDTO.SELECT_EXISTING);

    assertThat(
        consultantUpdateService
            .updateConsultant(VALID_CONSULTANT_ID, withPermission)
            .getTopicPermission(),
        is(TopicPermission.SELECT_EXISTING));

    assertThat(
        consultantUpdateService
            .updateConsultant(VALID_CONSULTANT_ID, minimalUpdate())
            .getTopicPermission(),
        is(TopicPermission.SELECT_EXISTING));
  }

  @Test
  void inviteTable_Should_showTheCounsellorsOwnPermission_AfterAnUpdate() {
    var invite =
        accountInviteRepository.save(
            AccountInvite.builder()
                .targetRole(AccountInviteTargetRole.COUNSELLOR)
                .tenantId(1L)
                .recipientEmail(CREATED_INVITE_RECIPIENT)
                .status(AccountInviteStatus.ACCEPTED)
                .provisioningStatus(AccountInviteProvisioningStatus.COMPLETED)
                .emailVerificationStatus(EmailVerificationStatus.VERIFIED)
                .twoFactorStatus(TwoFactorGateStatus.ACTIVE)
                .provisionedUserId(VALID_CONSULTANT_ID)
                .topicPermission(TopicPermission.CREATE)
                .createDate(LocalDateTime.now())
                .build());
    var update = minimalUpdate();
    update.setTopicPermission(TopicPermissionDTO.NONE);

    consultantUpdateService.updateConsultant(VALID_CONSULTANT_ID, update);

    assertThat(
        topicPermissionService.currentPermissions(List.of(invite)).get(invite.getId()),
        is(TopicPermission.NONE));
  }

  private static UpdateAdminConsultantDTO minimalUpdate() {
    var update = new UpdateAdminConsultantDTO();
    update.setAbsent(false);
    update.setFirstname("first");
    update.setLastname("last");
    update.setEmail("topicpermission@address.de");
    update.formalLanguage(true);
    return update;
  }

  protected String getValidConsultantId() {
    return VALID_CONSULTANT_ID;
  }
}
