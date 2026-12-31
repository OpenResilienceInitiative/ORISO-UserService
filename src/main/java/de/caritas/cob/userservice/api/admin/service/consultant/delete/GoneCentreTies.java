package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Whether a group whose centres AgencyService no longer returns may still be another Träger's
 * (ORISO-Frontend#3066). A purged centre has no Träger any more, so what is left to go by is who
 * belongs to the group, and the deletion log, where AgencyService records whose centre it deletes.
 */
@Component
@RequiredArgsConstructor
public class GoneCentreTies {

  /** The deletion of these accounts cannot be cancelled any more. */
  private static final Set<DeletionLifecycleState> PAST_CANCELLING =
      Set.of(
          DeletionLifecycleState.HARD_DELETE_IN_PROGRESS,
          DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE,
          DeletionLifecycleState.HARD_DELETED);

  private final ConsultantRepository consultantRepository;
  private final ConsultantAgencyRepository consultantAgencyRepository;
  private final UserChatRepository userChatRepository;
  private final DeletionAuditLogRepository deletionLog;

  /** What ties a group to another Träger. */
  public enum Tie {
    /** Nothing: it goes with its owner. */
    NONE,
    /** A counsellor of another Träger is a member. */
    MEMBER,
    /**
     * Advice seekers of another Träger take part, or its counsellors are assigned to the centre,
     * and the deletion log does not show that the centre was the owner's Träger's.
     */
    UNPROVEN
  }

  public Tie of(
      Chat chat,
      Consultant leaving,
      Collection<Long> goneCentres,
      List<GroupChatParticipant> roster) {
    var ownTenant = leaving.getTenantId();
    var members = roster.stream().map(GroupChatParticipant::getConsultantId).toList();
    if (consultantRepository.findAllById(members).stream()
        .filter(member -> isAnothers(member.getTenantId(), ownTenant))
        .anyMatch(GoneCentreTies::mayStay)) {
      return Tie.MEMBER;
    }
    if (wereCentresOf(ownTenant, goneCentres)) {
      return Tie.NONE;
    }
    var othersBelong =
        userChatRepository.findTenantIdsOfAdviceSeekers(chat.getId()).stream()
                .anyMatch(tenant -> isAnothers(tenant, ownTenant))
            || consultantAgencyRepository.findByAgencyIdInAndDeleteDateIsNull(goneCentres).stream()
                .map(ConsultantAgency::getConsultant)
                .anyMatch(assigned -> isAnothers(assigned.getTenantId(), ownTenant));
    return othersBelong ? Tie.UNPROVEN : Tie.NONE;
  }

  private static boolean isAnothers(Long tenant, Long ownTenant) {
    return tenant != null && !tenant.equals(ownTenant);
  }

  /** Two accounts that both go must not wait for each other. */
  private static boolean mayStay(Consultant member) {
    return member.getDeleteDate() == null
        || !(member.isDeletionImmediate()
            || PAST_CANCELLING.contains(member.getDeletionLifecycleState()));
  }

  /** On record for every one of the centres, and nothing on record says otherwise. */
  private boolean wereCentresOf(Long ownTenant, Collection<Long> centres) {
    var tenantsByCentre =
        deletionLog
            .findByTargetTypeAndTargetIdIn(
                DeletionAuditTargetType.AGENCY, centres.stream().map(String::valueOf).toList())
            .stream()
            .filter(entry -> Objects.nonNull(entry.getTenantId()))
            .collect(
                Collectors.groupingBy(
                    DeletionAuditLog::getTargetId,
                    Collectors.mapping(DeletionAuditLog::getTenantId, Collectors.toSet())));
    return centres.stream()
        .map(String::valueOf)
        .allMatch(centre -> Set.of(ownTenant).equals(tenantsByCentre.get(centre)));
  }
}
