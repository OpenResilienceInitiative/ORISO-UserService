package de.caritas.cob.userservice.api.service.matrix;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import de.caritas.cob.userservice.api.actions.ActionCommandMockProvider;
import de.caritas.cob.userservice.api.actions.chat.StopChatActionCommand;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.*;
import de.caritas.cob.userservice.api.port.out.*;
import de.caritas.cob.userservice.api.service.chat.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class CircleEndServiceTest {
  @Test
  void refusesAnExpiredOrReplacedWindowAndEndsOnlyTheSelectedCall() {
    var guests = mock(MatrixCallGuestService.class);
    var service = new CircleEndService(null, null, null, null, null, guests, null, null);
    var now = System.currentTimeMillis();
    var binding =
        MatrixCallBinding.builder()
            .id(1L)
            .mediaObservedAt(now)
            .mediaRoomId("media")
            .moderatorDeadline(now + 50000)
            .build();
    assertThrows(ConflictException.class, () -> service.finish(binding, now + 40000));
    assertNull(binding.getEndedAt());
    verifyNoInteractions(guests);
    service.finish(binding, now + 50000);
    assertNotNull(binding.getEndedAt());
    verify(guests).revokeOutstanding(binding);
    assertThrows(ConflictException.class, () -> service.finish(binding, now + 50000));
  }

  @Test
  void refusesParticipantAndRechecksPermissionBeforeEndingMediaAndChat() {
    var guests = mock(MatrixCallGuestService.class);
    var actor = mock(AuthenticatedUser.class);
    var states = mock(MatrixCallStateService.class);
    var bindings = mock(MatrixCallBindingRepository.class);
    var consultants = mock(ConsultantRepository.class);
    var chats = mock(ChatRepository.class);
    var permissions = mock(GroupChatPermissionService.class);
    var actions = mock(ActionsRegistry.class);
    var commands = new ActionCommandMockProvider();
    when(actions.buildContainerForType(Chat.class))
        .thenReturn(commands.getActionContainer(Chat.class));
    var stops =
        new RecurringGroupStopCoordinator(
            chats,
            mock(GroupChatMatrixCleanupService.class),
            null,
            actions,
            permissions,
            null,
            mock(PlatformTransactionManager.class));
    var lifecycle = mock(MatrixCallLifecycleService.class);
    var service =
        new CircleEndService(states, bindings, consultants, chats, stops, guests, lifecycle, null);
    long now = System.currentTimeMillis(), deadline = now + 50000;
    Runnable end = () -> service.end(actor, "room", "call", "media", deadline);
    assertThrows(ConflictException.class, end::run);
    verifyNoInteractions(states, bindings, guests);
    when(actor.isConsultant()).thenReturn(true);
    when(actor.getTenantId()).thenReturn(1L);
    when(actor.getUserId()).thenReturn("mod");
    var mod = mock(Consultant.class);
    when(mod.getId()).thenReturn("mod");
    when(mod.getTenantId()).thenReturn(1L);
    when(mod.getMatrixUserId()).thenReturn("@mod");
    when(consultants.findByIdAndDeleteDateIsNull("mod")).thenReturn(Optional.of(mod));
    var chat = mock(Chat.class);
    when(chat.isActive()).thenReturn(true);
    when(chat.getId()).thenReturn(3L);
    when(chat.getChatOwner()).thenReturn(mod);
    when(chat.getMatrixRoomId()).thenReturn("room");
    when(chats.findById(3L)).thenReturn(Optional.of(chat));
    when(chats.findByIdForUpdate(3L)).thenReturn(Optional.of(chat));
    var binding =
        MatrixCallBinding.builder()
            .id(1L)
            .tenantId(1L)
            .chatId(3L)
            .sourceRoomId("room")
            .mediaRoomId("media")
            .callId("call")
            .mediaObservedAt(now)
            .moderatorDeadline(deadline)
            .build();
    binding.getDevices().put("a", new MatrixCallDevice("@a", now, now + 60000, true, "1"));
    when(states.read(actor, "room", "call"))
        .thenReturn(
            Optional.of(
                new MatrixCallStateService.CallState(
                    "room", "call", "media", "video", "running", now, now, null, 0, List.of(),
                    deadline, true)));
    when(bindings.findBySourceRoomIdAndCallId("room", "call")).thenReturn(Optional.of(binding));
    when(bindings.lockByMediaRoomId("media")).thenReturn(Optional.of(binding));
    when(bindings.findRunningMediaRoomIds("room"))
        .thenReturn(List.of("media", "new"), List.of("media"));
    assertThrows(ConflictException.class, end::run);
    assertThrows(ConflictException.class, end::run);
    verifyNoInteractions(guests, actions);
    when(lifecycle.canResumeAsModerator(binding, "@mod", "mod")).thenReturn(true);
    end.run();
    verify(permissions, times(2)).requireCanModerate(chat, mod);
    verify(guests).evictFromLiveKit("media", "@a");
    verify(commands.getActionMock(StopChatActionCommand.class)).execute(chat);
  }

  /**
   * The deletion may have read before it got the circle's lock: a call bound meanwhile ends too.
   */
  @Test
  void endsTheCallsThatRunWhenTheCircleIsLocked() {
    var guests = mock(MatrixCallGuestService.class);
    var bindings = mock(MatrixCallBindingRepository.class);
    var transactions = mock(PlatformTransactionManager.class);
    var service =
        new CircleEndService(null, bindings, null, null, null, guests, null, transactions);
    var running = MatrixCallBinding.builder().id(1L).mediaRoomId("a").sourceRoomId("room").build();
    var moved = MatrixCallBinding.builder().id(2L).mediaRoomId("b").sourceRoomId("other").build();
    when(bindings.findRunningIds("room")).thenReturn(List.of(1L, 2L));
    when(bindings.lockById(1L)).thenReturn(Optional.of(running));
    when(bindings.lockById(2L)).thenReturn(Optional.of(moved));

    service.endCallsOf("room");

    assertNotNull(running.getEndedAt());
    assertNull(moved.getEndedAt());
    verify(transactions)
        .getTransaction(
            argThat(
                definition ->
                    definition.getPropagationBehavior()
                        == org.springframework.transaction.TransactionDefinition
                            .PROPAGATION_REQUIRES_NEW));
  }
}
