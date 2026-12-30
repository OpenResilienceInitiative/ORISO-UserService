package de.caritas.cob.userservice.api.service.matrixrtc;

import de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings;
import de.caritas.cob.userservice.api.service.agency.EffectiveAgencySettingsLookup;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Frank, 21 Dec 2026 (#1951 follow-up): in a digital group appointment whose advice seekers come
 * from several agencies (Beratungsstellen), the strictest call setting of all involved agencies
 * applies. Each call option is the AND over the agencies: one agency that switched audio or video
 * off in group chats switches it off for everyone in the room. Mixed groups stay allowed.
 *
 * <p>It narrows what {@link MatrixRtcCallPolicyService} granted from the Träger settings, it never
 * widens it. The switches read are the ones the counselling app reads for a group chat ({@code
 * callFeatureGates.ts}): the master switch, the audio or video master and the group switch. A
 * switch nobody set is on, as for the Träger.
 *
 * <p>An agency whose settings cannot be read (not served, refused, another Träger's, outage,
 * unreadable answer) closes every option: a gate that must not allow on doubt. The log carries a
 * reason code, the Träger and the class of the failure only: no room, person or agency.
 *
 * <p>Nothing is cached: each agency is asked once per call-policy request, in the conversation's
 * Träger, so an admin's change applies to the next person who joins the call. Asking stops as soon
 * as every option is off.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AgencyCallGate {

  private final @NonNull EffectiveAgencySettingsLookup agencySettings;

  /**
   * @param granted what the Träger settings allow so far
   * @param tenantId the Träger of the room
   * @param agencyIds the involved agencies; null or empty leaves {@code granted} as it is
   * @return {@code granted} with every option off that one of the agencies switched off
   */
  public CallMediaPolicy narrow(CallMediaPolicy granted, Long tenantId, Set<Long> agencyIds) {
    if (agencyIds == null || agencyIds.isEmpty()) return granted;
    if (!granted.audioAllowed() && !granted.videoAllowed()) return granted;
    boolean audio = granted.audioAllowed();
    boolean video = granted.videoAllowed();
    for (Long agencyId : agencyIds) {
      if (!audio && !video) break;
      var settings = read(agencyId, tenantId);
      if (settings.isEmpty()) {
        return CallMediaPolicy.denied();
      }
      audio &= audioOn(settings.get());
      video &= videoOn(settings.get());
    }
    if (audio != granted.audioAllowed() || video != granted.videoAllowed()) {
      log.info(
          "Call policy narrowed: reason={}, tenant={}, audio={}, video={}",
          CallPolicyDenialReason.AGENCY_CALLS_DISABLED,
          tenantId,
          audio,
          video);
    }
    return new CallMediaPolicy(audio, video);
  }

  private Optional<Settings> read(Long agencyId, Long tenantId) {
    var answer = new AtomicReference<Optional<Settings>>(Optional.empty());
    String failure = "NOT_SERVED";
    try {
      TenantContext.runIn(
          tenantId, () -> answer.set(agencySettings.findEffectiveSettings(agencyId, tenantId)));
    } catch (RuntimeException unreadable) {
      // Only the class: the message may name the agency or carry a downstream body.
      failure = unreadable.getClass().getSimpleName();
      answer.set(Optional.empty());
    }
    if (answer.get() == null || answer.get().isEmpty()) {
      log.warn(
          "Call policy denied: reason={}, tenant={}, cause={}",
          CallPolicyDenialReason.AGENCY_SETTINGS_UNAVAILABLE,
          tenantId,
          failure);
      return Optional.empty();
    }
    return answer.get();
  }

  private static boolean audioOn(Settings settings) {
    return on(settings.getFeatureCallsEnabled())
        && on(settings.getFeatureAudioCallsEnabled())
        && on(settings.getFeatureAudioCallsGroupChatsEnabled());
  }

  private static boolean videoOn(Settings settings) {
    return on(settings.getFeatureCallsEnabled())
        && on(settings.getFeatureVideoCallsEnabled())
        && on(settings.getFeatureVideoCallsGroupChatsEnabled());
  }

  private static boolean on(Boolean value) {
    return !Boolean.FALSE.equals(value);
  }
}
