package de.caritas.cob.userservice.api.service.matrix;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.service.chat.RecurringGroupStopCoordinator;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class CircleEndService {
  private final MatrixCallStateService states;
  private final MatrixCallBindingRepository bindings;
  private final ConsultantRepository consultants;
  private final ChatRepository chats;
  private final RecurringGroupStopCoordinator stops;
  private final MatrixCallGuestService guests;
  private final MatrixCallLifecycleService lifecycle;
  private final PlatformTransactionManager transactions;

  public void end(AuthenticatedUser actor, String room, String call, String media, long deadline) {
    if (!actor.isConsultant() || room == null || call == null || media == null) throw changed();
    states
        .read(actor, room, call)
        .filter(state -> Boolean.TRUE.equals(state.canResumeAsModerator()))
        .filter(
            state ->
                media.equals(state.callRoomId())
                    && Objects.equals(deadline, state.moderatorReconnectDeadline()))
        .orElseThrow(CircleEndService::changed);
    var consultant =
        consultants
            .findByIdAndDeleteDateIsNull(actor.getUserId())
            .filter(c -> actor.getTenantId().equals(c.getTenantId()))
            .orElseThrow(CircleEndService::changed);
    var observed =
        bindings
            .findBySourceRoomIdAndCallId(room, call)
            .filter(b -> b.getChatId() != null && actor.getTenantId().equals(b.getTenantId()))
            .orElseThrow(CircleEndService::changed);
    var chat =
        chats
            .findById(observed.getChatId())
            .filter(
                c ->
                    c.isActive()
                        && room.equals(c.getMatrixRoomId())
                        && actor.getTenantId().equals(c.getChatOwner().getTenantId()))
            .orElseThrow(CircleEndService::changed);
    stops.stopWithCall(
        chat,
        consultant,
        () -> {
          var binding =
              bindings
                  .lockByMediaRoomId(media)
                  .filter(b -> room.equals(b.getSourceRoomId()) && call.equals(b.getCallId()))
                  .filter(
                      b ->
                          chat.getId().equals(b.getChatId())
                              && actor.getTenantId().equals(b.getTenantId()))
                  .filter(
                      b ->
                          Objects.equals(
                              deadline, b.moderatorReconnectDeadline(System.currentTimeMillis())))
                  .orElseThrow(CircleEndService::changed);
          if (!bindings.findRunningMediaRoomIds(room).equals(java.util.List.of(media)))
            throw changed();
          return () -> {
            if (!lifecycle.canResumeAsModerator(
                binding, consultant.getMatrixUserId(), actor.getUserId())) throw changed();
            finish(binding, deadline);
          };
        });
  }

  void finish(MatrixCallBinding binding, long deadline) {
    long now = System.currentTimeMillis();
    if (!Objects.equals(deadline, binding.moderatorReconnectDeadline(now))) throw changed();
    end(binding, now);
  }

  /**
   * The owner deleted the circle (ORISO-Frontend#2730): whatever call still runs in its room ends
   * now. The caller holds the circle's row lock, so no further call can be bound to it. The calls
   * are looked up in a transaction of their own: the caller's may have read before it got the lock
   * and would miss a call bound in between.
   */
  public void endCallsOf(String room) {
    var latest = new TransactionTemplate(transactions);
    latest.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    latest.setReadOnly(true);
    for (var id : latest.execute(status -> bindings.findRunningIds(room))) {
      bindings
          .lockById(id)
          .filter(binding -> room.equals(binding.getSourceRoomId()))
          .filter(binding -> binding.getEndedAt() == null)
          .ifPresent(binding -> end(binding, System.currentTimeMillis()));
    }
  }

  private void end(MatrixCallBinding binding, long now) {
    var members =
        binding.getDevices().values().stream().map(d -> d.getSenderMatrixId()).distinct().toList();
    binding.finishExplicitly(now);
    members.forEach(id -> guests.evictFromLiveKit(binding.getMediaRoomId(), id));
    guests.revokeOutstanding(binding);
  }

  private static ConflictException changed() {
    return new ConflictException("No matching moderated circle return window");
  }
}
