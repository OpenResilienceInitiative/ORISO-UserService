package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.model.ConsultantSessionCandidate;
import de.caritas.cob.userservice.api.port.out.ChatListRow;
import de.caritas.cob.userservice.api.service.matrix.MatrixRoomMembershipProvider;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TimeZone;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Isolated
class SessionListTimeZoneTest {
  @ParameterizedTest
  @ValueSource(strings = {"UTC", "Europe/Berlin", "America/Los_Angeles"})
  void thePageAndItsDetailsUseTheSameUtcActivity(String zone) {
    var previous = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone(zone));
      var created = LocalDateTime.of(2026, 7, 26, 10, 0);
      var start = created.plusMinutes(15);
      var session =
          new ConsultantSessionCandidate(
              1L, "!session", null, false, null, created, "owner", IN_PROGRESS);
      var chat = new ChatListRow(2L, "!chat", start, "owner", 1L, true, false);
      var page = ConsultantConversation.merge(List.of(session), List.of(chat));
      assertThat(page)
          .extracting(ConsultantConversation::roomId)
          .containsExactly("!chat", "!session");
      long startMillis = start.toInstant(ZoneOffset.UTC).toEpochMilli();
      assertThat(page.getFirst().activity()).isEqualTo(startMillis);
      var detail = new ConsultantSessionResponseDTO().chat(new UserChatDTO());
      detail.getChat().setStartDateWithTime(start);
      new ConsultantChatEnricher(
              mock(MatrixRoomMembershipProvider.class), mock(ConsultantDataFacade.class))
          .updateRequiredConsultantChatValues(List.of(detail), null);
      assertThat(detail.getLatestMessage()).hasTime(startMillis);
      assertThat(ConsultantSessionOrder.latestActivityMillis(detail)).isEqualTo(startMillis);
    } finally {
      TimeZone.setDefault(previous);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"Europe/Berlin", "America/Los_Angeles"})
  void anEnquiryDayHasTheSameKeyAsMidnightUtc(String zone) {
    var previous = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone(zone));
      var message = LocalDateTime.of(2026, 3, 29, 15, 0);
      var row =
          new ConsultantSessionCandidate(
              3L, "!enquiry", null, false, message, message, "owner", IN_PROGRESS);
      var detail =
          new ConsultantSessionResponseDTO()
              .latestMessage(SessionMapper.enquiryMessageDate(message));
      long expected = message.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
      assertThat(ConsultantSessionOrder.sessionActivityMillis(row)).isEqualTo(expected);
      assertThat(ConsultantSessionOrder.latestActivityMillis(detail)).isEqualTo(expected);
    } finally {
      TimeZone.setDefault(previous);
    }
  }
}
