package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionTopicDTO;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.util.List;
import java.util.Map;
import org.assertj.core.util.Maps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SessionTopicEnrichmentServiceTest {

  @InjectMocks SessionTopicEnrichmentService sessionTopicEnrichmentService;

  @Mock TopicService topicService;

  @Test
  void enrichSessionsWithTopicData_Should_EnrichSessionWithTopicDataFromTopicService() {
    // given
    givenAllTopicsMap();
    var session = new SessionDTO().topic(new SessionTopicDTO().id(1L));

    // when
    sessionTopicEnrichmentService.enrichSessionsWithTopicData(List.of(session));

    // then
    assertThat(session.getTopic().getName()).isEqualTo("first topic");
    assertThat(session.getTopic().getDescription()).isEqualTo("first desc");
  }

  @Test
  void
      enrichSessionsWithTopicData_Should_NotEnrichSessionWithTopicDataFromTopicServiceIfNoMatchingTopicFound() {
    // given
    givenAllTopicsMap();
    var session = new SessionDTO().topic(new SessionTopicDTO().id(3L));

    // when
    sessionTopicEnrichmentService.enrichSessionsWithTopicData(List.of(session));

    // then
    assertThat(session.getTopic().getId()).isNotNull();
    assertThat(session.getTopic().getName()).isNull();
    assertThat(session.getTopic().getDescription()).isNull();
  }

  @Test
  void
      enrichSessionsWithTopicData_Should_NotEnrichSessionWithTopicDataFromTopicServiceIfTopicIsNull() {
    // given
    var session = new SessionDTO().topic(null);

    // when
    sessionTopicEnrichmentService.enrichSessionsWithTopicData(List.of(session));

    // then
    Mockito.verifyNoInteractions(topicService);
    assertThat(session.getTopic()).isNull();
  }

  @Test
  void
      enrichSessionsWithTopicData_Should_NotEnrichSessionWithTopicDataFromTopicServiceIfTopicIdNotSet() {
    // given
    var session = new SessionDTO().topic(new SessionTopicDTO());

    // when
    sessionTopicEnrichmentService.enrichSessionsWithTopicData(List.of(session));

    // then
    Mockito.verifyNoInteractions(topicService);
    assertThat(session.getTopic().getId()).isNull();
  }

  private void givenAllTopicsMap() {
    Map<Long, TopicDTO> availableTopicsMap =
        Maps.newHashMap(1L, new TopicDTO().id(1L).name("first topic").description("first desc"));
    availableTopicsMap.put(
        2L, new TopicDTO().id(2L).name("second topic").description("second desc"));
    when(topicService.getAllTopicsMap()).thenReturn(availableTopicsMap);
  }
}
