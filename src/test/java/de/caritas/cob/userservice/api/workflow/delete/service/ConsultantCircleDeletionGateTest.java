package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: no circle is deleted at once without a decision about it. */
@ExtendWith(MockitoExtension.class)
class ConsultantCircleDeletionGateTest {

  private final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
  private final Consultant consultant = new Consultant();

  @Mock private ChatRepository chats;
  @Mock private DeletionLifecycleService lifecycle;
  @InjectMocks private ConsultantCircleDeletionGate gate;

  @BeforeEach
  void setUp() {
    consultant.setId("c-1");
    consultant.setDeleteDate(now.minusMinutes(5));
    consultant.setDeletionReadOnlyUntil(now.minusMinutes(5));
    lenient().when(lifecycle.endOfOrdinaryWindow(consultant)).thenReturn(now.plusHours(47));
  }

  @Test
  void letsAnAccountWithoutCirclesGo() {
    var appointmentRoom = chat(ConversationType.INTERNAL_GROUP);
    appointmentRoom.setAppointmentRoom(true);
    owns(appointmentRoom);

    assertThat(gate.holdsBack(consultant)).isFalse();
  }

  @ParameterizedTest
  @EnumSource(names = {"SELF_HELP", "INTERNAL_GROUP"})
  void keepsAnAccountWithAnUndecidedCircleOrTeamChat_forTheOrdinaryWindow(ConversationType type) {
    owns(chat(type));

    assertThat(gate.holdsBack(consultant)).isTrue();

    when(lifecycle.endOfOrdinaryWindow(consultant)).thenReturn(now.minusSeconds(1));
    assertThat(gate.holdsBack(consultant)).isFalse();
  }

  @Test
  void waitsForTheRunThatMailsAndDeletesTheCircle_butNotForever() {
    var circle = chat(ConversationType.SELF_HELP);
    circle.setDeletionDueAt(now.minusMinutes(6));
    owns(circle);

    assertThat(gate.holdsBack(consultant)).isTrue();

    circle.setDeletionDueAt(now.minusMinutes(61));
    assertThat(gate.holdsBack(consultant)).isFalse();
  }

  /** The former deletion with 48 hours ends before a circle's own window, as before. */
  @Test
  void doesNotWaitForACircleThatIsDueAfterTheAccount() {
    var circle = chat(ConversationType.SELF_HELP);
    circle.setDeletionDueAt(now.plusDays(10));
    owns(circle);

    assertThat(gate.holdsBack(consultant)).isFalse();
  }

  private void owns(Chat... owned) {
    when(chats.findByChatOwnerId("c-1")).thenReturn(List.of(owned));
  }

  private static Chat chat(ConversationType type) {
    return Chat.builder()
        .id(1L)
        .topic("Circle")
        .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
        .startDate(LocalDateTime.of(2026, 12, 1, 10, 0))
        .conversationType(type)
        .build();
  }
}
