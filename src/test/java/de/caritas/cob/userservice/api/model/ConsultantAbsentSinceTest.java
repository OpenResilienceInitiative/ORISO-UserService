package de.caritas.cob.userservice.api.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** ORISO-Frontend#2500: when the absence was switched on, for the yearly check. */
class ConsultantAbsentSinceTest {

  @Test
  void switchingOn_Should_Start_KeepingItOn_Should_Keep_AndSwitchingOff_Should_Clear() {
    var consultant = new Consultant();

    consultant.setAbsent(true);
    var since = consultant.getAbsentSince();
    assertThat(since).isNotNull();

    consultant.setAbsentSince(LocalDateTime.of(2026, 1, 5, 9, 0));
    consultant.setAbsent(true);
    assertThat(consultant.getAbsentSince()).isEqualTo(LocalDateTime.of(2026, 1, 5, 9, 0));

    consultant.setAbsent(false);
    assertThat(consultant.getAbsentSince()).isNull();
    assertThat(consultant.isAbsenceSwitchedOn()).isFalse();
  }

  @Test
  void aCounsellorCreatedAbsent_Should_StartItWhenStored() {
    var created = consultant().absent(true).build();
    var present = consultant().absent(false).build();

    created.startAbsentSinceOfANewAbsentCounsellor();
    present.startAbsentSinceOfANewAbsentCounsellor();

    assertThat(created.getAbsentSince()).isNotNull();
    assertThat(present.getAbsentSince()).isNull();
  }

  private static Consultant.ConsultantBuilder consultant() {
    return Consultant.builder()
        .id("counsellor-1")
        .username("counsellor")
        .firstName("Anna")
        .lastName("Adler")
        .email("anna@centre.org");
  }
}
