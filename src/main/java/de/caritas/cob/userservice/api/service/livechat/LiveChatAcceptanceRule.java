package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatAcceptBlockedReasonDTO;
import de.caritas.cob.userservice.api.service.legal.CentreLegalTextsPolicy;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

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
 */
public record LiveChatAcceptanceRule(List<AgencyDTO> open, LiveChatAcceptBlockedReasonDTO blocked) {

  /**
   * @param centres the counsellor's own centres, as far as AgencyService knows them
   * @param guestTenantId the Träger the guest came through, or {@code null} when not known
   * @param ownTenantId the counsellor's own Träger
   * @param agreementRefused whether the AVV of a Träger certainly refuses new counselling; what
   *     cannot be read is not a refusal here, acceptance checks the chosen Träger once more
   */
  public static LiveChatAcceptanceRule of(
      Collection<AgencyDTO> centres,
      Long topicId,
      Long guestTenantId,
      Long ownTenantId,
      Predicate<Long> agreementRefused) {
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
    /* The choice must be deterministic so the same accept always yields the same consent text:
    prefer a centre in the guest's own tenant (its legal texts belong to the platform the guest
    came through), then the lowest id (the oldest, stable pairing). */
    var open =
        released.stream()
            .filter(centre -> !agreementRefused.test(centre.getTenantId()))
            .sorted(
                Comparator.comparing(
                        (AgencyDTO centre) -> !Objects.equals(centre.getTenantId(), guestTenantId))
                    .thenComparing(AgencyDTO::getId))
            .toList();
    if (!open.isEmpty()) {
      return new LiveChatAcceptanceRule(open, null);
    }
    var reason = released.isEmpty() ? reason(known, offering, active) : null;
    if (reason == null && (!released.isEmpty() || agreementRefused.test(ownTenantId))) {
      reason = LiveChatAcceptBlockedReasonDTO.DPA_NEW_COUNSELLING_NOT_ALLOWED;
    }
    return new LiveChatAcceptanceRule(open, reason);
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
