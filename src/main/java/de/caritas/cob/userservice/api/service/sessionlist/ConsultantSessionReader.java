package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.helper.BatchLookup.inBatches;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantSessionCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantSessionListRepository;
import de.caritas.cob.userservice.api.service.chat.CrossTraegerNames;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The read side of the active and team lists. Admission is checked before pagination and again
 * before returning details. No database transaction spans calls to Matrix or the topic service.
 */
@Service
@RequiredArgsConstructor
public class ConsultantSessionReader {

  enum View {
    PERSONAL,
    TEAM;

    Set<SessionStatus> statuses() {
      return this == TEAM ? Set.of(IN_PROGRESS) : Set.of(IN_PROGRESS, DONE);
    }
  }

  private final ConsultantSessionListRepository sessions;
  private final MembersOnlyChatAccess membersOnly;
  private final CrossTraegerNames names;

  @Transactional(readOnly = true)
  public List<ConsultantSessionCandidate> candidates(Consultant viewer, View view) {
    var id = viewer.getId();
    var statuses = view.statuses();
    var rows = new LinkedHashMap<Long, ConsultantSessionCandidate>();
    if (view == View.TEAM) {
      if (viewer.getConsultantAgencies() == null) {
        return List.of();
      }
      sessions.team(id, statuses, agencies(viewer)).forEach(row -> rows.put(row.getId(), row));
      sessions.participating(id).forEach(row -> rows.putIfAbsent(row.getId(), row));
    } else {
      sessions.assigned(id, statuses).forEach(row -> rows.put(row.getId(), row));
      // #774: a guest keeps their tenant after their anonymous live chat was accepted.
      if (!TenantContext.isTechnicalOrSuperAdminContext()) {
        TenantContext.supplyAcrossTenants(() -> sessions.acceptedLiveChats(id, statuses)).stream()
            .filter(row -> id.equals(row.getConsultantId()))
            .forEach(row -> rows.putIfAbsent(row.getId(), row));
      }
    }
    sessions.supervised(id, statuses).forEach(row -> rows.putIfAbsent(row.getId(), row));
    var excluded = membersOnly.excludedSessionIds(rows.values(), viewer);
    rows.keySet().removeAll(excluded);
    return List.copyOf(rows.values());
  }

  @Transactional(readOnly = true)
  public Map<Long, ConsultantSessionResponseDTO> page(
      Consultant viewer, View view, List<Long> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    var selected =
        inBatches(
                ids.stream(),
                batch ->
                    view == View.TEAM
                        ? sessions.teamPage(
                            viewer.getId(), view.statuses(), agencies(viewer), batch)
                        : personalPage(viewer, batch))
            .toList();
    var excluded = membersOnly.excludedSessionIds(selected, viewer);
    var mapper = new SessionMapper(names.shownFor(selected));
    return selected.stream()
        .filter(row -> !excluded.contains(row.getId()))
        .collect(Collectors.toMap(Session::getId, mapper::toConsultantSessionDto));
  }

  private List<Session> personalPage(Consultant viewer, List<Long> ids) {
    var id = viewer.getId();
    var statuses = View.PERSONAL.statuses();
    var local = sessions.personalPage(id, statuses, ids);
    if (TenantContext.isTechnicalOrSuperAdminContext() || local.size() == ids.size()) {
      return local;
    }

    var found = local.stream().map(Session::getId).collect(Collectors.toSet());
    var missing = ids.stream().filter(key -> !found.contains(key)).toList();
    var result = new ArrayList<>(local);
    TenantContext.supplyAcrossTenants(() -> sessions.acceptedLiveChatPage(id, statuses, missing))
        .stream()
        .filter(
            session ->
                session.isAdvisedBy(id)
                    && session.getRegistrationType() == Session.RegistrationType.ANONYMOUS)
        .forEach(result::add);
    return result;
  }

  public static Set<Long> agencies(Consultant viewer) {
    if (viewer.getConsultantAgencies() == null) {
      return Set.of();
    }
    return viewer.getConsultantAgencies().stream()
        .map(ConsultantAgency::getAgencyId)
        .collect(Collectors.toSet());
  }
}
