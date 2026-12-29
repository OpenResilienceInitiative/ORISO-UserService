package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.EventType;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.Status;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.DraftMessageRepository;
import de.caritas.cob.userservice.api.port.out.GroupAppointmentMailOutboxRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ORISO-Frontend#2730, ADR-049: deletes, from the archive, a self-help circle whose read window has
 * passed: its records, its technical session, and every Matrix room it ever used. Works like {@link
 * PendingSessionDeletionPurgeService}: a transaction per circle, read again under its lock, kept
 * for the next run when anything fails, and logged as EXECUTED only once it is gone.
 *
 * <p>The cancellation mails and notices hang on the circle's row. With a very short window they may
 * still be queued when it is due, so the purge waits for them, for {@link #MAIL_GRACE} at the
 * longest: a mail server that is down must not keep a deleted circle.
 */
@Slf4j
@Service
public class PendingCircleDeletionPurgeService {

  static final Duration MAIL_GRACE = Duration.ofHours(1);

  private final ChatRepository chatRepository;
  private final ChatMatrixRoomRepository roomRepository;
  private final SessionRepository sessionRepository;
  private final GroupAppointmentMailOutboxRepository mailOutbox;
  private final ChatService chatService;
  private final SessionDeleteService sessionDeleteService;
  private final GroupChatMatrixCleanupService matrixCleanup;
  private final DeletionAuditService deletionAuditService;
  private final TransactionTemplate ownTransaction;
  private final DraftMessageRepository draftMessageRepository;
  private final Clock clock;

  public PendingCircleDeletionPurgeService(
      ChatRepository chatRepository,
      ChatMatrixRoomRepository roomRepository,
      SessionRepository sessionRepository,
      GroupAppointmentMailOutboxRepository mailOutbox,
      ChatService chatService,
      SessionDeleteService sessionDeleteService,
      GroupChatMatrixCleanupService matrixCleanup,
      DeletionAuditService deletionAuditService,
      PlatformTransactionManager transactionManager,
      DraftMessageRepository draftMessageRepository,
      Clock clock) {
    this.chatRepository = chatRepository;
    this.roomRepository = roomRepository;
    this.sessionRepository = sessionRepository;
    this.mailOutbox = mailOutbox;
    this.chatService = chatService;
    this.sessionDeleteService = sessionDeleteService;
    this.matrixCleanup = matrixCleanup;
    this.draftMessageRepository = draftMessageRepository;
    this.deletionAuditService = deletionAuditService;
    this.ownTransaction = new TransactionTemplate(transactionManager);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
  }

  /** The circles whose deletion date has passed; each is checked again when purged. */
  public List<Long> dueCircleIds() {
    return chatRepository.findIdsByDeletionDueAtLessThanEqual(now());
  }

  /**
   * Deletes the circle if it is still due. Never throws: a failure is logged and the circle stays
   * for the next run.
   *
   * @return whether the circle was deleted
   */
  public boolean purge(Long chatId) {
    try {
      var tenantId = ownTransaction.execute(status -> purgeIfDue(chatId));
      if (tenantId == null) {
        return false;
      }
      deletionAuditService.recordAsSystem(
          DeletionAuditTargetType.GROUP_CHAT,
          String.valueOf(chatId),
          tenantId.orElse(null),
          DeletionAuditOutcome.EXECUTED);
      return true;
    } catch (RuntimeException e) {
      log.error("Could not delete archived circle {}; the next run tries again", chatId, e);
      return false;
    }
  }

  /**
   * @return the tenant of the deleted circle (possibly empty), or null when nothing was deleted
   */
  private Optional<Long> purgeIfDue(Long chatId) {
    var observed = chatRepository.findById(chatId).orElse(null);
    if (observed == null) {
      return null;
    }
    matrixCleanup.lockOwner(observed.getChatOwner());
    var circle = chatRepository.findByIdForUpdate(chatId).orElse(null);
    if (circle == null
        || !circle.isDeletionPending()
        || circle.getDeletionDueAt().isAfter(now())
        || waitsForCancellations(circle)) {
      return null;
    }
    var tenantId = Optional.ofNullable(circle.getChatOwner().getTenantId());
    // Read before the records go: earlier and prepared rooms are only known through the history.
    var rooms = roomsOf(circle);
    var technicalSession =
        Optional.ofNullable(circle.getMatrixRoomId())
            .flatMap(sessionRepository::findByMatrixRoomId)
            .filter(GroupChatSystemAccounts::isTechnicalSession);
    chatService.deleteChatRecords(circle);
    technicalSession.ifPresent(session -> sessionDeleteService.deleteTechnicalSession(session));
    // Last, inside this transaction: a room that stays open rolls the deletion back.
    for (var room : rooms) {
      if (!matrixCleanup.purgeUnjournaledRoom(room)) {
        throw new IllegalStateException("A Matrix room of the circle could not be purged");
      }
    }
    // What counsellors had typed for any of those rooms goes with it. Last, because the bulk
    // delete detaches the loaded entities.
    var sessionId = technicalSession.map(Session::getId).orElse(null);
    rooms.forEach(room -> draftMessageRepository.deleteLegacyDraftsOfSession(sessionId, room));
    return tenantId;
  }

  private boolean waitsForCancellations(Chat circle) {
    return circle.getDeletionDueAt().plus(MAIL_GRACE).isAfter(now())
        && (circle.owesCancellationNotice()
            || mailOutbox.existsBySeriesIdAndEventTypeAndStatusIn(
                circle.getId(), EventType.CANCELLED, List.of(Status.PENDING, Status.SENDING)));
  }

  private Set<String> roomsOf(Chat circle) {
    var rooms = new LinkedHashSet<String>();
    if (StringUtils.isNotBlank(circle.getMatrixRoomId())) {
      rooms.add(circle.getMatrixRoomId());
    }
    roomRepository.findBySeries_IdOrderByOccurrenceIndexAsc(circle.getId()).stream()
        .map(ChatMatrixRoom::getRoomId)
        .filter(StringUtils::isNotBlank)
        .forEach(rooms::add);
    return rooms;
  }

  private LocalDateTime now() {
    return LocalDateTime.now(clock);
  }
}
