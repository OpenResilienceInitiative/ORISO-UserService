package de.caritas.cob.userservice.api.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * A link's name and notes are a counsellor's free text, stored encrypted (UserService#1947), and
 * its token opens the link: none of them may reach a log through {@code toString}.
 */
class AgencyInviteLinkToStringTest {

  @Test
  void toStringShouldLeaveOutNameNotesAndToken() {
    var link =
        AgencyInviteLink.builder()
            .id(42L)
            .token("secret-link-token")
            .tenantId(7L)
            .name("Flyer Schule")
            .notes("für Frau M.")
            .build();

    assertThat(link.toString())
        .contains("42")
        .doesNotContain("secret-link-token")
        .doesNotContain("Flyer Schule")
        .doesNotContain("für Frau M.");
  }
}
