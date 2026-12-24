package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ORISO-Frontend#3138: counselling centres read afresh, telling a centre that cannot be read right
 * now from one that no longer exists.
 *
 * <p>AgencyService leaves both out of an answer about several centres. It fails only when no asked
 * centre can be answered and at least one of them is unreadable. So the missing ones are asked
 * again without the others: an empty answer means they are gone for good, as with an assignment
 * left over from a deleted centre (#86), and must not hold up anything.
 *
 * @param known the centres by id
 * @param unreadable the centres that exist or may exist but could not be read
 */
public record LiveChatCentres(Map<Long, AgencyDTO> known, Set<Long> unreadable) {

  /** Fails when AgencyService cannot answer at all. */
  public static LiveChatCentres read(AgencyService agencyService, Collection<Long> centreIds) {
    var known = new HashMap<Long, AgencyDTO>();
    var unreadable = new HashSet<Long>();
    var missing = sorted(centreIds);
    var answered = !missing.isEmpty() && add(agencyService, missing, known);
    missing = without(missing, known);
    // Nothing answered at all means every centre asked for is gone.
    while (answered && !missing.isEmpty()) {
      try {
        answered = add(agencyService, missing, known);
        missing = without(missing, known);
      } catch (RuntimeException failure) {
        readAlone(agencyService, missing, known, unreadable);
        break;
      }
    }
    return new LiveChatCentres(known, unreadable);
  }

  /** Whether none of these centres was unreadable. */
  boolean complete(Collection<Long> centreIds) {
    return centreIds.stream().noneMatch(unreadable::contains);
  }

  /** The known ones of these centres. */
  List<AgencyDTO> of(Collection<Long> centreIds) {
    return centreIds.stream().map(known::get).filter(Objects::nonNull).toList();
  }

  private static void readAlone(
      AgencyService agencyService,
      List<Long> missing,
      Map<Long, AgencyDTO> known,
      Set<Long> unreadable) {
    if (missing.size() == 1) {
      unreadable.addAll(missing);
      return;
    }
    for (var id : missing) {
      try {
        add(agencyService, List.of(id), known);
      } catch (RuntimeException failure) {
        unreadable.add(id);
      }
    }
  }

  private static boolean add(
      AgencyService agencyService, List<Long> centreIds, Map<Long, AgencyDTO> known) {
    var answer = agencyService.getAgenciesWithoutCaching(centreIds);
    if (answer == null) {
      throw new IllegalStateException("AgencyService gave no answer");
    }
    var before = known.size();
    answer.stream()
        .filter(centre -> centre != null && centreIds.contains(centre.getId()))
        .forEach(centre -> known.put(centre.getId(), centre));
    return known.size() > before;
  }

  private static List<Long> without(List<Long> centreIds, Map<Long, AgencyDTO> known) {
    return centreIds.stream().filter(id -> !known.containsKey(id)).toList();
  }

  private static List<Long> sorted(Collection<Long> centreIds) {
    return centreIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
  }
}
