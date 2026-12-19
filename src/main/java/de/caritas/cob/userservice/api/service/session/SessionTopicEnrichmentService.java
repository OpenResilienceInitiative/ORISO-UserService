package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionTopicDTO;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class SessionTopicEnrichmentService {

  private final @NonNull TopicService topicService;

  /** A list uses one snapshot of the catalogue, even if the cache is cold or expires mid-list. */
  public void enrichSessionsWithTopicData(List<SessionDTO> sessions) {
    var withTopics =
        sessions.stream()
            .filter(session -> session.getTopic() != null && session.getTopic().getId() != null)
            .toList();
    if (withTopics.isEmpty()) {
      return;
    }
    var catalogue = topicService.getAllTopicsMap();
    for (var session : withTopics) {
      var topic = catalogue.get(session.getTopic().getId());
      if (topic != null) {
        session.setTopic(convertToSessionTopicDTO(topic));
      }
    }
  }

  private SessionTopicDTO convertToSessionTopicDTO(TopicDTO source) {
    SessionTopicDTO sessionTopicDTO = new SessionTopicDTO();
    sessionTopicDTO.setId(source.getId());
    sessionTopicDTO.setDescription(source.getDescription());
    sessionTopicDTO.setName(source.getName());
    sessionTopicDTO.setStatus(source.getStatus());
    return sessionTopicDTO;
  }
}
