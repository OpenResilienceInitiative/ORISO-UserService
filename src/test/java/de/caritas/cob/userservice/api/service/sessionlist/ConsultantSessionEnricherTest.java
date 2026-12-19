package de.caritas.cob.userservice.api.service.sessionlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.ResourceAccessException;

@ExtendWith(MockitoExtension.class)
class ConsultantSessionEnricherTest {

  @InjectMocks private ConsultantSessionEnricher consultantSessionEnricher;
  @Mock private SessionTopicEnrichmentService sessionTopicEnrichmentService;

  @Spy private SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

  @Test
  void countsOneDegradedListEvenWhenSeveralRowsNeedTopicDetails() {
    var first = new SessionDTO().id(1L);
    var second = new SessionDTO().id(2L);
    doThrow(new ResourceAccessException("timeout"))
        .when(sessionTopicEnrichmentService)
        .enrichSessionsWithTopicData(List.of(first, second));

    consultantSessionEnricher.updateRequiredConsultantSessionValues(
        List.of(
            new ConsultantSessionResponseDTO().session(first),
            new ConsultantSessionResponseDTO().session(second)));

    assertThat(meterRegistry.get("userservice.session.list.topic.failures").counter().count())
        .isEqualTo(1);
  }

  @Test
  void marksDatabaseBackedSessionEntriesAsRead() {
    var session = new SessionDTO().messagesRead(false);
    var response = new ConsultantSessionResponseDTO().session(session);

    var result = consultantSessionEnricher.updateRequiredConsultantSessionValues(List.of(response));

    assertThat(result).containsExactly(response);
    assertThat(session.getMessagesRead()).isTrue();
  }

  @Test
  void preservesTheLatestMessageCalculatedFromDatabaseState() {
    var latestMessage = new Date(1_725_000_000_000L);
    var response =
        new ConsultantSessionResponseDTO()
            .session(new SessionDTO().messagesRead(false))
            .latestMessage(latestMessage);

    consultantSessionEnricher.updateRequiredConsultantSessionValues(List.of(response));

    assertThat(response.getLatestMessage()).isSameAs(latestMessage);
  }

  @Test
  void alwaysEnrichesTopicsWithoutAnyFeatureProperty() {
    var session = new SessionDTO();
    var response = new ConsultantSessionResponseDTO().session(session);

    consultantSessionEnricher.updateRequiredConsultantSessionValues(List.of(response));

    verify(sessionTopicEnrichmentService).enrichSessionsWithTopicData(List.of(session));
  }

  @Test
  void oneInvalidEntryDoesNotPreventOtherEntriesFromBeingEnriched() {
    var invalid = new ConsultantSessionResponseDTO();
    var validSession = new SessionDTO().messagesRead(false);
    var valid = new ConsultantSessionResponseDTO().session(validSession);

    var result =
        consultantSessionEnricher.updateRequiredConsultantSessionValues(List.of(invalid, valid));

    assertThat(result).containsExactly(invalid, valid);
    assertThat(validSession.getMessagesRead()).isTrue();
  }
}
