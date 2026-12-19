package de.caritas.cob.userservice.api.service.sessionlist;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Adds database-backed metadata to consultant session-list entries.
 *
 * <p>Encrypted message previews and read state are owned by the frontend Matrix client.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConsultantSessionEnricher {

  private final @NonNull SessionTopicEnrichmentService sessionTopicEnrichmentService;
  private final @NonNull MeterRegistry meterRegistry;

  public List<ConsultantSessionResponseDTO> updateRequiredConsultantSessionValues(
      List<ConsultantSessionResponseDTO> entries) {
    var sessions =
        entries.stream()
            .map(ConsultantSessionResponseDTO::getSession)
            .filter(Objects::nonNull)
            .toList();
    sessions.forEach(session -> session.setMessagesRead(true));
    try {
      sessionTopicEnrichmentService.enrichSessionsWithTopicData(sessions);
    } catch (RuntimeException failure) {
      // Names are optional. Keep the authorised entries and their topic IDs, including the
      // live-chat queue. A failed catalogue read must not be retried for every row.
      meterRegistry.counter("userservice.session.list.topic.failures").increment();
      log.warn(
          "Session list returned without topic details ({})", failure.getClass().getSimpleName());
    }
    return entries;
  }
}
