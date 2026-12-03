package de.caritas.cob.userservice.api.port.out;

import static com.neovisionaries.i18n.LanguageCode.de;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_ID_OFFENDER;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.testConfig.ConsultingTypeManagerTestConfig;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

/**
 * One time for a guest who is no longer on the waiting page (Staging demo, Dec 2026): after a few
 * seconds without a sign of life the guest is asleep, a counsellor takes the next awake guest, and
 * the sleeping guest keeps their place for 15 minutes. Back within that time, they are first again.
 */
@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({ConsultingTypeManagerTestConfig.class})
@Transactional
class LiveChatQueuePresenceIT {

  @Autowired private SessionRepository sessionRepository;
  @Autowired private UserRepository userRepository;
  @Autowired private Messaging messenger;

  @Value("${live.chat.queue.activePeriodMinutes}")
  private long holdMinutes;

  @Value("${live.chat.queue.asleepAfterSeconds}")
  private long asleepAfterSeconds;

  @Value("${live.chat.queue.heartbeatThrottleSeconds}")
  private long heartbeatThrottleSeconds;

  private User user;
  private LocalDateTime moment;

  @BeforeEach
  void setup() {
    user = userRepository.findAll().iterator().next();
    user.setDataPrivacyConfirmation(nowInUtc());
    user = userRepository.save(user);
    moment = nowInUtc().minusMinutes(20).truncatedTo(ChronoUnit.SECONDS);
  }

  @Test
  void oneTime_fifteenMinutesOnHold_asleepAfterFifteenSeconds() {
    assertThat(holdMinutes, is(15L));
    assertThat(asleepAfterSeconds, is(15L));
    // A guest on the page must never look asleep between two stored signs of life.
    assertThat(heartbeatThrottleSeconds < asleepAfterSeconds, is(true));
  }

  @Test
  void aSleepingGuestStaysInTheQueueForFifteenMinutes() {
    long topic = 16001L;
    var asleep = save(topic, s -> s.setUpdateDate(nowInUtc().minusMinutes(10)));
    save(topic, s -> s.setUpdateDate(nowInUtc().minusMinutes(16)));

    assertThat(queue(topic), is(List.of(asleep.getId())));
  }

  @Test
  void aSleepingGuestIsSkipped_andIsFirstAgainWhenBack() {
    long topic = 16002L;
    var earlier =
        save(
            topic,
            s -> {
              s.setCreateDate(moment.minusSeconds(10));
              s.setUpdateDate(nowInUtc().minusSeconds(asleepAfterSeconds + 30));
            });
    var later = save(topic, s -> s.setCreateDate(moment));

    // Asleep: the counsellor may take the next awake guest.
    messenger.requireFirstLiveChatEnquiry(later);

    // The guest is back on the waiting page.
    messenger.touchLiveChatQueueHeartbeat(earlier.getId());

    var refused =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(later));
    assertThat(refused.getHttpStatus(), is(HttpStatus.CONFLICT));
    // Same place as before: not put at the end.
    assertThat(queue(topic), is(List.of(earlier.getId(), later.getId())));
  }

  private List<Long> queue(long topic) {
    return sessionRepository
        .findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            Set.of(topic),
            NEW,
            nowInUtc().minusMinutes(holdMinutes),
            ANONYMOUS,
            PageRequest.of(0, 20))
        .getContent()
        .stream()
        .map(Session::getId)
        .toList();
  }

  private Session save(long topic, Consumer<Session> customizer) {
    Session session = new Session(user, CONSULTING_TYPE_ID_OFFENDER, "12345", null, NEW, false);
    session.setRegistrationType(ANONYMOUS);
    session.setIsConsultantDirectlySet(false);
    session.setLanguageCode(de);
    session.setMainTopicId(topic);
    session.setCreateDate(moment);
    session.setUpdateDate(nowInUtc());
    customizer.accept(session);
    return sessionRepository.save(session);
  }
}
