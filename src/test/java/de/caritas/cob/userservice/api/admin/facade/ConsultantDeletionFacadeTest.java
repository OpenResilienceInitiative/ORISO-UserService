package de.caritas.cob.userservice.api.admin.facade;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope.Target;
import de.caritas.cob.userservice.api.admin.service.consultant.ConsultantAdminService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleKind;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.HandedOver;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.Outcome;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.facade.DeleteCircleFacade;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletedCounsellorMatrixAccountService;
import java.util.List;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: who hears about an account that was deleted at once. */
@ExtendWith(MockitoExtension.class)
class ConsultantDeletionFacadeTest {

  private static final StaffCircleRule RULE = StaffCircleRule.TAKEOVER_PROPOSED;

  @Mock private AdminScope adminScope;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private StaffCircleService staffCircleService;
  @Mock private ConsultantAdminService consultantAdminService;
  @Mock private DeleteCircleFacade deleteCircleFacade;
  @Mock private CircleTakeoverNotificationService takeoverNotifications;
  @Mock private DeletedCounsellorMatrixAccountService matrixAccounts;
  @InjectMocks private ConsultantDeletionFacade facade;

  @Test
  void onceTheAccountIsDeleted_membersOfDeletedCirclesAndNewOwnersAreTold() {
    var deleted = mock(Chat.class);
    var handedOver = new HandedOver(7L, CircleKind.CIRCLE, "!room", "new");
    when(consultantAdminService.deleteConsultantNow("c-1", false, RULE, List.of()))
        .thenReturn(new Outcome(List.of(deleted), List.of(handedOver)));

    facade.deleteNow("c-1", false, RULE, List.of());

    var order =
        inOrder(consultantAdminService, matrixAccounts, deleteCircleFacade, takeoverNotifications);
    order.verify(consultantAdminService).deleteConsultantNow("c-1", false, RULE, List.of());
    // A circle in the archive can keep the row for weeks, but not the access to the rooms.
    order.verify(matrixAccounts).close("c-1");
    order.verify(deleteCircleFacade).publishCancelled(deleted, "c-1");
    order.verify(takeoverNotifications).notifyNewOwner(handedOver, "c-1");
  }

  /** Matrix is not rolled back with the database. */
  @Test
  void theMatrixAccountStays_whenTheDeletionFails() {
    when(consultantAdminService.deleteConsultantNow("c-1", false, RULE, List.of()))
        .thenThrow(new IllegalStateException("rolled back"));

    Assertions.assertThatThrownBy(() -> facade.deleteNow("c-1", false, RULE, List.of()))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(matrixAccounts);
  }

  @Test
  void nobodyIsTold_whenTheAdminMayNotDeleteTheAccount() {
    Mockito.doThrow(new ForbiddenException("no"))
        .when(adminScope)
        .assertMay(Target.counsellor("c-1"));

    Assertions.assertThatThrownBy(() -> facade.deleteNow("c-1", false, RULE, List.of()))
        .isInstanceOf(ForbiddenException.class);

    verifyNoInteractions(consultantAdminService, deleteCircleFacade, takeoverNotifications);
  }
}
