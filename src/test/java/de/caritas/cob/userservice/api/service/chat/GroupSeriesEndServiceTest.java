package de.caritas.cob.userservice.api.service.chat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException.ExceptionType;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.EndedGroupInvite;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.EndedGroupInviteRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** #1484: when a self-help group counts as ended, and what stays of its link. */
class GroupSeriesEndServiceTest {

  private final EndedGroupInviteRepository traces = mock(EndedGroupInviteRepository.class);
  private final ChatOccurrenceExceptionRepository exceptions =
      mock(ChatOccurrenceExceptionRepository.class);
  private final ChatAgencyRepository agencies = mock(ChatAgencyRepository.class);
  private final GroupSeriesEndService service =
      new GroupSeriesEndService(traces, exceptions, agencies);
  private final List<EndedGroupInvite> stored = new ArrayList<>();

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    when(traces.findByChatIdInAndEndedAtAfter(anyCollection(), any()))
        .thenAnswer(invocation -> List.copyOf(stored));
    when(traces.saveAll(any()))
        .thenAnswer(
            invocation -> {
              ((Iterable<EndedGroupInvite>) invocation.getArgument(0)).forEach(stored::add);
              return stored;
            });
  }

  @Test
  void aOneOffGroupNobodyStartedIsEndedOnceItsDateIsOver() {
    assertThat(service.isEnded(oneOff(nowInUtc().minusHours(2)))).isTrue();
  }

  @Test
  void aDateThatIsRunningRightNowIsOpen() {
    assertThat(service.isEnded(oneOff(nowInUtc().minusMinutes(10)))).isFalse();
  }

  @Test
  void aStartedGroupThatRunsOverIsOpen() {
    var chat = oneOff(nowInUtc().minusHours(5));
    chat.setActive(true);

    assertThat(service.isEnded(chat)).isFalse();
  }

  @Test
  void aSeriesWithDatesStillToComeIsOpen() {
    assertThat(service.isEnded(weekly(nowInUtc().minusDays(10), 4))).isFalse();
  }

  @Test
  void aSeriesAfterItsLastDateIsEnded() {
    assertThat(service.isEnded(weekly(nowInUtc().minusDays(30), 3))).isTrue();
  }

  @Test
  void aSkippedLastDateEndsTheSeries() {
    var chat = weekly(nowInUtc().minusDays(8), 3);
    chat.setCurrentOccurrenceIndex(2);
    givenException(chat, 2, ExceptionType.SKIP, null);

    assertThat(service.isEnded(chat)).isTrue();
  }

  @Test
  void aMovedLastDateKeepsTheSeriesOpenUntilItIsOver() {
    var chat = weekly(nowInUtc().minusDays(30), 2);
    chat.setCurrentOccurrenceIndex(1);
    givenException(chat, 1, ExceptionType.OVERRIDE, nowInUtc().plusDays(2));

    assertThat(service.isEnded(chat)).isFalse();
  }

  @Test
  void anInternalGroupNeverEnds() {
    var chat = oneOff(nowInUtc().minusDays(3));
    chat.setConversationType(ConversationType.INTERNAL_GROUP);

    assertThat(service.isEnded(chat)).isFalse();
  }

  @Test
  void theTraceOfAnEndedGroupAnswersOnlyToItsOwnSecretAndAgency() {
    var chat = oneOff(nowInUtc().minusHours(2));
    when(agencies.findByChat_Id(1L))
        .thenReturn(List.of(ChatAgency.builder().chat(chat).agencyId(70L).build()));

    service.rememberEnded(chat);

    assertThat(stored).singleElement().extracting(EndedGroupInvite::getTokenHash).isNotEqualTo("s");
    assertThat(service.endedBehind(1L, 70L, "s")).isTrue();
    assertThat(service.endedBehind(1L, null, "s")).isTrue();
    assertThat(service.endedBehind(1L, 70L, "guessed")).isFalse();
    assertThat(service.endedBehind(1L, 71L, "s")).isFalse();
    verify(traces).deleteByChatId(1L);
  }

  private void givenException(Chat chat, int index, ExceptionType type, LocalDateTime movedTo) {
    var exception = mock(ChatOccurrenceException.class);
    when(exception.getSeries()).thenReturn(chat);
    when(exception.getOriginalOccurrenceStartUtc()).thenReturn(chat.occurrenceStart(index));
    when(exception.getExceptionType()).thenReturn(type);
    when(exception.getOverrideStartUtc()).thenReturn(movedTo);
    when(exceptions.findBySeries_IdIn(anyCollection())).thenReturn(List.of(exception));
  }

  private static Chat oneOff(LocalDateTime start) {
    return Chat.builder()
        .id(1L)
        .topic("Kreis")
        .initialStartDate(start)
        .startDate(start)
        .duration(60)
        .conversationType(ConversationType.SELF_HELP)
        .inviteToken("s")
        .build();
  }

  private static Chat weekly(LocalDateTime firstStart, int dates) {
    var chat = oneOff(firstStart);
    chat.setRepetitive(true);
    chat.setRepeatCount(dates);
    chat.setChatInterval(Chat.ChatInterval.WEEKLY);
    return chat;
  }
}
