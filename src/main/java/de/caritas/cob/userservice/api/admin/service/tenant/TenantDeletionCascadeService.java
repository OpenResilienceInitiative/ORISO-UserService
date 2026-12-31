package de.caritas.cob.userservice.api.admin.service.tenant;

import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionFailureDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionFailureDTO.KindEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionResultDTO;
import de.caritas.cob.userservice.api.admin.facade.AskerUserAdminFacade;
import de.caritas.cob.userservice.api.admin.facade.ConsultantAdminFacade;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.delete.DeleteAdminService;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdminService;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyGroupChatDeleter;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.accountinvite.DeletedUnitInviteRevocation;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Marks everything that belongs to a Träger for deletion (ORISO-Admin#1525, rule 4 of the deletion
 * epic ORISO-Admin#1520: cascade instead of blocking).
 *
 * <p>The order matters. Open invitations go first, so no account appears in the Träger while it is
 * emptied. Then each Beratungsstelle is deleted through AgencyService, which runs the
 * Beratungsstelle cascade (ORISO-Admin#1524): its enquiries are closed, its group chats stopped,
 * and the counsellors and advice seekers it alone held are marked. Group chats a Beratungsstelle
 * could not delete are tried again. Whatever no Beratungsstelle covered is marked after that:
 * counsellors and advice seekers without one, then the agency and Träger admins. An advice seeker
 * whom another Träger still counsels, or has in a group chat, keeps the account, which moves there;
 * only their conversations here go (ORISO-Frontend#3066). So do the conversations here of people
 * registered elsewhere that a Beratungsstelle cascade missed. Each other child goes through the
 * same path an admin uses to delete it one by one, so logins stop at once and the nightly jobs
 * remove the rest.
 *
 * <p>Not one transaction: every child is marked on its own, and a child that fails is reported and
 * left for the next call. Every step only picks up what is not marked yet. Nothing repeats the call
 * by itself: the platform admin has to delete the Träger again.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantDeletionCascadeService {

  /** The platform's own tenant; it is never emptied by a Träger deletion. */
  private static final long PLATFORM_TENANT = 0L;

  private final @NonNull DeletedUnitInviteRevocation inviteRevocation;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ConsultantAdminFacade consultantAdminFacade;
  private final @NonNull UserRepository userRepository;
  private final @NonNull AskerUserAdminFacade askerUserAdminFacade;
  private final @NonNull AdviceSeekerTenantMove adviceSeekerTenantMove;
  private final @NonNull AdminRepository adminRepository;
  private final @NonNull DeleteAdminService deleteAdminService;
  private final @NonNull AgencyAdminService agencyAdminService;
  private final @NonNull AgencyGroupChatDeleter groupChatDeleter;
  private final @NonNull AdminScope adminScope;

  /**
   * @param tenantId the Träger being deleted
   * @return what this call marked, and what it could not
   * @throws ForbiddenException for every caller but a platform admin
   * @throws BadRequestException for the platform's own tenant or an invalid id
   */
  public TenantDeletionResultDTO cascade(Long tenantId) {
    // The URL rule already limits this to the platform admin. It is repeated here because the
    // admin deletions below carry no scope check of their own, so nothing else would stop a
    // caller who reached this method another way.
    if (!(adminScope.current() instanceof AdminScope.Platform)) {
      throw new ForbiddenException("Only a platform admin can empty a Träger");
    }
    if (tenantId == null || tenantId <= PLATFORM_TENANT) {
      throw new BadRequestException("Only a Träger can be emptied for deletion");
    }
    var failures = new ArrayList<TenantDeletionFailureDTO>();
    var result = new TenantDeletionResultDTO();

    result.invites(revokeInvites(tenantId, failures));
    result.agencies(
        markEach(
            KindEnum.AGENCY,
            () -> agencyAdminService.findActiveAgencyIdsOfTenant(tenantId),
            String::valueOf,
            id -> agencyAdminService.markAgencyForDeletion(Long.valueOf(id)),
            failures));
    deleteLeftGroupChats(tenantId, failures);

    result.consultants(
        markEach(
            KindEnum.CONSULTANT,
            () -> consultantRepository.findByTenantIdAndDeleteDateIsNull(tenantId),
            Consultant::getId,
            id -> consultantAdminFacade.markConsultantForDeletion(id, true),
            failures));
    var kept = new AtomicLong();
    long handled =
        markEach(
            KindEnum.ADVICE_SEEKER,
            () -> userRepository.findActiveAdviceSeekersOfTenant(tenantId),
            User::getUserId,
            id -> {
              if (adviceSeekerTenantMove.moveAwayFrom(id, tenantId)) {
                kept.incrementAndGet();
              } else {
                askerUserAdminFacade.markAskerForDeletion(id);
              }
            },
            failures);
    result.adviceSeekers(handled - kept.get());
    // The Beratungsstelle cascade marks these, but it may have failed, and a marked
    // Beratungsstelle is not asked again.
    markEach(
        KindEnum.ADVICE_SEEKER,
        () -> adviceSeekerTenantMove.findRegisteredElsewhereWithSessionsAt(tenantId),
        Function.identity(),
        id -> adviceSeekerTenantMove.markSessionsAt(id, tenantId),
        failures);
    result.agencyAdmins(
        markEach(
            KindEnum.AGENCY_ADMIN,
            () -> adminRepository.findByTenantIdAndType(tenantId, AdminType.AGENCY),
            Admin::getId,
            deleteAdminService::deleteAgencyAdmin,
            failures));
    result.tenantAdmins(
        markEach(
            KindEnum.TENANT_ADMIN,
            () -> adminRepository.findByTenantIdAndType(tenantId, AdminType.TENANT),
            Admin::getId,
            deleteAdminService::deleteTenantAdmin,
            failures));
    if (!failures.isEmpty()) {
      log.warn(
          "Träger {}: {} children could not be marked for deletion; nothing retries this until an"
              + " admin deletes the Träger again",
          tenantId,
          failures.size());
    }
    return result.failures(failures).complete(failures.isEmpty());
  }

  /**
   * A Beratungsstelle that is marked already is not asked again, so the group chats its cascade
   * could not delete, e.g. because a Matrix room stayed open, are tried here. One that still fails
   * is reported as its Beratungsstelle not being done, and so is one that also belongs to a centre
   * of another Träger: it is not destroyed. A group chat whose centre is purged already is reported
   * too.
   */
  private void deleteLeftGroupChats(Long tenantId, List<TenantDeletionFailureDTO> failures) {
    AgencyGroupChatDeleter.TenantChats left;
    try {
      left = groupChatDeleter.findChatsOfTenant(tenantId);
    } catch (RuntimeException e) {
      failures.add(failure(KindEnum.AGENCY, null, e));
      return;
    }
    var unknown = new IllegalStateException("A group chat is at a centre nobody knows");
    left.unknownCentres().stream()
        .map(String::valueOf)
        .filter(id -> failures.stream().noneMatch(known -> isAgency(known, id)))
        .forEach(id -> failures.add(failure(KindEnum.AGENCY, id, unknown)));
    for (Chat chat : left.chats()) {
      try {
        groupChatDeleter.deleteChat(chat, left.centres());
      } catch (RuntimeException e) {
        log.warn(
            "Could not delete group chat {} of Träger {}: {}",
            chat.getId(),
            tenantId,
            e.getClass().getSimpleName());
        chat.getChatAgencies().stream()
            .map(centre -> String.valueOf(centre.getAgencyId()))
            .filter(id -> failures.stream().noneMatch(known -> isAgency(known, id)))
            .distinct()
            .toList()
            .forEach(id -> failures.add(failure(KindEnum.AGENCY, id, e)));
      }
    }
  }

  private static boolean isAgency(TenantDeletionFailureDTO failure, String id) {
    return failure.getKind() == KindEnum.AGENCY && id.equals(failure.getId());
  }

  private long revokeInvites(Long tenantId, List<TenantDeletionFailureDTO> failures) {
    try {
      var revoked = inviteRevocation.revokeForTenant(tenantId);
      return (long) revoked.invites() + revoked.links();
    } catch (RuntimeException e) {
      failures.add(failure(KindEnum.INVITES, null, e));
      return 0L;
    }
  }

  private <T> long markEach(
      KindEnum kind,
      Supplier<List<T>> children,
      Function<T, String> idOf,
      Consumer<String> mark,
      List<TenantDeletionFailureDTO> failures) {
    List<T> found;
    try {
      found = children.get();
    } catch (RuntimeException e) {
      failures.add(failure(kind, null, e));
      return 0L;
    }
    long marked = 0;
    for (T child : found) {
      var id = idOf.apply(child);
      try {
        mark.accept(id);
        marked++;
      } catch (RuntimeException e) {
        // Logged with ids only: the privacy filter would drop a message carrying personal data.
        log.warn("Could not mark {} {} for deletion: {}", kind, id, e.getClass().getSimpleName());
        failures.add(failure(kind, id, e));
      }
    }
    return marked;
  }

  private static TenantDeletionFailureDTO failure(KindEnum kind, String id, RuntimeException e) {
    return new TenantDeletionFailureDTO().kind(kind).id(id).reason(e.getClass().getSimpleName());
  }
}
