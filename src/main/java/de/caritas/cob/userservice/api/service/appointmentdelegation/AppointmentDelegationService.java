package de.caritas.cob.userservice.api.service.appointmentdelegation;

import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentDelegationRuleDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentDelegationRuleDTO.ModeEnum;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantAppointmentDelegation;
import de.caritas.cob.userservice.api.model.ConsultantAppointmentDelegation.Mode;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentDelegationRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * "Termine verwalten lassen" (ORISO-Frontend#2712, ADR-023): a counsellor decides, per counselling
 * centre, which colleagues may cancel or re-propose her appointments when she drops out. Without a
 * stored rule the whole centre may.
 */
@Service
@RequiredArgsConstructor
public class AppointmentDelegationService {

  private final ConsultantAppointmentDelegationRepository delegations;
  private final ConsultantAgencyRepository consultantAgencies;

  /**
   * The stored rules of the counsellor, empty when nothing is stored. Rules of centres she left are
   * left out, and so are colleagues who left the centre, so the app never sends back an id the save
   * would refuse.
   */
  @Transactional(readOnly = true)
  public Optional<List<AppointmentDelegationRuleDTO>> rulesOf(String consultantId) {
    var stored = delegations.findByConsultantId(consultantId);
    if (stored.isEmpty()) {
      return Optional.empty();
    }
    var ownAgencies = agenciesOf(consultantId);
    var rules =
        stored.stream()
            .filter(row -> ownAgencies.contains(row.getAgencyId()))
            .map(row -> toDto(row, colleaguesOf(row.getAgencyId())))
            .toList();
    return rules.isEmpty() ? Optional.empty() : Optional.of(rules);
  }

  /**
   * Replaces every rule of the counsellor. An agency must be one of hers, each id a counsellor of
   * that agency other than herself; anything else is refused as a whole and nothing changes.
   */
  @Transactional
  public void replace(String consultantId, List<AppointmentDelegationRuleDTO> rules) {
    var requested = rules == null ? List.<AppointmentDelegationRuleDTO>of() : rules;
    var ownAgencies = agenciesOf(consultantId);
    var seenAgencies = new HashSet<Long>();
    var colleaguesByAgency = new HashMap<Long, Set<String>>();
    var now = LocalDateTime.now();
    var rows = new ArrayList<ConsultantAppointmentDelegation>();
    for (var rule : requested) {
      if (rule == null || rule.getAgencyId() == null || rule.getMode() == null) {
        throw new BadRequestException("Each rule needs an agency and a mode.");
      }
      var agencyId = rule.getAgencyId();
      if (!seenAgencies.add(agencyId)) {
        throw new BadRequestException("Each agency takes one rule.");
      }
      if (!ownAgencies.contains(agencyId)) {
        throw new BadRequestException("The agency is not one of the counsellor's agencies.");
      }
      var colleagues =
          colleaguesByAgency.computeIfAbsent(agencyId, id -> colleaguesOf(id, consultantId));
      var excluded = checkedIds(rule.getExcludedConsultantIds(), colleagues);
      var selected = checkedIds(rule.getSelectedConsultantIds(), colleagues);
      rows.add(row(consultantId, agencyId, rule.getMode(), excluded, selected, now));
    }
    delegations.deleteByConsultantId(consultantId);
    delegations.saveAll(rows);
  }

  /**
   * Whether the colleague may cancel or re-propose the owner's appointments of a conversation of
   * this agency: she must be an active counsellor of the agency, and the owner's rule for it (the
   * whole centre when none is stored) must let her.
   */
  @Transactional(readOnly = true)
  public boolean mayManageAppointmentsOf(String ownerId, Long agencyId, String colleagueId) {
    if (ownerId == null
        || agencyId == null
        || colleagueId == null
        || Objects.equals(ownerId, colleagueId)) {
      return false;
    }
    if (!consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
        colleagueId, agencyId)) {
      return false;
    }
    return delegations
        .findByConsultantIdAndAgencyId(ownerId, agencyId)
        .map(rule -> rule.allows(colleagueId))
        .orElse(true);
  }

  private Set<Long> agenciesOf(String consultantId) {
    return consultantAgencies.findByConsultantIdAndDeleteDateIsNull(consultantId).stream()
        .map(ConsultantAgency::getAgencyId)
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
  }

  private Set<String> colleaguesOf(Long agencyId) {
    return new HashSet<>(consultantAgencies.findActiveConsultantIdsByAgencyId(agencyId));
  }

  private Set<String> colleaguesOf(Long agencyId, String withoutConsultantId) {
    var colleagues = colleaguesOf(agencyId);
    colleagues.remove(withoutConsultantId);
    return colleagues;
  }

  private static List<String> checkedIds(List<String> ids, Set<String> colleagues) {
    if (ids == null) {
      return new ArrayList<>();
    }
    var unique = new LinkedHashSet<String>();
    for (var id : ids) {
      if (id == null || !colleagues.contains(id)) {
        throw new BadRequestException("A consultant does not belong to the agency.");
      }
      unique.add(id);
    }
    return new ArrayList<>(unique);
  }

  private static ConsultantAppointmentDelegation row(
      String consultantId,
      Long agencyId,
      ModeEnum mode,
      List<String> excluded,
      List<String> selected,
      LocalDateTime now) {
    var row = new ConsultantAppointmentDelegation();
    row.setConsultantId(consultantId);
    row.setAgencyId(agencyId);
    row.setMode(Mode.valueOf(mode.getValue()));
    row.setExcludedConsultantIds(excluded);
    row.setSelectedConsultantIds(selected);
    row.setUpdateDate(now);
    return row;
  }

  private static AppointmentDelegationRuleDTO toDto(
      ConsultantAppointmentDelegation row, Set<String> colleagues) {
    return new AppointmentDelegationRuleDTO()
        .agencyId(row.getAgencyId())
        .mode(ModeEnum.fromValue(row.getMode().name()))
        .excludedConsultantIds(stillColleagues(row.getExcludedConsultantIds(), colleagues))
        .selectedConsultantIds(stillColleagues(row.getSelectedConsultantIds(), colleagues));
  }

  private static List<String> stillColleagues(List<String> ids, Set<String> colleagues) {
    return ids == null
        ? new ArrayList<>()
        : ids.stream().filter(colleagues::contains).collect(Collectors.toList());
  }
}
