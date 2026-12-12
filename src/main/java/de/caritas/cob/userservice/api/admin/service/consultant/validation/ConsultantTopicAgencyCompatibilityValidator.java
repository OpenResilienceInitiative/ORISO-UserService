package de.caritas.cob.userservice.api.admin.service.consultant.validation;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAgencyTopicsDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Validates that directly assigned consultant topics are covered by tenant agencies. */
@Service
@RequiredArgsConstructor
public class ConsultantTopicAgencyCompatibilityValidator {

  private final @NonNull AgencyService agencyService;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ConsultantAgencyRepository consultantAgencyRepository;
  private final @NonNull ConsultantTopicRepository consultantTopicRepository;

  /**
   * @return the topics per selected centre (#1264): each topic is stored for every selected centre
   *     that offers it
   */
  public Map<Long, Set<Long>> validateGrantTopicsAgainstSelectedAgencies(
      Collection<Long> topicIds, Collection<Long> agencyIds, Long tenantId) {
    var agencies =
        validateTopicsCoveredByAgencies(
            topicIds, agencyIds, tenantId, Change.assignment(null, List.of(), List.of()));
    return distributeOverOfferingAgencies(topicIds, agencies);
  }

  public void validateTopicUpdateAgainstAssignedAgencies(
      String consultantId, Collection<Long> topicIds, Long tenantId) {
    validateTopicsCoveredByAgencies(
        topicIds, assignedAgencyIdsOf(consultantId), tenantId, Change.TOPICS_ONLY);
  }

  /**
   * Validates an admin topic update and returns the target topics per counselling centre (#1264),
   * or {@code null} when the request leaves topics untouched.
   *
   * <p>{@code topicsByAgency} wins when it is non-empty: each centre must be assigned to the
   * consultant and must offer every topic listed for it. Otherwise the flat {@code topicIds} are
   * stored for every assigned centre that offers them, so existing clients keep their behaviour.
   */
  public Map<Long, Set<Long>> resolveTopicUpdate(
      String consultantId,
      Collection<Long> topicIds,
      List<ConsultantAgencyTopicsDTO> topicsByAgency,
      Long tenantId) {
    var assignedAgencyIds = assignedAgencyIdsOf(consultantId);
    // The generated DTO defaults an absent list to [], so an empty list counts as "not sent".
    if (topicsByAgency != null && !topicsByAgency.isEmpty()) {
      return resolvePerAgency(topicsByAgency, assignedAgencyIds, tenantId);
    }
    var agencies =
        validateTopicsCoveredByAgencies(topicIds, assignedAgencyIds, tenantId, Change.TOPICS_ONLY);
    if (topicIds == null) {
      return null;
    }
    return distributeOverOfferingAgencies(topicIds, agencies);
  }

  private Map<Long, Set<Long>> distributeOverOfferingAgencies(
      Collection<Long> topicIds, List<AgencyDTO> agencies) {
    var selectedTopicIds = Set.copyOf(normalizedIds(topicIds));
    Map<Long, Set<Long>> target = new TreeMap<>();
    agencies.forEach(
        agency -> {
          var offered = agency.getTopicIds() == null ? List.<Long>of() : agency.getTopicIds();
          var topics =
              offered.stream()
                  .filter(selectedTopicIds::contains)
                  .collect(Collectors.toCollection(TreeSet::new));
          if (!topics.isEmpty()) {
            target.put(agency.getId(), topics);
          }
        });
    return target;
  }

  private Map<Long, Set<Long>> resolvePerAgency(
      List<ConsultantAgencyTopicsDTO> topicsByAgency, List<Long> assignedAgencyIds, Long tenantId) {
    Map<Long, Set<Long>> target = new TreeMap<>();
    for (var entry : topicsByAgency) {
      if (entry == null || entry.getAgencyId() == null) {
        throw new BadRequestException("topicsByAgency entries need an agencyId");
      }
      target
          .computeIfAbsent(entry.getAgencyId(), id -> new TreeSet<>())
          .addAll(normalizedIds(entry.getTopicIds()));
    }
    var unassigned =
        target.keySet().stream().filter(id -> !assignedAgencyIds.contains(id)).toList();
    if (!unassigned.isEmpty()) {
      throw new BadRequestException(
          String.format("Agency ids %s are not assigned to the consultant", unassigned));
    }
    if (target.isEmpty()) {
      return target;
    }
    var agencyIds = List.copyOf(target.keySet());
    var agencies = agenciesFor(agencyIds);
    assertAllSelectedAgenciesResolved(agencyIds, agencies);
    assertAgenciesBelongToTenant(agencies, tenantId, Change.TOPICS_ONLY);
    agencies.forEach(
        agency -> {
          var offered = agency.getTopicIds() == null ? List.<Long>of() : agency.getTopicIds();
          var uncovered =
              target.get(agency.getId()).stream().filter(id -> !offered.contains(id)).toList();
          if (!uncovered.isEmpty()) {
            throw new TopicsNotCoveredException(
                String.format(
                    "Consultant topic ids %s are not offered by agency %s (coverage: %s)",
                    uncovered, agency.getId(), offered));
          }
        });
    target.values().removeIf(Set::isEmpty);
    return target;
  }

  public void validateCurrentTopicsAgainstSelectedAgencies(
      String consultantId, Collection<Long> selectedAgencyIds) {
    Consultant consultant = retrieveConsultant(consultantId);
    validateTopicsCoveredByAgencies(
        consultantTopicRepository.findTopicIdsByConsultantId(consultantId),
        selectedAgencyIds,
        consultant.getTenantId(),
        Change.assignment(consultantId, assignedAgencyIdsOf(consultantId), List.of()));
  }

  public void validateCurrentTopicsAgainstAssignedAndAdditionalAgency(
      String consultantId, Long agencyId, Long tenantId) {
    validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
        consultantId, List.of(agencyId), tenantId);
  }

  public void validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
      String consultantId, Collection<Long> additionalAgencyIds, Long tenantId) {
    validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
        consultantId, additionalAgencyIds, tenantId, List.of());
  }

  /**
   * Like {@link #validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(String, Collection,
   * Long)}, for a request that marked some of the counsellor's centres deleted before it adds new
   * ones (the admin's PUT of the complete centre set).
   *
   * @param agencyIdsHeldBeforeRequest the centres the counsellor held before the request started;
   *     their Träger count as held for a counsellor without a Träger (ORISO-UserService#1420)
   */
  public void validateCurrentTopicsAgainstAssignedAndAdditionalAgencies(
      String consultantId,
      Collection<Long> additionalAgencyIds,
      Long tenantId,
      Collection<Long> agencyIdsHeldBeforeRequest) {
    var assignedAgencyIds = assignedAgencyIdsOf(consultantId);
    var coveredAgencyIds = new ArrayList<>(assignedAgencyIds);
    coveredAgencyIds.addAll(normalizedIds(additionalAgencyIds));
    validateTopicsCoveredByAgencies(
        consultantTopicRepository.findTopicIdsByConsultantId(consultantId),
        coveredAgencyIds,
        tenantId,
        Change.assignment(
            consultantId, assignedAgencyIds, normalizedIds(agencyIdsHeldBeforeRequest)));
  }

  private List<AgencyDTO> validateTopicsCoveredByAgencies(
      Collection<Long> topicIds, Collection<Long> agencyIds, Long tenantId, Change change) {
    var selectedTopicIds = normalizedIds(topicIds);
    var selectedAgencyIds = normalizedIds(agencyIds);
    if (selectedAgencyIds.isEmpty()) {
      if (selectedTopicIds.isEmpty()) {
        return List.of();
      }
      throw new TopicsNotCoveredException(
          String.format(
              "Consultant topic ids %s are not covered by any selected agency", selectedTopicIds));
    }

    var agencies = agenciesFor(selectedAgencyIds);
    assertAllSelectedAgenciesResolved(selectedAgencyIds, agencies);
    assertAgenciesBelongToTenant(agencies, tenantId, change);

    if (selectedTopicIds.isEmpty()) {
      return agencies;
    }

    // Offline agencies count towards topic coverage on purpose: a freshly created agency is
    // offline until it has an assigned consultant, so filtering them out here would make it
    // impossible to ever assign the first consultant to a new agency (bootstrap deadlock).
    var coveredTopicIds =
        agencies.stream()
            .map(AgencyDTO::getTopicIds)
            .filter(Objects::nonNull)
            .flatMap(Collection::stream)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());

    var uncoveredTopicIds =
        selectedTopicIds.stream()
            .filter(topicId -> !coveredTopicIds.contains(topicId))
            .collect(Collectors.toList());

    if (!uncoveredTopicIds.isEmpty()) {
      throw new TopicsNotCoveredException(
          String.format(
              "Consultant topic ids %s are not covered by selected/assigned agencies %s (coverage: %s)",
              uncoveredTopicIds, selectedAgencyIds, describeCoverage(agencies)));
    }
    return agencies;
  }

  /**
   * Renders {@code agencyId=[coveredTopicIds]} pairs so a rejection tells the admin which agency
   * was actually evaluated and what it covers, instead of only listing the agency ids.
   */
  private String describeCoverage(List<AgencyDTO> agencies) {
    return agencies.stream()
        .map(
            agency ->
                String.format(
                    "%s=%s",
                    agency.getId(),
                    agency.getTopicIds() == null ? List.of() : agency.getTopicIds()))
        .collect(Collectors.joining(", ", "{", "}"));
  }

  private List<Long> assignedAgencyIdsOf(String consultantId) {
    return consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(consultantId).stream()
        .map(ConsultantAgency::getAgencyId)
        .collect(Collectors.toList());
  }

  private Consultant retrieveConsultant(String consultantId) {
    return consultantRepository
        .findByIdAndDeleteDateIsNull(consultantId)
        .orElseThrow(
            () ->
                new BadRequestException(
                    String.format("Consultant with id %s does not exist", consultantId)));
  }

  /**
   * Reads the agencies uncached on purpose. Topic coverage lives in the AgencyService and is edited
   * there (add a topic to an existing agency), while the userservice caches agencies in {@code
   * agencyCache} for three hours with no cross-service invalidation. Serving this validation from
   * that cache rejects topics the agency already covers until the entry expires.
   */
  private List<AgencyDTO> agenciesFor(List<Long> selectedAgencyIds) {
    var agencies = agencyService.getAgenciesWithoutCaching(selectedAgencyIds);
    if (agencies == null) {
      return Collections.emptyList();
    }
    return agencies.stream().filter(Objects::nonNull).collect(Collectors.toList());
  }

  private void assertAllSelectedAgenciesResolved(
      List<Long> selectedAgencyIds, List<AgencyDTO> agencies) {
    Set<Long> resolvedAgencyIds =
        agencies.stream()
            .map(AgencyDTO::getId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    var missingAgencyIds =
        selectedAgencyIds.stream()
            .filter(agencyId -> !resolvedAgencyIds.contains(agencyId))
            .collect(Collectors.toList());
    if (!missingAgencyIds.isEmpty()) {
      throw new UnknownAgencyException(
          String.format("Agency ids %s are not valid agencies", missingAgencyIds));
    }
  }

  private void assertAgenciesBelongToTenant(
      List<AgencyDTO> agencies, Long tenantId, Change change) {
    if (tenantId == null) {
      if (change.assignment()) {
        assertAgenciesBelongToOneTenant(agencies, change);
      }
      return;
    }
    var mismatchingAgencyIds =
        agencies.stream()
            .filter(agency -> !tenantId.equals(agency.getTenantId()))
            .map(AgencyDTO::getId)
            .collect(Collectors.toList());
    if (!mismatchingAgencyIds.isEmpty()) {
      throw new AgencyOutsideTenantException(
          String.format(
              "Selected agency ids %s do not belong to consultant tenant %s",
              mismatchingAgencyIds, tenantId));
    }
  }

  /**
   * ORISO-UserService#1420: a counsellor without a Träger (tenantId null) takes the Träger of the
   * centres they are assigned to, so an assignment must not leave them in centres of more than one
   * Träger. The consultant row is not changed. Centres without a tenant (a single-tenant
   * installation) do not count as a Träger, so such installations behave as before. A counsellor
   * who already sits in several Träger (data from before #1420) may still get centres of those
   * Träger; only a Träger they do not hold yet is refused.
   *
   * <p>The centres the counsellor held before this request marked some of them deleted ({@link
   * Change#agencyIdsHeldBeforeRequest()}) count as held too, but never mixed with the centres added
   * by this request, so a counsellor of one Träger cannot gain a second one.
   *
   * @param agencies the centres the counsellor would hold: the ones held plus the requested ones
   * @param change the counsellor and the centres they hold
   */
  private void assertAgenciesBelongToOneTenant(List<AgencyDTO> agencies, Change change) {
    var heldAgencyIds = change.heldAgencyIds();
    var agencyIdsHeldBeforeRequest = change.agencyIdsHeldBeforeRequest();
    var tenantIds = tenantIdsOf(agencies);
    if (tenantIds.size() <= 1) {
      assertNoTraegerOutsideThePastOnes(tenantIds, agencies, change);
      return;
    }
    var heldTenantIds =
        tenantIdsOf(
            agencies.stream().filter(agency -> heldAgencyIds.contains(agency.getId())).toList());
    if (heldTenantIds.containsAll(tenantIds)) {
      return;
    }
    if (tenantIdsOfCentres(agencies, agencyIdsHeldBeforeRequest).containsAll(tenantIds)) {
      return;
    }
    var agencyIds =
        agencies.stream()
            .filter(agency -> agency.getTenantId() != null)
            .map(AgencyDTO::getId)
            .sorted()
            .toList();
    throw new AgencyOutsideTenantException(
        String.format(
            "Agency ids %s belong to more than one Träger (tenant ids %s). A counsellor without"
                + " a Träger can only be assigned to counselling centres of one Träger.",
            agencyIds, tenantIds));
  }

  /**
   * Frank's decisions 5b (11 Dec) and A (12 Dec), ORISO-UserService#1420: a counsellor without
   * Träger who ever held a centre of a Träger cannot get a centre of another Träger afterwards, not
   * in one request (the admin's PUT of the complete centre set), not in two (remove A's centre,
   * then add B's), and not through the single add. It would bypass the Träger change (#1419) and
   * leave their open cases behind.
   *
   * <p>While the counsellor holds centres of a Träger (now or before this request), only those
   * Träger count. Otherwise the Träger of all their past centre relations count, the removed ones
   * included: removing a centre only stamps a delete date on the relation. Swaps inside a held or
   * past Träger stay allowed, as does the first Träger of a counsellor who held only centres
   * without a tenant. A centre AgencyService no longer knows has no Träger here.
   */
  private void assertNoTraegerOutsideThePastOnes(
      Set<Long> tenantIds, List<AgencyDTO> agencies, Change change) {
    if (tenantIds.isEmpty()) {
      return;
    }
    // The held centres are part of the past ones: no lookup when they cover the Träger already.
    var heldTenantIds =
        tenantIdsOf(
            agencies.stream()
                .filter(agency -> agency.getId() != null)
                .filter(agency -> change.heldAgencyIds().contains(agency.getId()))
                .toList());
    if (heldTenantIds.containsAll(tenantIds)) {
      return;
    }
    var currentAgencyIds = new TreeSet<Long>(normalizedIds(change.heldAgencyIds()));
    currentAgencyIds.addAll(normalizedIds(change.agencyIdsHeldBeforeRequest()));
    var pastTenantIds = tenantIdsOfCentres(agencies, currentAgencyIds);
    if (pastTenantIds.isEmpty()) {
      pastTenantIds = tenantIdsOfCentres(agencies, pastAgencyIdsOf(change));
    }
    if (pastTenantIds.isEmpty() || pastTenantIds.containsAll(tenantIds)) {
      return;
    }
    throw new AgencyOutsideTenantException(
        String.format(
            "A counsellor without a Träger who held counselling centres of Träger %s cannot get"
                + " a counselling centre of Träger %s, neither by replacing their centres nor by"
                + " removing and adding centres. A platform admin has to use the Träger change"
                + " instead (PUT /useradmin/consultants/{consultantId}/tenant).",
            pastTenantIds, tenantIds));
  }

  private Set<Long> pastAgencyIdsOf(Change change) {
    var pastAgencyIds = new TreeSet<Long>();
    if (change.consultantId() != null) {
      consultantAgencyRepository.findByConsultantId(change.consultantId()).stream()
          .map(ConsultantAgency::getAgencyId)
          .filter(Objects::nonNull)
          .forEach(pastAgencyIds::add);
    }
    return pastAgencyIds;
  }

  /**
   * Reads the Träger of the given centres, taking those already in {@code agencies} from there. The
   * others (centres removed from the counsellor) are read in one batch; when AgencyService does not
   * return all of them, the missing ones are read one by one: it answers a batch with one unknown
   * id with 404 for all of them, and an unknown centre must not hide the Träger of the others.
   */
  private Set<Long> tenantIdsOfCentres(List<AgencyDTO> agencies, Collection<Long> agencyIds) {
    if (agencyIds.isEmpty()) {
      return new TreeSet<>();
    }
    var listed =
        agencies.stream()
            .filter(agency -> agency.getId() != null)
            .filter(agency -> agencyIds.contains(agency.getId()))
            .toList();
    var tenantIds = tenantIdsOf(listed);
    var listedIds = listed.stream().map(AgencyDTO::getId).collect(Collectors.toSet());
    var notListed =
        normalizedIds(agencyIds).stream().filter(id -> !listedIds.contains(id)).sorted().toList();
    if (notListed.isEmpty()) {
      return tenantIds;
    }
    var found = agenciesFor(notListed);
    tenantIds.addAll(tenantIdsOf(found));
    var foundIds = found.stream().map(AgencyDTO::getId).collect(Collectors.toSet());
    notListed.stream()
        .filter(id -> !foundIds.contains(id))
        .map(agencyService::getAgencyWithoutCaching)
        .filter(Objects::nonNull)
        .map(AgencyDTO::getTenantId)
        .filter(Objects::nonNull)
        .forEach(tenantIds::add);
    return tenantIds;
  }

  private Set<Long> tenantIdsOf(List<AgencyDTO> agencies) {
    return agencies.stream()
        .map(AgencyDTO::getTenantId)
        .filter(Objects::nonNull)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /**
   * What a validation guards: a change of the counsellor's centres, with the centres they hold
   * already, or only a change of their topics.
   */
  private record Change(
      boolean assignment,
      String consultantId,
      Collection<Long> heldAgencyIds,
      Collection<Long> agencyIdsHeldBeforeRequest) {

    private static final Change TOPICS_ONLY = new Change(false, null, List.of(), List.of());

    /**
     * @param consultantId the counsellor, whose past centres are read; {@code null} for the checks
     *     of {@link #validateGrantTopicsAgainstSelectedAgencies}, which run before the centres are
     *     created: the creation itself validates again with the counsellor's id
     */
    private static Change assignment(
        String consultantId,
        Collection<Long> heldAgencyIds,
        Collection<Long> agencyIdsHeldBeforeRequest) {
      return new Change(true, consultantId, heldAgencyIds, agencyIdsHeldBeforeRequest);
    }
  }

  private List<Long> normalizedIds(Collection<Long> ids) {
    if (ids == null) {
      return Collections.emptyList();
    }
    return ids.stream().filter(Objects::nonNull).distinct().collect(Collectors.toList());
  }
}
