package de.caritas.cob.userservice.api.service.addon;

import static de.caritas.cob.userservice.api.model.SessionData.SessionDataType.REGISTRATION;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO.Topic;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.SessionDataKeyRegistration;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionData;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The client profile of one session for an add-on, with exactly the fields the counsellor's client
 * profile in the web app shows. Called by the AddonService only, after it verified that the
 * counsellor may see the session.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AddonClientProfileService {

  /** The web app shows the postcode only for this consulting type. */
  static final int POSTCODE_CONSULTING_TYPE = 0;

  private static final Long LEGACY_TENANT = 1L;

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UsernameTranscoder usernameTranscoder;
  private final @NonNull TopicService topicService;

  @Transactional(readOnly = true)
  public AddonClientProfileDTO profileOf(String userId, Long sessionId, Long tenantId) {
    if (userId == null || userId.isBlank()) {
      throw new BadRequestException("userId is missing");
    }
    if (sessionId == null) {
      throw new BadRequestException("sessionId is missing");
    }
    if (tenantId == null || tenantId <= 0) {
      throw new BadRequestException("tenantId must be a positive number");
    }
    var session =
        sessionRepository
            .findById(sessionId)
            .filter(found -> found.getUser() != null)
            .filter(found -> userId.equals(found.getUser().getUserId()))
            // A client or session with pending deletion is gone for add-ons, as in contextOf.
            .filter(found -> !isPendingDeletion(found.getUser()))
            .filter(found -> found.getDeleteDate() == null)
            .filter(found -> inTenant(found.getTenantId(), tenantId))
            // Not 403: the caller must not learn that the session exists for someone else.
            .orElseThrow(() -> new NotFoundException("Session not found"));
    var username = session.getUser().getUsername();
    return new AddonClientProfileDTO(
        session.getId(),
        username == null ? null : usernameTranscoder.decodeUsername(username),
        registrationValue(session, SessionDataKeyRegistration.DISPLAY_NAME),
        session.getConsultingTypeId(),
        topicOf(session, tenantId),
        session.getConsultingTypeId() == POSTCODE_CONSULTING_TYPE ? session.getPostcode() : null,
        registrationValue(session, SessionDataKeyRegistration.AGE),
        registrationValue(session, SessionDataKeyRegistration.STATE));
  }

  private Topic topicOf(Session session, Long tenantId) {
    var topicId = session.getMainTopicId();
    if (topicId == null) {
      return null;
    }
    try {
      var topic = topicService.getTopicNamesForTenant(tenantId).get(topicId);
      return new Topic(topicId, topic == null ? null : topic.getName());
    } catch (RuntimeException lookupFailure) {
      log.warn(
          "Add-on client profile: topic lookup failed for topic id {}: {}",
          topicId,
          lookupFailure.getClass().getSimpleName());
      return new Topic(topicId, null);
    }
  }

  private static String registrationValue(Session session, SessionDataKeyRegistration key) {
    if (session.getSessionData() == null) {
      return null;
    }
    return session.getSessionData().stream()
        .filter(data -> REGISTRATION == data.getSessionDataType())
        .filter(data -> key.getValue().equals(data.getKey()))
        .map(SessionData::getValue)
        .filter(Objects::nonNull)
        .filter(value -> !value.isBlank() && !"null".equals(value))
        .findFirst()
        .orElse(null);
  }

  /**
   * A client waiting for deletion, or a direct-link guest whose cleanup started or finished (the
   * row stays as the "Gast (gelöscht)" tombstone without a delete date).
   */
  private static boolean isPendingDeletion(User user) {
    if (user.getDeleteDate() != null) {
      return true;
    }
    var snapshot = user.getTemporaryAccountSnapshot();
    return user.isTemporaryAccount()
        && snapshot != null
        && (snapshot.getDeletedAt() != null || snapshot.getDeletionStartedAt() != null);
  }

  private static boolean inTenant(Long rowTenantId, Long requestedTenantId) {
    var effective = rowTenantId == null ? LEGACY_TENANT : rowTenantId;
    return Objects.equals(effective, requestedTenantId);
  }
}
