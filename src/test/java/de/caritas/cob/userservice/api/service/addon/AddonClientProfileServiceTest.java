package de.caritas.cob.userservice.api.service.addon;

import static de.caritas.cob.userservice.api.model.SessionData.SessionDataType.REGISTRATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO.Topic;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionData;
import de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AddonClientProfileServiceTest {

  private static final String ASKER_ID = "8d3c3c2e-4a8e-4b8a-9f43-6c0a0c7d1f10";

  @Mock private SessionRepository sessionRepository;
  @Mock private TopicService topicService;

  private final UsernameTranscoder usernameTranscoder = new UsernameTranscoder();
  private AddonClientProfileService service;
  private Session session;

  @BeforeEach
  void setUp() {
    service = new AddonClientProfileService(sessionRepository, usernameTranscoder, topicService);
    var user = new User();
    user.setUserId(ASKER_ID);
    user.setUsername(usernameTranscoder.encodeUsername("ratsuchend-42"));
    user.setEmail("client@example.org");
    session = new Session();
    session.setId(16L);
    session.setUser(user);
    session.setTenantId(1L);
    session.setAgencyId(10L);
    session.setConsultingTypeId(1);
    session.setPostcode("12345");
    session.setMainTopicId(7L);
    session.setSessionData(new ArrayList<>());
    addData("age", "3");
    addData("state", "10");
    addData("displayName", "Sam");
    addData("addictiveDrugs", "0");
    when(sessionRepository.findById(16L)).thenReturn(Optional.of(session));
    when(topicService.getTopicNamesForTenant(1L))
        .thenReturn(Map.of(7L, new TopicDTO().id(7L).name("Alkohol")));
  }

  @Test
  void returnsTheFieldsOfTheCounsellorsClientProfile() {
    var profile = service.profileOf(ASKER_ID, 16L, 1L);

    assertThat(profile.sessionId()).isEqualTo(16L);
    assertThat(profile.username()).isEqualTo("ratsuchend-42");
    assertThat(profile.displayName()).isEqualTo("Sam");
    assertThat(profile.consultingType()).isEqualTo(1);
    assertThat(profile.topic()).isEqualTo(new Topic(7L, "Alkohol"));
    assertThat(profile.age()).isEqualTo("3");
    assertThat(profile.state()).isEqualTo("10");
  }

  @Test
  void showsThePostcodeOnlyForTheConsultingTypeWhoseProfileShowsIt() {
    assertThat(service.profileOf(ASKER_ID, 16L, 1L).postcode()).isNull();

    session.setConsultingTypeId(0);

    assertThat(service.profileOf(ASKER_ID, 16L, 1L).postcode()).isEqualTo("12345");
  }

  @Test
  void leavesOutEmptyRegistrationValues() {
    session.getSessionData().clear();
    addData("age", "null");
    addData("state", "");

    var profile = service.profileOf(ASKER_ID, 16L, 1L);

    assertThat(profile.age()).isNull();
    assertThat(profile.state()).isNull();
    assertThat(profile.displayName()).isNull();
  }

  @Test
  void keepsTheTopicIdWhenItsNameCannotBeRead() {
    when(topicService.getTopicNamesForTenant(anyLong()))
        .thenThrow(new IllegalStateException("down"));

    assertThat(service.profileOf(ASKER_ID, 16L, 1L).topic()).isEqualTo(new Topic(7L, null));
  }

  @Test
  void sessionWithoutTopicHasNoTopic() {
    session.setMainTopicId(null);

    assertThat(service.profileOf(ASKER_ID, 16L, 1L).topic()).isNull();
    verifyNoInteractions(topicService);
  }

  @Test
  void sessionOfAnotherClientIsNotFound() {
    assertThatThrownBy(() -> service.profileOf("someone-else", 16L, 1L))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void sessionInAnotherTenantIsNotFound() {
    assertThatThrownBy(() -> service.profileOf(ASKER_ID, 16L, 2L))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void legacySessionWithoutTenantBelongsToTenantOne() {
    session.setTenantId(null);

    assertThat(service.profileOf(ASKER_ID, 16L, 1L).sessionId()).isEqualTo(16L);
  }

  @Test
  void clientWithPendingDeletionIsNotFound() {
    session.getUser().setDeleteDate(LocalDateTime.now());

    assertThatThrownBy(() -> service.profileOf(ASKER_ID, 16L, 1L))
        .isInstanceOf(NotFoundException.class);
    verifyNoInteractions(topicService);
  }

  @Test
  void deletedDirectLinkGuestIsNotFound() {
    session.getUser().setTemporaryAccount(true);
    session
        .getUser()
        .setTemporaryAccountSnapshot(
            TemporaryAccountSnapshot.builder().deletedAt(LocalDateTime.now()).build());

    assertThatThrownBy(() -> service.profileOf(ASKER_ID, 16L, 1L))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void directLinkGuestWhoseDeletionStartedIsNotFound() {
    session.getUser().setTemporaryAccount(true);
    session
        .getUser()
        .setTemporaryAccountSnapshot(
            TemporaryAccountSnapshot.builder().deletionStartedAt(LocalDateTime.now()).build());

    assertThatThrownBy(() -> service.profileOf(ASKER_ID, 16L, 1L))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void activeDirectLinkGuestKeepsTheProfile() {
    session.getUser().setTemporaryAccount(true);
    session.getUser().setTemporaryAccountSnapshot(TemporaryAccountSnapshot.builder().build());

    assertThat(service.profileOf(ASKER_ID, 16L, 1L).sessionId()).isEqualTo(16L);
  }

  @Test
  void sessionWithPendingDeletionIsNotFound() {
    session.setDeleteDate(LocalDateTime.now());

    assertThatThrownBy(() -> service.profileOf(ASKER_ID, 16L, 1L))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void readsOnlyRegistrationDataEvenWhenAnotherTypeHasTheSameKey() {
    session.getSessionData().clear();
    // A row without the registration type (only REGISTRATION exists today) must not be read.
    var foreign = new SessionData();
    foreign.setSession(session);
    foreign.setKey("age");
    foreign.setValue("7");
    session.getSessionData().add(foreign);
    addData("age", "3");

    assertThat(service.profileOf(ASKER_ID, 16L, 1L).age()).isEqualTo("3");
  }

  @Test
  void unknownSessionIsNotFound() {
    when(sessionRepository.findById(99L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.profileOf(ASKER_ID, 99L, 1L))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void missingParametersAreBadRequests() {
    for (var call :
        List.<Runnable>of(
            () -> service.profileOf(null, 16L, 1L),
            () -> service.profileOf(" ", 16L, 1L),
            () -> service.profileOf(ASKER_ID, null, 1L),
            () -> service.profileOf(ASKER_ID, 16L, null),
            () -> service.profileOf(ASKER_ID, 16L, 0L))) {
      assertThatThrownBy(call::run).isInstanceOf(BadRequestException.class);
    }
  }

  private void addData(String key, String value) {
    session.getSessionData().add(new SessionData(session, REGISTRATION, key, value));
  }
}
