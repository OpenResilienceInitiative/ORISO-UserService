package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO;
import de.caritas.cob.userservice.api.service.legal.CentreLegalTextsPolicy;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ORISO-Frontend#3138: which of a counsellor's own centres may take a live chat on a topic, and why
 * none may. The same rule decides whether the chat shows as open and whether "Accept" succeeds.
 *
 * <p>A centre takes the chat when it is active, offers the topic, has published its legal texts for
 * it and its Träger may start new counselling (AVV). One such centre is enough. A counsellor whose
 * active centres do not offer the topic at all accepts without a centre, as before; then the AVV of
 * the counsellor's own Träger decides.
 *
 * @param open the centres that may take the chat, in the order acceptance prefers them
 * @param blocked why no centre may, or {@code null} when the counsellor's centres do not object
 * @param undecided no known centre may, but AgencyService left out one of the counsellor's centres,
 *     which might be a released or a blocked one: neither a refusal nor a permission
 */
public record LiveChatAcceptanceRule(
    List<AgencyDTO> open, LiveChatAcceptBlockedReasonDTO blocked, boolean undecided) {

  /**
   * @param centreIds every centre the counsellor belongs to
   * @param centres what AgencyService answered for them
   * @param guestTenantId the Träger the guest came through, or {@code null} when not known
   * @param ownTenantId the counsellor's own Träger
   * @param agreement whether the AVV of a Träger allows new counselling, {@code null} when it
   *     cannot be read; that is no refusal here, but a centre certainly allowed is preferred, and
   *     acceptance checks the chosen Träger once more
   */
  public static LiveChatAcceptanceRule of(
      Collection<Long> centreIds,
      Collection<AgencyDTO> centres,
      Long topicId,
      Long guestTenantId,
      Long ownTenantId,
      Function<Long, Boolean> agreement) {
    var known =
        centres == null
            ? List.<AgencyDTO>of()
            : centres.stream().filter(centre -> centre != null && centre.getId() != null).toList();
    var offering = known.stream().filter(centre -> offers(centre, topicId)).toList();
    var active = offering.stream().filter(centre -> !isInactive(centre)).toList();
    var released =
        active.stream()
            .filter(centre -> !CentreLegalTextsPolicy.isBlocked(centre, topicId))
            .toList();
    Map<Long, Optional<Boolean>> agreements = new HashMap<>();
    // Each Träger is asked once per decision.
    Function<AgencyDTO, Boolean> agreementOf =
        centre ->
            agreements
                .computeIfAbsent(
                    centre.getTenantId(), id -> Optional.ofNullable(agreement.apply(id)))
                .orElse(null);
    /* The choice must be deterministic so the same accept always yields the same consent text:
    after a certain agreement prefer a centre in the guest's own tenant (its legal texts belong to the platform the guest
    came through), then the lowest id (the oldest, stable pairing). */
    var open =
        released.stream()
            .filter(centre -> !Boolean.FALSE.equals(agreementOf.apply(centre)))
            .sorted(
                Comparator.comparing(
                        (AgencyDTO centre) -> !Boolean.TRUE.equals(agreementOf.apply(centre)))
                    .thenComparing(centre -> !Objects.equals(centre.getTenantId(), guestTenantId))
                    .thenComparing(AgencyDTO::getId))
            .toList();
    if (!open.isEmpty()) {
      return new LiveChatAcceptanceRule(open, null, false);
    }
    var knownIds = known.stream().map(AgencyDTO::getId).collect(Collectors.toSet());
    if (!knownIds.containsAll(centreIds)) {
      return new LiveChatAcceptanceRule(open, null, true);
    }
    var reason = released.isEmpty() ? reason(known, offering, active) : null;
    if (reason == null
        && (!released.isEmpty() || Boolean.FALSE.equals(agreement.apply(ownTenantId)))) {
      reason = LiveChatAcceptBlockedReasonDTO.DPA_NEW_COUNSELLING_NOT_ALLOWED;
    }
    return new LiveChatAcceptanceRule(open, reason, false);
  }

  private static LiveChatAcceptBlockedReasonDTO reason(
      List<AgencyDTO> known, List<AgencyDTO> offering, List<AgencyDTO> active) {
    if (!active.isEmpty()) {
      return LiveChatAcceptBlockedReasonDTO.CENTRE_LEGAL_TEXTS_MISSING;
    }
    var allInactive =
        !known.isEmpty() && known.stream().allMatch(LiveChatAcceptanceRule::isInactive);
    return !offering.isEmpty() || allInactive
        ? LiveChatAcceptBlockedReasonDTO.CENTRE_INACTIVE
        : null;
  }

  private static boolean isInactive(AgencyDTO centre) {
    return Boolean.TRUE.equals(centre.getOffline());
  }

  private static boolean offers(AgencyDTO centre, Long topicId) {
    return centre.getTopicIds() != null && centre.getTopicIds().contains(topicId);
  }
}
