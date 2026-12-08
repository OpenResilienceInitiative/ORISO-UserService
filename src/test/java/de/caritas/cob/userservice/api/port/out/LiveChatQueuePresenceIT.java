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
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaim;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountLifecycle;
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
  @Autowired private LiveChatAccountClaimRepository claims;

  @Value("${live.chat.queue.activePeriodMinutes}")
  private long holdMinutes;

  @Value("${live.chat.queue.asleepAfterSeconds}")
  private long asleepAfterSeconds;

  @Value("${live.chat.queue.idleAfterSeconds}")
  private long idleAfterSeconds;

  @Value("${live.chat.queue.heartbeatThrottleSeconds}")
  private long heartbeatThrottleSeconds;

  /** The guest's waiting page polls the enquiry details this often (ORISO-Frontend). */
  private static final long WAITING_PAGE_POLL_SECONDS = 4;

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
    // A guest on the page must never look asleep between two stored signs of life. The waiting
    // page polls every WAITING_PAGE_POLL_SECONDS; with a throttle below that, every poll writes,
    // so the stored sign of life is at most one poll old, and two lost polls in a row still stay
    // below the asleep threshold.
    assertThat(heartbeatThrottleSeconds < WAITING_PAGE_POLL_SECONDS, is(true));
    assertThat(3 * WAITING_PAGE_POLL_SECONDS < asleepAfterSeconds, is(true));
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
    messenger.touchLiveChatQueueHeartbeat(earlier.getId(), null);

    var refused =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(later));
    assertThat(refused.getHttpStatus(), is(HttpStatus.CONFLICT));
    // Same place as before: not put at the end.
    assertThat(queue(topic), is(List.of(earlier.getId(), later.getId())));
  }

  @Test
  void aGuestBackAfterTheirPlaceRanOut_isToldSo_andNotTakenBackIn() {
    long topic = 16003L;
    var lastSeen = nowInUtc().minusMinutes(holdMinutes + 5).truncatedTo(ChronoUnit.SECONDS);
    var expired = save(topic, s -> s.setUpdateDate(lastSeen));

    var placeRanOut = messenger.touchLiveChatQueueHeartbeat(expired.getId(), null);

    // Too long inactive: the guest is sent back to the start, and their access is deleted.
    assertThat(placeRanOut, is(true));
    assertThat(
        sessionRepository.findById(expired.getId()).orElseThrow().getUpdateDate(), is(lastSeen));
    assertThat(queue(topic), is(List.of()));
  }

  @Test
  void aGuestWithADurableCleanupClaimCannotRefreshTheirQueuePlace() {
    var now = nowInUtc().truncatedTo(ChronoUnit.SECONDS);
    var lastSeen = now.minusMinutes(1);
    var cutoff = now.minusMinutes(15);
    long topic = 16014L;
    var waiting = save(topic, session -> session.setUpdateDate(lastSeen));
    claims.save(
        new LiveChatAccountClaim(user.getUserId(), LiveChatAccountLifecycle.CLEANUP_STARTED));

    assertThat(messenger.touchLiveChatQueueHeartbeat(waiting.getId(), null), is(true));
    assertThat(messenger.touchLiveChatQueueHeartbeat(waiting.getId(), 200), is(true));
    assertThat(
        sessionRepository.touchLiveChatQueueHeartbeat(
            waiting.getId(), NEW, now, now.minusSeconds(3), cutoff),
        is(0));
    assertThat(
        sessionRepository.backdateLiveChatQueueHeartbeat(
            waiting.getId(), NEW, now.minusSeconds(200), cutoff, lastSeen),
        is(0));
    assertThat(
        sessionRepository.findById(waiting.getId()).orElseThrow().getUpdateDate(), is(lastSeen));
    assertThat(queue(topic), is(List.of()));
  }

  @Test
  void aGuestBackWithinTheirTime_keepsTheirPlace() {
    long topic = 16004L;
    var asleep = save(topic, s -> s.setUpdateDate(nowInUtc().minusMinutes(holdMinutes - 1)));

    assertThat(messenger.touchLiveChatQueueHeartbeat(asleep.getId(), null), is(false));
    assertThat(queue(topic), is(List.of(asleep.getId())));
  }

  @Test
  void expiredGuests_areTheOnesTheCleanUpDeletes() {
    long topic = 16006L;
    var expired = save(topic, s -> s.setUpdateDate(nowInUtc().minusMinutes(holdMinutes + 1)));
    save(topic, s -> s.setUpdateDate(nowInUtc().minusMinutes(holdMinutes - 1)));

    var candidates =
        sessionRepository.findUserIdsOfExpiredLiveChatQueueEntries(
            NEW, ANONYMOUS, nowInUtc().minusMinutes(holdMinutes));

    assertThat(candidates.contains(expired.getUser().getUserId()), is(true));
    assertThat(candidates.stream().filter(expired.getUser().getUserId()::equals).count(), is(1L));
  }

  @Test
  void peopleAhead_countsOnlyAwakeGuests_whoWillReallyBeTakenFirst() {
    long topic = 16005L;
    var asleep =
        save(
            topic,
            s -> {
              s.setCreateDate(moment.minusSeconds(20));
              s.setUpdateDate(nowInUtc().minusSeconds(asleepAfterSeconds + 30));
            });
    save(topic, s -> s.setCreateDate(moment.minusSeconds(10)));
    var me = save(topic, s -> s.setCreateDate(moment));

    assertThat(peopleAheadOf(me), is(1L));

    messenger.touchLiveChatQueueHeartbeat(asleep.getId(), null);

    assertThat(peopleAheadOf(me), is(2L));
  }

  @Test
  void aGuestIdleOnTheVisiblePage_isAsleepSinceTheirLastActivity_andNeverMadeYounger() {
    // Staging demo, Dec 2026: three minutes without touching the page count from the last
    // activity: asleep at once, and 12 of the 15 minutes left.
    long topic = 16007L;
    var idle = save(topic, s -> s.setUpdateDate(nowInUtc()));

    messenger.touchLiveChatQueueHeartbeat(idle.getId(), 200);

    var since = sessionRepository.findById(idle.getId()).orElseThrow().getUpdateDate();
    assertThat(
        Math.abs(ChronoUnit.SECONDS.between(nowInUtc().minusSeconds(200), since)) <= 2, is(true));
    assertThat(queue(topic), is(List.of(idle.getId())));

    // A later, shorter idle report does not make the entry younger.
    messenger.touchLiveChatQueueHeartbeat(idle.getId(), 190);
    assertThat(sessionRepository.findById(idle.getId()).orElseThrow().getUpdateDate(), is(since));
  }

  @Test
  void aGuestIdleOnTheVisiblePage_noLongerHoldsUpTheGuestsBehind() {
    long topic = 16008L;
    var idle =
        save(
            topic,
            s -> {
              s.setCreateDate(moment.minusSeconds(10));
              s.setUpdateDate(nowInUtc());
            });
    var later = save(topic, s -> s.setCreateDate(moment));
    var me = save(topic, s -> s.setCreateDate(moment.plusSeconds(10)));

    messenger.touchLiveChatQueueHeartbeat(idle.getId(), 200);

    // Asleep: the counsellor may take the next awake guest, and it is not counted ahead.
    messenger.requireFirstLiveChatEnquiry(later);
    assertThat(peopleAheadOf(me), is(1L));
  }

  @Test
  void anExpiredGuest_isNotDatedBackIntoTheHoldWindow() {
    long topic = 16009L;
    var lastSeen = nowInUtc().minusMinutes(holdMinutes + 5).truncatedTo(ChronoUnit.SECONDS);
    var expired = save(topic, s -> s.setUpdateDate(lastSeen));

    var placeRanOut = messenger.touchLiveChatQueueHeartbeat(expired.getId(), 200);

    assertThat(placeRanOut, is(true));
    assertThat(
        sessionRepository.findById(expired.getId()).orElseThrow().getUpdateDate(), is(lastSeen));
  }

  @Test
  void idleAfterSeconds_isThreeMinutes_withThePingHalfAMinuteBefore() {
    assertThat(idleAfterSeconds, is(180L));
  }

  private long peopleAheadOf(Session session) {
    return messenger.countPendingEnquiriesAheadOf(
        session.getAgencyId(),
        session.getConsultingTypeId(),
        session.getMainTopicId(),
        session.getCreateDate(),
        session.getId());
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
