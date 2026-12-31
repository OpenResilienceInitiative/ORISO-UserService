package de.caritas.cob.userservice.api.service.email;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * US#1029: the invitation's data-protection notice comes from the pinned ORISO-Frontend e-mail kit
 * and states the deletion period as fixed text. A deployment whose purge keeps unaccepted
 * invitations for another period, or never deletes them, would make that notice false, so the
 * service refuses to start instead.
 */
class InviteDataNoticeRetentionGuardTest {

  @org.junit.jupiter.api.Test
  void startsWithThePeriodTheNoticeStates() {
    assertThatCode(
            () ->
                new InviteDataNoticeRetentionGuard(
                    InviteDataNoticeRetentionGuard.NOTICE_RETENTION_DAYS))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1, 30, 89, 91, 365})
  void refusesToStart_When_thePurgeDiffersFromTheNotice(long configured) {
    assertThatThrownBy(() -> new InviteDataNoticeRetentionGuard(configured))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("account-invite.retention.days")
        .hasMessageContaining("90");
  }
}
