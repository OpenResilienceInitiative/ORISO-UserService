package de.caritas.cob.userservice.api.service.chat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;

import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException.ExceptionType;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.EndedGroupInvite;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.EndedGroupInviteRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The one definition of an "ended" self-help group (#1484): no date of it is still running or still
 * to come, with skipped and moved dates counted as they were planned. A group that is deleted or
 * closed after its last date leaves an {@link EndedGroupInvite} behind.
 */
@Service
@RequiredArgsConstructor
public class GroupSeriesEndService {

  private final @NonNull EndedGroupInviteRepository endedInvites;
  private final @NonNull ChatOccurrenceExceptionRepository occurrenceExceptions;
  private final @NonNull ChatAgencyRepository chatAgencies;

  @Value("${group.chat.ended-invite.retention-days:90}")
  private int retentionDays;

  public boolean isEnded(Chat chat) {
    return endedAmong(List.of(chat)).contains(chat.getId());
  }

  /** The ids of the given chats that are ended self-help groups; read in batches. */
  public Set<Long> endedAmong(Collection<Chat> chats) {
    var groups = chats.stream().filter(GroupSeriesEndService::isSelfHelpGroup).toList();
    if (groups.isEmpty()) {
      return Set.of();
    }
    var ids = groups.stream().map(Chat::getId).toList();
    // A running group is never ended, whatever was noted about it earlier.
    var running = groups.stream().filter(Chat::isActive).map(Chat::getId).toList();
    var closed =
        endedInvites.findByChatIdInAndEndedAtAfter(ids, cutoff()).stream()
            .map(EndedGroupInvite::getChatId)
            .filter(id -> !running.contains(id))
            .collect(Collectors.toSet());
    var waiting =
        groups.stream()
            .filter(chat -> !closed.contains(chat.getId()))
            .filter(chat -> !chat.isActive() && chat.hasDates())
            .toList();
    Map<Long, List<ChatOccurrenceException>> exceptions =
        waiting.isEmpty()
            ? Map.of()
            : occurrenceExceptions
                .findBySeries_IdIn(waiting.stream().map(Chat::getId).toList())
                .stream()
                .collect(Collectors.groupingBy(exception -> exception.getSeries().getId()));
    var now = nowInUtc();
    var ended = new java.util.HashSet<>(closed);
    waiting.stream()
        .filter(chat -> !hasDateLeft(chat, exceptions.getOrDefault(chat.getId(), List.of()), now))
        .forEach(chat -> ended.add(chat.getId()));
    return ended;
  }

  /**
   * Whether a group that no longer exists ended behind this link. A wrong secret or another
   * Beratungsstelle is never "ended".
   *
   * @param agencyId the Beratungsstelle the link names, or {@code null} on the logged-in join,
   *     which carries none
   */
  public boolean endedBehind(Long chatId, Long agencyId, String inviteToken) {
    if (chatId == null || inviteToken == null) {
      return false;
    }
    var presented = hash(inviteToken);
    return endedInvites.findByChatIdInAndEndedAtAfter(List.of(chatId), cutoff()).stream()
        .filter(trace -> agencyId == null || agencyId.equals(trace.getAgencyId()))
        .anyMatch(trace -> GroupChatInviteTokens.matches(trace.getTokenHash(), presented));
  }

  /** Keeps the link of a group that ended recognisable; call before its records are deleted. */
  @Transactional
  public void rememberEnded(Chat chat) {
    if (!isSelfHelpGroup(chat) || chat.getInviteToken() == null) {
      return;
    }
    forget(chat.getId());
    var tokenHash = hash(chat.getInviteToken());
    var now = nowInUtc();
    endedInvites.saveAll(
        chatAgencies.findByChat_Id(chat.getId()).stream()
            .map(
                link ->
                    EndedGroupInvite.builder()
                        .chatId(chat.getId())
                        .agencyId(link.getAgencyId())
                        .tokenHash(tokenHash)
                        .endedAt(now)
                        .build())
            .toList());
  }

  /** A group that was given new dates is open again. */
  @Transactional
  public void forget(Long chatId) {
    // A delete that matches nothing still locks a gap on MariaDB, so look first.
    if (endedInvites.existsByChatId(chatId)) {
      endedInvites.deleteByChatId(chatId);
    }
  }

  @Transactional
  public int deleteExpired() {
    return endedInvites.deleteEndedUpTo(cutoff());
  }

  private LocalDateTime cutoff() {
    return nowInUtc().minusDays(retentionDays);
  }

  private static boolean isSelfHelpGroup(Chat chat) {
    return !chat.isAppointmentRoom()
        && ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP;
  }

  private static boolean hasDateLeft(
      Chat series, List<ChatOccurrenceException> exceptions, LocalDateTime now) {
    var byStart =
        exceptions.stream()
            .collect(
                Collectors.toMap(
                    ChatOccurrenceException::getOriginalOccurrenceStartUtc,
                    exception -> exception));
    // Dates before the current one were held or passed over already.
    for (int index = series.getCurrentOccurrenceIndex();
        index < Math.max(series.getRepeatCount(), 1);
        index++) {
      var planned = series.occurrenceStart(index);
      var exception = byStart.get(planned);
      if (exception != null && exception.getExceptionType() == ExceptionType.SKIP) {
        continue;
      }
      var start =
          exception != null && exception.getOverrideStartUtc() != null
              ? exception.getOverrideStartUtc()
              : planned;
      var minutes =
          exception != null && exception.getOverrideDuration() != null
              ? exception.getOverrideDuration()
              : series.getDuration();
      if (start.plusMinutes(minutes).isAfter(now)) {
        return true;
      }
    }
    return false;
  }

  private static String hash(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is not available", impossible);
    }
  }
}
