package de.caritas.cob.userservice.api.service.matrixrtc;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class MatrixRtcPolicyContextResolver {

  @org.springframework.beans.factory.annotation.Autowired
  private de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess calendarAccess;

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ChatRepository chatRepository;
  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull TeamDiscussionRepository teamDiscussionRepository;

  @Transactional(readOnly = true)
  public Optional<MatrixRtcPolicyContext> resolve(String sourceRoomId) {
    var supervision =
        sessionSupervisorRepository.findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc(
            sourceRoomId);
    if (supervision.isPresent()) {
      if (supervision.get().getSession().getStatus() == Session.SessionStatus.REJECTED
          || isOfDeletedCircle(sourceRoomId, supervision.get().getSession()))
        return Optional.empty();
      return Optional.of(
          new MatrixRtcPolicyContext(
              supervision.get().getSession().getTenantId(),
              MatrixRtcPolicyContext.ChatType.SUPERVISION,
              null,
              false));
    }

    // ORISO-Frontend#2730: a deleted circle is only read; its technical session is no way around.
    if (!chatRepository.findDeletionPendingRoomIds(Set.of(sourceRoomId)).isEmpty()) {
      return Optional.empty();
    }

    var session = sessionRepository.findByMatrixRoomId(sourceRoomId);
    if (session.isPresent()) {
      if (session.get().getStatus() == Session.SessionStatus.REJECTED
          || session.get().isDeletionPending()) return Optional.empty();
      return Optional.of(contextForSession(session.get()));
    }

    var chat = chatRepository.findByMatrixRoomId(sourceRoomId);
    if (chat.isPresent()) {
      var meeting = chat.get();
      if (meeting.isAppointmentRoom()
          && meeting.getConversationType() == ConversationType.SELF_HELP) {
        if (calendarAccess == null) return Optional.empty();
        var room = calendarAccess.callRoom(meeting);
        return Optional.of(
            new MatrixRtcPolicyContext(
                meeting.getChatOwner().getTenantId(),
                MatrixRtcPolicyContext.ChatType.GROUP,
                meeting.getConsultingTypeId(),
                true,
                java.util.Set.copyOf(room.admitted().values()),
                room.agencies()));
      }
      return Optional.of(contextForChat(chat.get()));
    }

    return teamDiscussionRepository
        .findByMatrixRoomId(sourceRoomId)
        .flatMap(
            discussion -> {
              var parent = sessionRepository.findById(discussion.getSessionId());
              if (parent.map(p -> p.getStatus() == Session.SessionStatus.REJECTED).orElse(false)) {
                return Optional.empty();
              }
              // Without its parent session there is no form of counselling to ask: the room stays
              // as
              // it was before the consulting type was consulted at all.
              return Optional.of(
                  new MatrixRtcPolicyContext(
                      discussion.getTenantId(),
                      MatrixRtcPolicyContext.ChatType.GROUP,
                      parent.map(Session::getConsultingTypeId).orElse(null),
                      parent.isPresent()));
            });
  }

  /** An older supervision row names the room of the circle itself instead of a side room. */
  private boolean isOfDeletedCircle(String supervisionRoomId, Session session) {
    var rooms = new HashSet<>(Set.of(supervisionRoomId));
    if (session.getMatrixRoomId() != null) {
      rooms.add(session.getMatrixRoomId());
    }
    return !chatRepository.findDeletionPendingRoomIds(rooms).isEmpty();
  }

  private MatrixRtcPolicyContext contextForSession(Session session) {
    ConversationType conversationType = session.getConversationType();
    MatrixRtcPolicyContext.ChatType chatType;
    if (conversationType == ConversationType.LIVE_CHAT
        || (conversationType == null
            && session.getRegistrationType() == Session.RegistrationType.ANONYMOUS)) {
      chatType = MatrixRtcPolicyContext.ChatType.ANONYMOUS;
    } else if (conversationType == ConversationType.INTERNAL_GROUP
        || conversationType == ConversationType.SELF_HELP) {
      chatType = MatrixRtcPolicyContext.ChatType.GROUP;
    } else {
      chatType = MatrixRtcPolicyContext.ChatType.ONE_ON_ONE;
    }
    return new MatrixRtcPolicyContext(
        session.getTenantId(), chatType, session.getConsultingTypeId(), true);
  }

  private MatrixRtcPolicyContext contextForChat(Chat chat) {
    Long tenantId = chat.getChatOwner() == null ? null : chat.getChatOwner().getTenantId();
    return new MatrixRtcPolicyContext(
        tenantId, MatrixRtcPolicyContext.ChatType.GROUP, chat.getConsultingTypeId(), true);
  }
}
