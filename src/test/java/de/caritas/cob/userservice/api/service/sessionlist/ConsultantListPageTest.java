package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionTopicDTO;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.conversation.service.EnquiryReader;
import de.caritas.cob.userservice.api.facade.sessionlist.SessionListFacade;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantSessionCandidate;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ChatListRow;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionSupervisionMarkerService;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionReader.View;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/** Covers the merge and page boundary with the real enrichers and no warm topic cache. */
class ConsultantListPageTest {
  private final Consultant consultant = mock(Consultant.class);
  private final SessionService sessions = mock(SessionService.class);
  private final ConsultantSessionReader reader = mock(ConsultantSessionReader.class);
  private final ChatListService chats = mock(ChatListService.class);
  private final SessionSupervisionMarkerService markers =
      mock(SessionSupervisionMarkerService.class);
  private final TopicService topics = mock(TopicService.class);
  private final SessionTopicEnrichmentService enrichment =
      new SessionTopicEnrichmentService(topics);
  private final ConsultantSessionListService lists =
      new ConsultantSessionListService(
          sessions,
          mock(EnquiryReader.class),
          chats,
          reader,
          new ConsultantSessionEnricher(enrichment, new SimpleMeterRegistry()),
          mock(ConsultantChatEnricher.class),
          markers,
          mock(LiveChatAcceptance.class));
  private final SessionListFacade facade =
      new SessionListFacade(mock(UserSessionListService.class), lists);

  @Test
  void aTimeoutDoesNotRetryForEverySessionOrPoisonTheNextRequest() {
    givenRows(View.PERSONAL, LongStream.rangeClosed(1, 100).mapToObj(id -> entry(id, 7L)).toList());
    when(topics.getAllTopicsMap())
        .thenThrow(new ResourceAccessException("timeout"))
        .thenReturn(Map.of(7L, new TopicDTO().id(7L).name("Housing")));

    var first = facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, page(10));
    assertThat(first.getTotal()).isEqualTo(100);
    assertThat(first.getSessions()).hasSize(10);
    verify(topics).getAllTopicsMap();
    assertThat(first.getSessions())
        .allSatisfy(
            row -> {
              assertThat(row.getSession().getMessagesRead()).isTrue();
              assertThat(row.getSession().getTopic().getId()).isEqualTo(7L);
              assertThat(row.getSession().getTopic().getName()).isNull();
            });

    var second = facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, page(10));
    assertThat(second.getSessions())
        .allSatisfy(row -> assertThat(row.getSession().getTopic().getName()).isEqualTo("Housing"));
    verify(topics, times(2)).getAllTopicsMap();
  }

  @Test
  void aTeamListKeepsItsEntriesWhenTopicMetadataIsUnavailable() {
    givenRows(View.TEAM, List.of(entry(1, 7L), entry(2, 8L)));
    when(topics.getAllTopicsMap()).thenThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY));

    var result = facade.retrieveTeamSessionsDtoForAuthenticatedConsultant(consultant, page(2));

    assertThat(result.getSessions())
        .extracting(row -> row.getSession().getTopic().getId())
        .containsExactly(8L, 7L);
    verify(topics).getAllTopicsMap();
  }

  @Test
  void aTeamPageUsesOneCatalogueAndLeavesUnknownTopicIdsIntact() {
    givenRows(View.TEAM, List.of(entry(1, 7L), entry(2, 8L), entry(3, 7L)));
    when(topics.getAllTopicsMap()).thenReturn(Map.of(7L, new TopicDTO().id(7L).name("Housing")));

    var result = facade.retrieveTeamSessionsDtoForAuthenticatedConsultant(consultant, page(3));

    assertThat(result.getSessions())
        .extracting(row -> row.getSession().getTopic().getName())
        .containsExactly("Housing", null, "Housing");
    assertThat(result.getSessions().get(1).getSession().getTopic().getId()).isEqualTo(8L);
    verify(topics).getAllTopicsMap();
  }

  @Test
  void aTopicOutsideTheRequestedPageDoesNotRequireTheCatalogue() {
    givenRows(View.PERSONAL, List.of(entry(1, 7L), entry(2, null)));

    var result = facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, page(1));

    assertThat(result.getTotal()).isEqualTo(2);
    assertThat(result.getSessions())
        .extracting(row -> row.getSession().getId())
        .containsExactly(2L);
    verifyNoInteractions(topics);
  }

  @Test
  void tiedSessionsInOneLegacyRoomAlwaysAttachTheChatToTheSameRow() {
    var day = LocalDateTime.of(2026, 1, 1, 0, 0);
    var first =
        new ConsultantSessionCandidate(1L, "room", null, false, day, day, "viewer", IN_PROGRESS);
    var second =
        new ConsultantSessionCandidate(2L, "room", null, false, day, day, "viewer", IN_PROGRESS);
    var chats = List.of(new ChatListRow(7L, "room", day, "owner", 1L, true, false));

    var rows = ConsultantConversation.merge(List.of(second, first), chats);

    assertThat(rows).isEqualTo(ConsultantConversation.merge(List.of(first, second), chats));
    assertThat(rows).extracting(ConsultantConversation::chatId).containsExactly(7L, null);
  }

  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"DONE", "IN_ARCHIVE"})
  void activeCasesKeepPriorityOverInactiveCasesOnTheSameMessageDay(SessionStatus status) {
    var day = LocalDateTime.of(2026, 1, 1, 0, 0);
    var inactive =
        new ConsultantSessionCandidate(
            1L, "room", null, false, day.plusHours(5), day, "viewer", status);
    var active =
        new ConsultantSessionCandidate(2L, "room", null, false, day, day, "viewer", IN_PROGRESS);
    var newer =
        new ConsultantSessionCandidate(3L, null, null, false, day.plusDays(1), day, "viewer", DONE);
    var chats = List.of(new ChatListRow(7L, "room", day, "owner", 1L, true, false));

    var rows = ConsultantConversation.merge(List.of(inactive, active, newer), chats);

    assertThat(rows).extracting(ConsultantConversation::sessionId).containsExactly(3L, 2L, 1L);
    assertThat(rows).extracting(ConsultantConversation::chatId).containsExactly(null, 7L, null);
  }

  @Test
  void tiedActivitiesUseAStableIdAndOffsetPlusCountCannotOverflow() {
    var first = entry(1, null);
    var second = entry(2, null);
    var third = entry(3, null);
    first.setLatestMessage(second.getLatestMessage());
    third.setLatestMessage(second.getLatestMessage());
    givenRows(View.PERSONAL, List.of(third, first, second));
    var requested =
        SessionListQueryParameter.builder()
            .sessionStatus(2)
            .offset(1)
            .count(Integer.MAX_VALUE)
            .build();

    var page = facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, requested);

    assertThat(page.getTotal()).isEqualTo(3);
    assertThat(page.getCount()).isEqualTo(2);
    assertThat(page.getOffset()).isEqualTo(1);
    assertThat(page.getSessions())
        .extracting(row -> row.getSession().getId())
        .containsExactly(2L, 3L);
  }

  @ParameterizedTest
  @CsvSource({
    "PERSONAL,0,10,3",
    "TEAM,0,10,3",
    "PERSONAL,1,1,1",
    "TEAM,1,1,1",
    "PERSONAL,3,1,0",
    "TEAM,3,1,0",
    "PERSONAL,99,10,0",
    "TEAM,99,10,0",
    "PERSONAL,0,0,0",
    "TEAM,0,0,0"
  })
  void onlyTheRequestedRowsAreReadAndEnriched(View view, int offset, int count, int expectedSize) {
    givenRows(view, List.of(entry(1, 7L), entry(3, 7L), entry(2, 7L)));
    var requested =
        SessionListQueryParameter.builder().sessionStatus(2).offset(offset).count(count).build();

    var page =
        view == View.PERSONAL
            ? facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, requested)
            : facade.retrieveTeamSessionsDtoForAuthenticatedConsultant(consultant, requested);

    assertThat(page.getTotal()).isEqualTo(3);
    assertThat(page.getOffset()).isEqualTo(offset);
    assertThat(page.getCount()).isEqualTo(expectedSize);
    assertThat(page.getSessions()).hasSize(expectedSize);
    if (expectedSize == 0) {
      verify(reader, never()).page(any(), any(), any());
      verifyNoInteractions(topics, markers);
    } else {
      var expected = List.of(3L, 2L, 1L).subList(offset, offset + expectedSize);
      assertThat(page.getSessions())
          .extracting(row -> row.getSession().getId())
          .isEqualTo(expected);
      verify(reader).page(consultant, view, expected);
      verify(topics).getAllTopicsMap();
      verify(markers).enrich(page.getSessions(), consultant);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void revokedOrRelinkedSessionsNeverLoadTheOldChatsDetailsOrInviteToken(boolean revoked) {
    var room = "!old:example.invalid";
    var created = LocalDateTime.of(2026, 1, 1, 0, 0);
    when(reader.candidates(consultant, View.PERSONAL))
        .thenReturn(
            List.of(
                new ConsultantSessionCandidate(
                    1L, room, null, false, null, created, "viewer", IN_PROGRESS)));
    when(chats.candidates(consultant))
        .thenReturn(List.of(new ChatListRow(2L, room, created, "owner", 1L, true, false)));
    var updated = entry(1, 7L);
    updated.getSession().setMatrixRoomId("!changed:example.invalid");
    when(reader.page(consultant, View.PERSONAL, List.of(1L)))
        .thenReturn(revoked ? Map.of() : Map.of(1L, updated));

    var result = facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, page(1));

    assertThat(result.getSessions()).isEmpty();
    assertThat(result.getCount()).isZero();
    verify(chats, never()).getChatsForConsultant(eq(consultant), any());
    verifyNoInteractions(topics, markers);
  }

  @Test
  void aRevokedSessionCannotReappearInTheDetailsOrTriggerTopicEnrichment() {
    givenRows(View.PERSONAL, List.of(entry(1, 7L)));
    when(reader.page(consultant, View.PERSONAL, List.of(1L))).thenReturn(Map.of());
    var page = facade.retrieveSessionsDtoForAuthenticatedConsultant(consultant, page(1));
    assertThat(page.getSessions()).isEmpty();
    assertThat(page.getCount()).isZero();
    verifyNoInteractions(topics, markers);
  }

  private void givenRows(View view, List<ConsultantSessionResponseDTO> rows) {
    var candidates =
        rows.stream()
            .map(
                row ->
                    new ConsultantSessionCandidate(
                        row.getSession().getId(),
                        null,
                        null,
                        false,
                        null,
                        LocalDateTime.of(2026, 1, 1, 0, 0)
                            .plusSeconds(row.getLatestMessage().getTime()),
                        "viewer",
                        IN_PROGRESS))
            .toList();
    when(reader.candidates(consultant, view)).thenReturn(candidates);
    when(reader.page(eq(consultant), eq(view), any()))
        .thenAnswer(
            call -> {
              List<Long> ids = call.getArgument(2);
              return rows.stream()
                  .filter(row -> ids.contains(row.getSession().getId()))
                  .collect(Collectors.toMap(row -> row.getSession().getId(), row -> row));
            });
  }

  private static SessionListQueryParameter page(int count) {
    return SessionListQueryParameter.builder().sessionStatus(2).offset(0).count(count).build();
  }

  private static ConsultantSessionResponseDTO entry(long id, Long topicId) {
    var session = new SessionDTO().id(id).messagesRead(false);
    if (topicId != null) {
      session.setTopic(new SessionTopicDTO().id(topicId));
    }
    return new ConsultantSessionResponseDTO().session(session).latestMessage(new Date(id));
  }
}
