package de.caritas.cob.userservice.api.facade;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.archive.CircleCancellationNotices;
import de.caritas.cob.userservice.api.service.archive.PendingCircleDeletionService;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteCircleFacadeTest {

  @Mock PendingCircleDeletionService pendingCircleDeletionService;
  @Mock CircleCancellationNotices cancellationNotices;
  @InjectMocks DeleteCircleFacade facade;

  private final Consultant owner = new Consultant();
  private final Chat circle =
      Chat.builder()
          .id(42L)
          .topic("Circle")
          .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
          .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
          .build();

  @BeforeEach
  void setUp() {
    owner.setId("owner");
    circle.setMatrixRoomId("!room");
  }

  @Test
  void deleteCircle_publishesTheNoticesForEverybodyButTheOwner() {
    when(pendingCircleDeletionService.schedule(42L, owner)).thenReturn(Optional.of(circle));

    facade.deleteCircle(42L, owner);

    verify(cancellationNotices).publish(circle, "owner");
  }

  @Test
  void deleteCircle_again_tellsNobody() {
    when(pendingCircleDeletionService.schedule(42L, owner)).thenReturn(Optional.empty());

    facade.deleteCircle(42L, owner);

    verifyNoInteractions(cancellationNotices);
  }
}
