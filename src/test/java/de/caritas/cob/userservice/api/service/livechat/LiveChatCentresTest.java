package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LiveChatCentresTest {

  private final AgencyService agencyService = mock(AgencyService.class);
  private final Set<Long> existing = new HashSet<>();
  private final Set<Long> unreadable = new HashSet<>();

  /** Answers as AgencyService does: fails only when nothing is available and a policy failed. */
  @BeforeEach
  void answerLikeAgencyService() {
    when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenAnswer(
            call -> {
              List<Long> ids = call.getArgument(0);
              var available =
                  ids.stream()
                      .filter(existing::contains)
                      .map(id -> new AgencyDTO().id(id))
                      .toList();
              if (available.isEmpty() && ids.stream().anyMatch(unreadable::contains)) {
                throw new IllegalStateException("policy not readable");
              }
              return available;
            });
  }

  @Test
  void aFullAnswerNeedsOneCall() {
    existing.addAll(Set.of(1L, 2L));

    var centres = LiveChatCentres.read(agencyService, Set.of(1L, 2L));

    assertThat(centres.known()).containsOnlyKeys(1L, 2L);
    assertThat(centres.unreadable()).isEmpty();
    verify(agencyService, times(1)).getAgenciesWithoutCaching(anyList());
  }

  @Test
  void goneCentresAreNotUnreadableAndCostOneMoreCall() {
    existing.add(1L);

    var centres = LiveChatCentres.read(agencyService, Set.of(1L, 2L, 3L));

    assertThat(centres.known()).containsOnlyKeys(1L);
    assertThat(centres.unreadable()).isEmpty();
    verify(agencyService, times(2)).getAgenciesWithoutCaching(anyList());
  }

  @Test
  void aGoneCentreIsToldFromAnUnreadableOne() {
    existing.add(1L);
    unreadable.add(2L);

    var centres = LiveChatCentres.read(agencyService, Set.of(1L, 2L, 3L));

    assertThat(centres.unreadable()).containsExactly(2L);
    assertThat(centres.complete(Set.of(1L, 3L))).isTrue();
    assertThat(centres.complete(Set.of(1L, 2L))).isFalse();
  }

  @Test
  void whenEveryCentreIsGoneNothingIsKnownOrUnreadable() {
    var centres = LiveChatCentres.read(agencyService, Set.of(3L));

    assertThat(centres.known()).isEmpty();
    assertThat(centres.unreadable()).isEmpty();
    verify(agencyService, times(1)).getAgenciesWithoutCaching(anyList());
  }

  @Test
  void anOutageIsPassedOn() {
    unreadable.add(1L);

    assertThatThrownBy(() -> LiveChatCentres.read(agencyService, Set.of(1L, 3L)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void noCentresAskNothing() {
    assertThat(LiveChatCentres.read(agencyService, Set.of()).known()).isEmpty();
    verifyNoInteractions(agencyService);
  }
}
