package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceCommandService;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation.Window;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** ORISO-Frontend#2500: which group dates an absence cancels. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AbsenceGroupDateCancellationTest {

  private static final long SERIES = 42L;
  // A daily group at 18:00 UTC from Monday 7 December.
  private static final LocalDateTime FIRST = LocalDateTime.of(2026, 12, 7, 18, 0);
  private static final LocalDateTime TUESDAY = FIRST.plusDays(1);
  private static final LocalDateTime WEDNESDAY = FIRST.plusDays(2);
  private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
  // Tuesday and Wednesday fall inside, Monday and Thursday outside.
  private static final Window WINDOW =
      new Window(Instant.parse("2026-12-08T00:00:00Z"), Instant.parse("2026-12-10T00:00:00Z"));

  @Mock private GroupChatParticipantRepository participants;
  @Mock private ChatRepository chats;
  @Mock private ChatOccurrenceExceptionRepository exceptions;
  @Mock private ChatOccurrenceCommandService occurrences;
  @Mock private ConsultantRepository consultants;
  @InjectMocks private AbsenceGroupDateCancellation cancellation;

  private final Consultant absent = consultant("counsellor-1");
  private final Consultant colleague = consultant("colleague");

  @BeforeEach
  void setUp() {
    var series =
        Chat.builder()
            .id(SERIES)
            .topic("Peer support")
            .initialStartDate(FIRST)
            .startDate(FIRST)
            .duration(60)
            .repeatCount(5)
            .repetitive(true)
            .chatInterval(ChatInterval.DAILY)
            .conversationType(ConversationType.SELF_HELP)
            .build();
    when(chats.findById(SERIES)).thenReturn(Optional.of(series));
    when(exceptions.findBySeries_Id(SERIES)).thenReturn(List.of());
    when(participants.findByConsultantId("counsellor-1"))
        .thenReturn(List.of(member("counsellor-1", ParticipantRole.OWNER)));
    when(consultants.findByIdAndDeleteDateIsNull("colleague")).thenReturn(Optional.of(colleague));
  }

  @Test
  void theDatesOfAGroupWithoutAnotherModerator_Should_BeCancelled() {
    roster(
        member("counsellor-1", ParticipantRole.OWNER),
        member("colleague", ParticipantRole.PARTICIPANT));

    assertThat(cancel()).isEqualTo(2);

    verify(occurrences).skip(SERIES, "counsellor-1", TUESDAY);
    verify(occurrences).skip(SERIES, "counsellor-1", WEDNESDAY);
    verifyNoMoreInteractions(occurrences);
  }

  @Test
  void aGroupWithAnotherModeratorThere_Should_StayAsItIs() {
    roster(
        member("counsellor-1", ParticipantRole.OWNER),
        member("colleague", ParticipantRole.CO_MODERATOR));

    assertThat(cancel()).isZero();

    verifyNoInteractions(occurrences);
  }

  @Test
  void onlyTheDates_Should_BeCancelled_WhenTheOtherModeratorIsAwayToo() {
    roster(
        member("counsellor-1", ParticipantRole.CO_MODERATOR),
        member("colleague", ParticipantRole.OWNER));
    colleague.setAbsent(true);
    colleague.setAbsenceStart(LocalDate.of(2026, 12, 8));
    colleague.setAbsenceEnd(LocalDate.of(2026, 12, 8));

    assertThat(cancel()).isEqualTo(1);

    verify(occurrences).skip(SERIES, "counsellor-1", TUESDAY);
    verifyNoMoreInteractions(occurrences);
  }

  @Test
  void aGroupTheCounsellorOnlyTakesPartIn_Should_BeLeftAlone() {
    when(participants.findByConsultantId("counsellor-1"))
        .thenReturn(List.of(member("counsellor-1", ParticipantRole.PARTICIPANT)));

    assertThat(cancel()).isZero();

    verify(participants, never()).findBySeriesIdForUpdate(anyLong());
    verifyNoInteractions(occurrences);
  }

  @Test
  void aDateAlreadyCancelled_Should_NotBeCancelledAgain() {
    roster(member("counsellor-1", ParticipantRole.OWNER));
    var series = chats.findById(SERIES).orElseThrow();
    when(exceptions.findBySeries_Id(SERIES))
        .thenReturn(List.of(ChatOccurrenceException.skip(series, TUESDAY)));

    assertThat(cancel()).isEqualTo(1);

    verify(occurrences).skip(SERIES, "counsellor-1", WEDNESDAY);
    verify(occurrences, never()).skip(anyLong(), any(), org.mockito.ArgumentMatchers.eq(TUESDAY));
  }

  @Test
  void aDateSkippedByAConcurrentRun_Should_NotBeSkippedTwice() {
    roster(member("counsellor-1", ParticipantRole.OWNER));
    var series = chats.findById(SERIES).orElseThrow();
    var date = cancellation.datesOf(absent, WINDOW).get(0);
    when(exceptions.findBySeries_IdAndOriginalOccurrenceStartUtc(SERIES, date.originalStart()))
        .thenReturn(Optional.of(ChatOccurrenceException.skip(series, date.originalStart())));

    assertThat(cancellation.cancelIfNobodyElse(date, absent, NOW)).isFalse();

    verifyNoInteractions(occurrences);
  }

  /** Like the caller: every date read first, then each one on its own. */
  private int cancel() {
    int cancelled = 0;
    for (var date : cancellation.datesOf(absent, WINDOW)) {
      if (cancellation.cancelIfNobodyElse(date, absent, NOW)) {
        cancelled++;
      }
    }
    return cancelled;
  }

  private void roster(GroupChatParticipant... members) {
    when(participants.findBySeriesIdForUpdate(SERIES)).thenReturn(List.of(members));
  }

  private static GroupChatParticipant member(String consultantId, ParticipantRole role) {
    return GroupChatParticipant.builder()
        .chatId(SERIES)
        .seriesId(SERIES)
        .consultantId(consultantId)
        .role(role)
        .build();
  }

  private static Consultant consultant(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    return consultant;
  }
}
