package de.caritas.cob.userservice.api.workflow.inviteretention.service;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.InviteEmailDelivery;
import de.caritas.cob.userservice.api.port.out.AccountInviteRepository;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteProvisioningStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole;
import de.caritas.cob.userservice.api.service.accountinvite.EmailVerificationStatus;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailDeliveryStatus;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailTemplateKind;
import de.caritas.cob.userservice.api.service.accountinvite.TwoFactorGateStatus;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stored invite mails lose their text after the body period and disappear entirely after the row
 * period; a deleted account takes its invite mails with it (UserService#1026).
 */
@DataJpaTest
@TestPropertySource(
    properties = {
      "spring.profiles.active=testing",
      "multitenancy.enabled=false",
      "account-invite.mail-retention.body-days=30",
      "account-invite.mail-retention.row-days=365",
      "account-invite.retention.batch-size=50"
    })
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(InviteMailRetentionService.class)
class InviteMailRetentionServiceIT {

  @Autowired private InviteMailRetentionService retention;
  @Autowired private AccountInviteRepository invites;
  @Autowired private InviteEmailDeliveryRepository deliveries;

  @AfterEach
  void cleanUp() {
    ReflectionTestUtils.setField(retention, "bodyRetentionDays", 30L);
    ReflectionTestUtils.setField(retention, "rowRetentionDays", 365L);
    deliveries.deleteAll();
    invites.deleteAll();
  }

  @Test
  void mailTextOlderThanTheBodyPeriod_Should_BeBlanked_KeepingStatusAndFailureMetadata() {
    AccountInvite open = invite(AccountInviteStatus.EMAIL_SENT);
    InviteEmailDelivery sent = delivery(open, InviteEmailDeliveryStatus.SENT, daysAgo(31));
    InviteEmailDelivery failed = delivery(open, InviteEmailDeliveryStatus.FAILED, daysAgo(40));

    var result = retention.purge();

    assertThat(result.blanked()).isEqualTo(2);
    InviteEmailDelivery storedSent = deliveries.findById(sent.getId()).orElseThrow();
    assertThat(storedSent.getBodySnapshot()).isNull();
    assertThat(storedSent.getSubjectSnapshot()).isNull();
    assertThat(storedSent.getStatus()).isEqualTo(InviteEmailDeliveryStatus.SENT);
    assertThat(storedSent.getSentAt()).isNotNull();
    assertThat(storedSent.getTemplateId()).isEqualTo(4L);
    assertThat(storedSent.getRecipientSnapshot()).isEqualTo(open.getRecipientEmail());
    InviteEmailDelivery storedFailed = deliveries.findById(failed.getId()).orElseThrow();
    assertThat(storedFailed.getBodySnapshot()).isNull();
    assertThat(storedFailed.getStatus()).isEqualTo(InviteEmailDeliveryStatus.FAILED);
    assertThat(storedFailed.getFailureReason()).isEqualTo("smtp refused");
  }

  /**
   * A row that still holds only its subject or only its body is emptied too; a row that is already
   * empty is not counted again.
   */
  @Test
  void mailTextWithOnlyOneSnapshotLeft_Should_BeBlanked_AndAnEmptiedRowNotCountedAgain() {
    AccountInvite open = invite(AccountInviteStatus.EMAIL_SENT);
    InviteEmailDelivery subjectOnly =
        delivery(open, InviteEmailDeliveryStatus.SENT, daysAgo(40), "Invitation for Ada", null);
    InviteEmailDelivery bodyOnly =
        delivery(open, InviteEmailDeliveryStatus.SENT, daysAgo(40), null, "Hello Ada, welcome");
    InviteEmailDelivery alreadyEmptied =
        delivery(open, InviteEmailDeliveryStatus.SENT, daysAgo(40), null, null);

    var result = retention.purge();

    assertThat(result.blanked()).isEqualTo(2);
    InviteEmailDelivery storedSubjectOnly = deliveries.findById(subjectOnly.getId()).orElseThrow();
    assertThat(storedSubjectOnly.getSubjectSnapshot()).isNull();
    assertThat(storedSubjectOnly.getBodySnapshot()).isNull();
    InviteEmailDelivery storedBodyOnly = deliveries.findById(bodyOnly.getId()).orElseThrow();
    assertThat(storedBodyOnly.getSubjectSnapshot()).isNull();
    assertThat(storedBodyOnly.getBodySnapshot()).isNull();
    assertThat(deliveries.findById(alreadyEmptied.getId())).isPresent();
  }

  @Test
  void mailTextWithinTheBodyPeriod_Should_BeKept() {
    InviteEmailDelivery recent =
        delivery(
            invite(AccountInviteStatus.EMAIL_SENT), InviteEmailDeliveryStatus.SENT, daysAgo(29));

    var result = retention.purge();

    assertThat(result.blanked()).isZero();
    InviteEmailDelivery stored = deliveries.findById(recent.getId()).orElseThrow();
    assertThat(stored.getBodySnapshot()).isEqualTo("Hello Ada, welcome");
    assertThat(stored.getSubjectSnapshot()).isEqualTo("Invitation for Ada Lovelace");
  }

  @Test
  void rowsOlderThanTheRowPeriod_Should_BeDeleted_When_TheInviteCanNoLongerBeUsed() {
    AccountInvite accepted = invite(AccountInviteStatus.ACCEPTED);
    AccountInvite revoked = invite(AccountInviteStatus.REVOKED);
    delivery(accepted, InviteEmailDeliveryStatus.SENT, daysAgo(366));
    delivery(revoked, InviteEmailDeliveryStatus.SENT, daysAgo(400));
    InviteEmailDelivery younger = delivery(accepted, InviteEmailDeliveryStatus.SENT, daysAgo(300));

    var result = retention.purge();

    assertThat(result.deleted()).isEqualTo(2);
    assertThat(deliveries.findAll())
        .extracting(InviteEmailDelivery::getId)
        .containsExactly(younger.getId());
  }

  /** An open invite's newest SENT row still decides the mail language when it is accepted. */
  @Test
  void rowsOfOpenInvites_Should_BeKeptPastTheRowPeriod_WithTheirTextBlanked() {
    InviteEmailDelivery sent =
        delivery(
            invite(AccountInviteStatus.EMAIL_SENT), InviteEmailDeliveryStatus.SENT, daysAgo(500));
    InviteEmailDelivery draft =
        delivery(invite(AccountInviteStatus.DRAFT), InviteEmailDeliveryStatus.FAILED, daysAgo(500));
    InviteEmailDelivery waiting =
        delivery(
            invite(AccountInviteStatus.WAITING_FOR_UNIT),
            InviteEmailDeliveryStatus.FAILED,
            daysAgo(500));

    var result = retention.purge();

    assertThat(result.deleted()).isZero();
    assertThat(deliveries.count()).isEqualTo(3);
    assertThat(deliveries.findById(sent.getId()).orElseThrow().getBodySnapshot()).isNull();
    assertThat(deliveries.findById(draft.getId()).orElseThrow().getBodySnapshot()).isNull();
    assertThat(deliveries.findById(waiting.getId()).orElseThrow().getBodySnapshot()).isNull();
  }

  /**
   * Of an open invite only the newest row (shown on the board) and the newest sent row (mail
   * language) are needed; older rows go after the row period like any other.
   */
  @Test
  void olderRowsOfAnOpenInvite_Should_BeDeleted_KeepingItsNewestAndNewestSentRow() {
    AccountInvite draft = invite(AccountInviteStatus.DRAFT);
    InviteEmailDelivery oldestSent = delivery(draft, InviteEmailDeliveryStatus.SENT, daysAgo(500));
    InviteEmailDelivery newestSent = delivery(draft, InviteEmailDeliveryStatus.SENT, daysAgo(450));
    InviteEmailDelivery olderFailure =
        delivery(draft, InviteEmailDeliveryStatus.FAILED, daysAgo(440));
    InviteEmailDelivery newest = delivery(draft, InviteEmailDeliveryStatus.FAILED, daysAgo(400));

    var result = retention.purge();

    assertThat(result.deleted()).isEqualTo(2);
    assertThat(deliveries.findAll())
        .extracting(InviteEmailDelivery::getId)
        .containsExactlyInAnyOrder(newestSent.getId(), newest.getId())
        .doesNotContain(oldestSent.getId(), olderFailure.getId());
  }

  @Test
  void bothStages_Should_BeSwitchedOff_ByANonPositivePeriod() {
    AccountInvite accepted = invite(AccountInviteStatus.ACCEPTED);
    InviteEmailDelivery old = delivery(accepted, InviteEmailDeliveryStatus.SENT, daysAgo(500));
    ReflectionTestUtils.setField(retention, "bodyRetentionDays", 0L);
    ReflectionTestUtils.setField(retention, "rowRetentionDays", 0L);

    var result = retention.purge();

    assertThat(result.blanked()).isZero();
    assertThat(result.deleted()).isZero();
    assertThat(deliveries.findById(old.getId()).orElseThrow().getBodySnapshot())
        .isEqualTo("Hello Ada, welcome");
  }

  @Test
  void theBodyStage_Should_RunAlone_When_OnlyTheRowStageIsOff() {
    InviteEmailDelivery old =
        delivery(
            invite(AccountInviteStatus.ACCEPTED), InviteEmailDeliveryStatus.SENT, daysAgo(500));
    ReflectionTestUtils.setField(retention, "rowRetentionDays", -1L);

    var result = retention.purge();

    assertThat(result.deleted()).isZero();
    assertThat(result.blanked()).isEqualTo(1);
    assertThat(deliveries.findById(old.getId()).orElseThrow().getBodySnapshot()).isNull();
  }

  @Test
  void theRowStage_Should_RunAlone_When_OnlyTheBodyStageIsOff() {
    InviteEmailDelivery old =
        delivery(
            invite(AccountInviteStatus.ACCEPTED), InviteEmailDeliveryStatus.SENT, daysAgo(500));
    InviteEmailDelivery younger =
        delivery(invite(AccountInviteStatus.ACCEPTED), InviteEmailDeliveryStatus.SENT, daysAgo(40));
    ReflectionTestUtils.setField(retention, "bodyRetentionDays", 0L);

    var result = retention.purge();

    assertThat(result.deleted()).isEqualTo(1);
    assertThat(result.blanked()).isZero();
    assertThat(deliveries.findById(old.getId())).isEmpty();
    assertThat(deliveries.findById(younger.getId()).orElseThrow().getBodySnapshot())
        .isEqualTo("Hello Ada, welcome");
  }

  /** Two rows written in the same instant: the higher id counts as the newer one and stays. */
  @Test
  void rowsOfAnOpenInviteWithTheSameCreateDate_Should_KeepTheHigherId() {
    AccountInvite open = invite(AccountInviteStatus.EMAIL_SENT);
    LocalDateTime sameInstant = daysAgo(400);
    InviteEmailDelivery lower = delivery(open, InviteEmailDeliveryStatus.SENT, sameInstant);
    InviteEmailDelivery higher = delivery(open, InviteEmailDeliveryStatus.SENT, sameInstant);

    var result = retention.purge();

    assertThat(result.deleted()).isEqualTo(1);
    assertThat(deliveries.findAll())
        .extracting(InviteEmailDelivery::getId)
        .containsExactly(higher.getId())
        .doesNotContain(lower.getId());
  }

  @Test
  void aBacklogLargerThanOneBatch_Should_BeHandledInOneRun() {
    AccountInvite open = invite(AccountInviteStatus.EMAIL_SENT);
    AccountInvite accepted = invite(AccountInviteStatus.ACCEPTED);
    for (int i = 0; i < 120; i++) {
      delivery(open, InviteEmailDeliveryStatus.SENT, daysAgo(40));
      delivery(accepted, InviteEmailDeliveryStatus.SENT, daysAgo(400));
    }

    var result = retention.purge();

    assertThat(result.deleted()).isEqualTo(120);
    assertThat(result.blanked()).isEqualTo(120);
    assertThat(deliveries.count()).isEqualTo(120);
  }

  /** Account deletion: the mails of every invite the account accepted or was created from go. */
  @Test
  void deleteForAccount_Should_RemoveTheMailsOfInvitesLinkedToTheAccountOnly() {
    AccountInvite acceptedByUser = invite(AccountInviteStatus.ACCEPTED);
    acceptedByUser.setAcceptedByUserId("user-1");
    invites.save(acceptedByUser);
    AccountInvite provisionedForUser = invite(AccountInviteStatus.EMAIL_SENT);
    provisionedForUser.setProvisionedUserId("user-1");
    invites.save(provisionedForUser);
    AccountInvite someoneElse = invite(AccountInviteStatus.ACCEPTED);
    someoneElse.setAcceptedByUserId("user-2");
    invites.save(someoneElse);
    // The provisioned account is the one the invite created; a caller-supplied accepting user id
    // that differs from it does not link the invite to that other account.
    AccountInvite provisionedForOther = invite(AccountInviteStatus.ACCEPTED);
    provisionedForOther.setAcceptedByUserId("user-1");
    provisionedForOther.setProvisionedUserId("user-3");
    invites.save(provisionedForOther);
    delivery(acceptedByUser, InviteEmailDeliveryStatus.SENT, daysAgo(1));
    delivery(acceptedByUser, InviteEmailDeliveryStatus.FAILED, daysAgo(2));
    delivery(provisionedForUser, InviteEmailDeliveryStatus.SENT, daysAgo(1));
    InviteEmailDelivery kept = delivery(someoneElse, InviteEmailDeliveryStatus.SENT, daysAgo(1));
    InviteEmailDelivery keptForOther =
        delivery(provisionedForOther, InviteEmailDeliveryStatus.SENT, daysAgo(1));

    int removed = deliveries.deleteByInviteAccountUserId("user-1");

    assertThat(removed).isEqualTo(3);
    assertThat(deliveries.findAll())
        .extracting(InviteEmailDelivery::getId)
        .containsExactlyInAnyOrder(kept.getId(), keptForOther.getId());
    assertThat(deliveries.deleteByInviteAccountUserId("nobody")).isZero();
  }

  // --- helpers ----------------------------------------------------------------------------------

  private AccountInvite invite(AccountInviteStatus status) {
    LocalDateTime created = daysAgo(600);
    return invites.save(
        AccountInvite.builder()
            .targetRole(AccountInviteTargetRole.COUNSELLOR)
            .tenantId(1L)
            .recipientEmail(UUID.randomUUID() + "@example.org")
            .agencyId(1L)
            .status(status)
            .expiresAt(created.plusDays(14))
            .provisioningStatus(AccountInviteProvisioningStatus.PENDING)
            .emailVerificationStatus(EmailVerificationStatus.PENDING)
            .twoFactorStatus(TwoFactorGateStatus.PENDING_SETUP)
            .createDate(created)
            .updateDate(created)
            .build());
  }

  private InviteEmailDelivery delivery(
      AccountInvite invite, InviteEmailDeliveryStatus status, LocalDateTime created) {
    return delivery(invite, status, created, "Invitation for Ada Lovelace", "Hello Ada, welcome");
  }

  private InviteEmailDelivery delivery(
      AccountInvite invite,
      InviteEmailDeliveryStatus status,
      LocalDateTime created,
      String subject,
      String body) {
    boolean sent = status == InviteEmailDeliveryStatus.SENT;
    return deliveries.save(
        InviteEmailDelivery.builder()
            .accountInviteId(invite.getId())
            .templateId(4L)
            .templateKind(InviteEmailTemplateKind.COUNSELLOR_INVITE)
            .subjectSnapshot(subject)
            .bodySnapshot(body)
            .recipientSnapshot(invite.getRecipientEmail())
            .status(status)
            .sentAt(sent ? created : null)
            .failureReason(sent ? null : "smtp refused")
            .createDate(created)
            .build());
  }

  private static LocalDateTime daysAgo(long days) {
    return LocalDateTime.now().minusDays(days);
  }
}
