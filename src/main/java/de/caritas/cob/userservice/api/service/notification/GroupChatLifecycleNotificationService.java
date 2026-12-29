package de.caritas.cob.userservice.api.service.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Publishes privacy-safe timeline events for self-help group occurrences. */
@Slf4j
@Service
@RequiredArgsConstructor
public class GroupChatLifecycleNotificationService {

  public static final String EVENT_GROUP_CHAT_OPENED = "group_chat.opened";
  public static final String EVENT_GROUP_CHAT_REMINDER = "group_chat.reminder";
  public static final String EVENT_GROUP_CHAT_CANCELLED = "group_chat.cancelled";
  public static final String EVENT_GROUP_CHAT_TAKEN_OVER = "group_chat.taken_over";

  private final @NonNull EventNotificationService eventNotificationService;
  private final @NonNull ObjectMapper objectMapper;

  public void createOpenedNotifications(
      Long seriesId,
      Integer occurrenceIndex,
      LocalDateTime occurrenceStart,
      String roomRef,
      String callRoomId,
      Boolean isVideo,
      Collection<String> recipientUserIds) {
    createNotifications(
        LifecycleEvent.OPENED,
        seriesId,
        occurrenceIndex,
        occurrenceStart,
        roomRef,
        callRoomId,
        isVideo,
        recipientUserIds);
  }

  /** The caller retains its suspended series lock while each recipient publishes independently. */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void createReminderNotifications(
      Long seriesId,
      Integer occurrenceIndex,
      LocalDateTime occurrenceStart,
      String roomRef,
      String callRoomId,
      Boolean isVideo,
      Collection<String> recipientUserIds) {
    createNotifications(
        LifecycleEvent.REMINDER,
        seriesId,
        occurrenceIndex,
        occurrenceStart,
        roomRef,
        callRoomId,
        isVideo,
        recipientUserIds);
  }

  /**
   * @return whether every recipient has the notice; a repeat writes only what is missing
   */
  public boolean createCancelledNotifications(
      Long seriesId,
      Integer occurrenceIndex,
      LocalDateTime occurrenceStart,
      String roomRef,
      String callRoomId,
      Boolean isVideo,
      Collection<String> recipientUserIds) {
    return createNotifications(
        LifecycleEvent.CANCELLED,
        seriesId,
        occurrenceIndex,
        occurrenceStart,
        roomRef,
        callRoomId,
        isVideo,
        recipientUserIds);
  }

  private boolean createNotifications(
      LifecycleEvent event,
      Long seriesId,
      Integer occurrenceIndex,
      LocalDateTime occurrenceStart,
      String roomRef,
      String callRoomId,
      Boolean isVideo,
      Collection<String> recipientUserIds) {
    if (seriesId == null || recipientUserIds == null || recipientUserIds.isEmpty()) {
      return true;
    }

    String params =
        serializeParams(buildParams(seriesId, occurrenceIndex, roomRef, callRoomId, isVideo));
    String deduplicationKey =
        buildDeduplicationKey(event, seriesId, occurrenceIndex, occurrenceStart);
    var everyoneTold = true;
    for (var recipientUserId :
        recipientUserIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList()) {
      everyoneTold &=
          createForRecipient(event, seriesId, params, deduplicationKey, recipientUserId);
    }
    return everyoneTold;
  }

  private boolean createForRecipient(
      LifecycleEvent event,
      Long seriesId,
      String params,
      String deduplicationKey,
      String recipientUserId) {
    try {
      if (event == LifecycleEvent.REMINDER) {
        eventNotificationService.createGroupReminderOnce(
            deduplicationKey, recipientUserId, event.title, event.text, params, seriesId);
        return true;
      }
      eventNotificationService.createEventOnce(
          deduplicationKey,
          recipientUserId,
          event.eventType,
          EventNotificationService.CATEGORY_SYSTEM,
          event.title,
          event.text,
          params,
          null,
          seriesId,
          null);
      return true;
    } catch (RuntimeException ex) {
      // Each recipient's insert commits independently, so an already written event stays visible.
      log.warn(
          "Could not persist {} notification for recipient {} (series {})",
          event.eventType,
          recipientUserId,
          seriesId,
          ex);
      return false;
    }
  }

  /**
   * Tells a counsellor that the chat of a colleague whose account was deleted is theirs now
   * (ORISO-Frontend#2974). An account is deleted once, so the former owner's id keeps a later
   * takeover of the same chat apart from a repeated request.
   */
  public void createTakenOverNotification(
      Long seriesId, String roomRef, boolean teamChat, String formerOwnerId, String newOwnerId) {
    var params = buildParams(seriesId, null, roomRef, null, null);
    params.put("teamChat", teamChat);
    createForRecipient(
        LifecycleEvent.TAKEN_OVER,
        seriesId,
        serializeParams(params),
        "group-chat:" + EVENT_GROUP_CHAT_TAKEN_OVER + ":" + seriesId + ":" + formerOwnerId,
        newOwnerId);
  }

  /**
   * The key is stored with the feed row, so an occurrence without an index is named by a SHA-256 of
   * its series and start rather than by the start itself (ORISO-UserService#1874). The migration
   * 20261204_event_notification_strip_appointment_times_1874 rewrites older keys the same way, so a
   * repeat after the deploy is still recognised.
   */
  private String buildDeduplicationKey(
      LifecycleEvent event, Long seriesId, Integer occurrenceIndex, LocalDateTime occurrenceStart) {
    String occurrenceKey =
        occurrenceIndex != null
            ? occurrenceIndex.toString()
            : occurrenceStart != null
                ? "t" + sha256Hex(seriesId + "|" + occurrenceStart)
                : "series";
    return "group-chat:" + event.eventType + ":" + seriesId + ":" + occurrenceKey;
  }

  private static String sha256Hex(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }

  /**
   * The feed is stored in plaintext, so it carries the occurrence's index but never its time
   * (ORISO-UserService#1874).
   */
  private Map<String, Object> buildParams(
      Long seriesId, Integer occurrenceIndex, String roomRef, String callRoomId, Boolean isVideo) {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("seriesId", seriesId);
    if (occurrenceIndex != null) {
      params.put("occurrenceIndex", occurrenceIndex);
    }
    putIfPresent(params, "roomRef", roomRef);
    putIfPresent(params, "callRoomId", callRoomId);
    if (isVideo != null) {
      params.put("isVideo", isVideo);
    }
    return params;
  }

  private void putIfPresent(Map<String, Object> params, String key, String value) {
    if (value != null && !value.isBlank()) {
      params.put(key, value);
    }
  }

  private String serializeParams(Map<String, Object> params) {
    try {
      return objectMapper.writeValueAsString(params);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Could not serialize group chat lifecycle parameters", ex);
    }
  }

  private enum LifecycleEvent {
    OPENED(EVENT_GROUP_CHAT_OPENED, "Group chat available", "A group chat is now available."),
    REMINDER(EVENT_GROUP_CHAT_REMINDER, "Group chat reminder", "A group chat is scheduled soon."),
    CANCELLED(
        EVENT_GROUP_CHAT_CANCELLED,
        "Group chat cancelled",
        "A group chat occurrence was cancelled."),
    TAKEN_OVER(
        EVENT_GROUP_CHAT_TAKEN_OVER,
        "Group chat taken over",
        "You are the new owner of a group chat.");

    private final String eventType;
    private final String title;
    private final String text;

    LifecycleEvent(String eventType, String title, String text) {
      this.eventType = eventType;
      this.title = title;
      this.text = text;
    }
  }
}
