package de.caritas.cob.userservice.api.service.matrixrtc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.service.agency.EffectiveAgencySettingsLookup;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

/**
 * Frank, 21 Dec 2026 (#1951 follow-up): in a group appointment whose advice seekers come from
 * several agencies, the strictest call setting of all involved agencies applies. Each option is the
 * AND over the agencies; an agency whose settings cannot be read closes every option.
 */
class AgencyCallGateTest {

  private static final long TENANT = 7L;
  private static final CallMediaPolicy BOTH = new CallMediaPolicy(true, true);

  private final EffectiveAgencySettingsLookup lookup = mock(EffectiveAgencySettingsLookup.class);
  private final AgencyCallGate gate = new AgencyCallGate(lookup);

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void narrow_Should_SwitchAnOptionOffForEveryone_When_OneOfTwoAgenciesHasItOff() {
    agency(100L, new Settings());
    agency(200L, new Settings().featureVideoCallsGroupChatsEnabled(false));

    assertThat(gate.narrow(BOTH, TENANT, Set.of(100L, 200L)))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void narrow_Should_CombineDifferentOptionsOfDifferentAgencies() {
    agency(100L, new Settings().featureAudioCallsEnabled(false));
    agency(200L, new Settings().featureVideoCallsEnabled(false));

    assertThat(gate.narrow(BOTH, TENANT, ordered(100L, 200L))).isEqualTo(CallMediaPolicy.denied());
  }

  @Test
  void narrow_Should_ApplyTheMasterSwitchOfAnyAgency() {
    agency(100L, new Settings());
    agency(200L, new Settings().featureCallsEnabled(false));

    assertThat(gate.narrow(BOTH, TENANT, ordered(100L, 200L))).isEqualTo(CallMediaPolicy.denied());
  }

  @Test
  void narrow_Should_KeepEveryOption_When_AllAgenciesHaveItOn() {
    agency(
        100L,
        new Settings()
            .featureCallsEnabled(true)
            .featureAudioCallsEnabled(true)
            .featureAudioCallsGroupChatsEnabled(true)
            .featureVideoCallsEnabled(true)
            .featureVideoCallsGroupChatsEnabled(true));
    agency(200L, new Settings());

    assertThat(gate.narrow(BOTH, TENANT, ordered(100L, 200L))).isEqualTo(BOTH);
  }

  @Test
  void narrow_Should_ReadOnlyTheGroupSwitches() {
    agency(
        100L,
        new Settings()
            .featureAudioCallsOneOnOneChatsEnabled(false)
            .featureVideoCallsAnonymousChatsEnabled(false)
            .featureVideoCallsSupervisionChatsEnabled(false));

    assertThat(gate.narrow(BOTH, TENANT, Set.of(100L))).isEqualTo(BOTH);
  }

  @Test
  void narrow_Should_FollowTheOneAgency_When_OnlyOneIsInvolved() {
    agency(100L, new Settings().featureAudioCallsGroupChatsEnabled(false));

    assertThat(gate.narrow(BOTH, TENANT, Set.of(100L))).isEqualTo(new CallMediaPolicy(false, true));
  }

  @Test
  void narrow_Should_NeverWidenWhatWasGranted() {
    agency(100L, new Settings());

    assertThat(gate.narrow(new CallMediaPolicy(true, false), TENANT, Set.of(100L)))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void narrow_Should_CloseEveryOption_When_AnAgencyIsNotServed() {
    agency(100L, new Settings());
    when(lookup.findEffectiveSettings(200L, TENANT)).thenReturn(Optional.empty());

    assertUnreadableClosesTheCall();
  }

  @Test
  void narrow_Should_CloseEveryOption_When_AnAgencyIsRefused() {
    agency(100L, new Settings());
    when(lookup.findEffectiveSettings(200L, TENANT))
        .thenThrow(new ForbiddenException("agency of another tenant 200"));

    assertUnreadableClosesTheCall();
  }

  @Test
  void narrow_Should_CloseEveryOption_When_TheAgencyServiceIsDown() {
    agency(100L, new Settings());
    when(lookup.findEffectiveSettings(200L, TENANT))
        .thenThrow(new ResourceAccessException("timeout reading agency 200"));

    assertUnreadableClosesTheCall();
  }

  @Test
  void narrow_Should_CloseEveryOption_When_TheSettingsAreUnreadable() {
    agency(100L, new Settings());
    when(lookup.findEffectiveSettings(200L, TENANT))
        .thenThrow(new ServiceUnavailableException("unreadable agency 200"));

    assertUnreadableClosesTheCall();
  }

  @Test
  void narrow_Should_LeaveTheGrantAsItIs_When_NoAgencyIsInvolved() {
    assertThat(gate.narrow(BOTH, TENANT, Set.of())).isEqualTo(BOTH);
    assertThat(gate.narrow(BOTH, TENANT, null)).isEqualTo(BOTH);
    verifyNoInteractions(lookup);
  }

  @Test
  void narrow_Should_AskNobody_When_NothingIsGranted() {
    var refused = CallMediaPolicy.refused(CallMediaPolicy.CALL_START_REQUIRES_COUNSELLOR);

    assertThat(gate.narrow(refused, TENANT, Set.of(100L))).isSameAs(refused);
    verifyNoInteractions(lookup);
  }

  @Test
  void narrow_Should_StopAsking_Once_EveryOptionIsOff() {
    agency(100L, new Settings().featureCallsEnabled(false));
    agency(200L, new Settings());

    assertThat(gate.narrow(BOTH, TENANT, ordered(100L, 200L))).isEqualTo(CallMediaPolicy.denied());
    verify(lookup, never()).findEffectiveSettings(200L, TENANT);
  }

  @Test
  void narrow_Should_AskEachAgencyFreshOnEveryCall_InTheConversationsTraeger() {
    var tenants = new ArrayList<Long>();
    when(lookup.findEffectiveSettings(100L, TENANT))
        .thenAnswer(
            invocation -> {
              tenants.add(TenantContext.getCurrentTenant());
              return Optional.of(new Settings());
            });
    TenantContext.setCurrentTenant(0L);

    gate.narrow(BOTH, TENANT, Set.of(100L));
    gate.narrow(BOTH, TENANT, Set.of(100L));

    verify(lookup, times(2)).findEffectiveSettings(anyLong(), org.mockito.ArgumentMatchers.any());
    assertThat(tenants).containsExactly(TENANT, TENANT);
    assertThat(TenantContext.getCurrentTenant()).isZero();
  }

  private void assertUnreadableClosesTheCall() {
    try (var logs = LogbackCaptor.forClass(AgencyCallGate.class)) {
      assertThat(gate.narrow(BOTH, TENANT, ordered(100L, 200L)))
          .isEqualTo(CallMediaPolicy.denied());
      var warnings = logs.messages(Level.WARN);
      assertThat(warnings)
          .singleElement()
          .satisfies(
              message ->
                  assertThat(message)
                      .contains("AGENCY_SETTINGS_UNAVAILABLE")
                      .contains("tenant=" + TENANT)
                      .doesNotContain("200"));
    }
  }

  private void agency(Long id, Settings settings) {
    when(lookup.findEffectiveSettings(id, TENANT)).thenReturn(Optional.of(settings));
  }

  private static Set<Long> ordered(Long... ids) {
    return new LinkedHashSet<>(List.of(ids));
  }
}
