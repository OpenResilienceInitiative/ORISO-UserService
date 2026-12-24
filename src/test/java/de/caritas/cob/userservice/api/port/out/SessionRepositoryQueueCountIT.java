package de.caritas.cob.userservice.api.port.out;

import static com.neovisionaries.i18n.LanguageCode.de;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_ID_OFFENDER;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.testConfig.ConsultingTypeManagerTestConfig;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({ConsultingTypeManagerTestConfig.class})
@Transactional
class SessionRepositoryQueueCountIT {

  private static final int OTHER_CONSULTING_TYPE_ID = CONSULTING_TYPE_ID_OFFENDER + 1;

  @Autowired private SessionRepository sessionRepository;

  @Autowired private UserRepository userRepository;

  @Autowired private Messaging messenger;

  private User user;
  private LocalDateTime referenceCreateDate;

  @BeforeEach
  void setup() {
    user = userRepository.findAll().iterator().next();
    user.setDataPrivacyConfirmation(nowInUtc());
    user = userRepository.save(user);
    referenceCreateDate = nowInUtc();
  }

  /**
   * The window the application actually runs with, asked through the production path.
   *
   * <p>The tests below deliberately do not compute a cutoff of their own. A test that works out
   * {@code now minus the window} the same way the code does agrees with the code by construction,
   * including when both are wrong in the same way — which is exactly how a UTC/local-zone mix
   * survived here unnoticed: the sessions are written in UTC, the cutoff used to be taken from the
   * server's local clock, and the test made the same mistake in the same direction.
   */
  @Test
  void countPendingEnquiriesAheadOf_Should_countOnlyGuestsWhoAreAwake() {
    // A guest who walked away: last sign of life well outside the window.
    saveSession(session -> session.setUpdateDate(nowInUtc().minusMinutes(60)));
    // A guest asleep a minute ago keeps their place, but is skipped, so not counted ahead.
    saveSession(session -> session.setUpdateDate(nowInUtc().minusMinutes(1)));
    // A guest who is still here: the waiting room polled a moment ago.
    saveSession(session -> session.setUpdateDate(nowInUtc().minusSeconds(2)));

    long count =
        messenger.countPendingEnquiriesAheadOf(
            null, CONSULTING_TYPE_ID_OFFENDER, null, referenceCreateDate, 0L);

    assertThat(count, is(1L));
  }

  /**
   * Guards the acceptance criterion of ORISO-Frontend#1404 against the fix its own bug report asks
   * for. The report says the asker's own position is counted; it is not — {@code createDate <
   * :beforeDate} is strict, and the entry standing at the asker's own moment is theirs. Anyone who
   * "repairs the off-by-one" by relaxing this to {@code <=} makes the reported symptom real.
   *
   * <p>Whole seconds on purpose: {@code create_date} is a {@code datetime} column, so a reference
   * moment carrying nanoseconds would be cut short on the way into the database and slip under a
   * strict comparison for the wrong reason, leaving the test green whatever the operator says.
   */
  @Test
  void countPendingEnquiriesAheadOf_Should_notCountTheAskersOwnEntry() {
    var ownMoment = nowInUtc().truncatedTo(ChronoUnit.SECONDS);
    var own =
        saveSession(
            session -> {
              session.setCreateDate(ownMoment);
              session.setUpdateDate(nowInUtc());
            });

    long count =
        messenger.countPendingEnquiriesAheadOf(
            null, CONSULTING_TYPE_ID_OFFENDER, null, ownMoment, own.getId());

    assertThat(count, is(0L));
  }

  /**
   * Early live-chat guests were written as REGISTERED sessions with postcode {@code 00000} rather
   * than the ANONYMOUS registration type, and they are still real people in the queue.
   */
  @Test
  void countPendingEnquiriesAheadOf_Should_includeLiveChatStyleRegisteredSessions() {
    saveSession(
        session -> {
          session.setRegistrationType(REGISTERED);
          session.setPostcode("00000");
          session.setAnonymousStyle(true);
          session.setCreateDate(referenceCreateDate.minusMinutes(5));
          session.setUpdateDate(nowInUtc());
        });

    long count =
        messenger.countPendingEnquiriesAheadOf(
            null, CONSULTING_TYPE_ID_OFFENDER, null, referenceCreateDate, 0L);

    assertThat(count, is(1L));
  }

  @Test
  void topicQueuePagesOldestFirstAndBreaksTimestampTiesBySessionId() {
    var moment = nowInUtc().minusMinutes(2).truncatedTo(ChronoUnit.SECONDS);
    long topic = 15001L;
    var first =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setCreateDate(moment);
            });
    var second =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setCreateDate(moment);
            });
    saveSession(
        session -> {
          session.setMainTopicId(topic);
          session.setCreateDate(moment.plusSeconds(1));
        });

    var oldest =
        sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            Set.of(topic), NEW, nowInUtc().minusMinutes(5), ANONYMOUS, PageRequest.of(0, 2));

    assertThat(
        oldest.getContent().stream().map(Session::getId).toList(),
        is(java.util.List.of(first.getId(), second.getId())));
  }

  @Test
  void newestCannotBeAcceptedWhileAnEarlierActiveGuestInTheSameTopicWaits() {
    var moment = nowInUtc().minusMinutes(2).truncatedTo(ChronoUnit.SECONDS);
    long topic = 15002L;
    var mail =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setRegistrationType(REGISTERED);
              session.setConversationType(ConversationType.AGENCY_COUNSELLING);
              session.setPostcode("00000");
              session.setCreateDate(moment.minusSeconds(15));
            });
    assertThat(
        sessionRepository
            .findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
                Set.of(mail.getId()), Set.of(topic), NEW, ANONYMOUS)
            .isEmpty(),
        is(true));
    saveSession(
        session -> {
          session.setMainTopicId(topic);
          session.setCreateDate(moment.minusSeconds(10));
          session.setUpdateDate(nowInUtc().minusMinutes(60));
        });
    saveSession(
        session -> {
          session.setMainTopicId(topic + 1);
          session.setCreateDate(moment.minusSeconds(10));
        });
    var first =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setCreateDate(moment);
            });
    var later =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setCreateDate(moment);
            });
    assertThat(
        messenger.countPendingEnquiriesAheadOf(
            null, CONSULTING_TYPE_ID_OFFENDER, topic, moment, later.getId()),
        is(1L));
    var refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(later));
    assertThat(refused.getHttpStatus(), is(HttpStatus.CONFLICT));
    assertThat(
        refused.getCustomHttpHeaders().getFirst("X-Reason"), is("LIVE_CHAT_QUEUE_NOT_FIRST"));
    messenger.requireFirstLiveChatEnquiry(first);
    first.setStatus(Session.SessionStatus.IN_PROGRESS);
    sessionRepository.save(first);
    messenger.requireFirstLiveChatEnquiry(later);
  }

  /** Consultants see one topic queue, whatever consulting type or agency a guest arrived with. */
  @Test
  void laterGuestWaitsForEarlierGuestsOfTheSameTopicAcrossConsultingTypesAndAgencies() {
    var moment = nowInUtc().minusMinutes(2).truncatedTo(ChronoUnit.SECONDS);
    long topic = 15004L;
    var otherType =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setConsultingTypeId(OTHER_CONSULTING_TYPE_ID);
              session.setCreateDate(moment.minusSeconds(20));
            });
    var otherAgency =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setAgencyId(1L);
              session.setCreateDate(moment.minusSeconds(10));
            });
    var later =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setAgencyId(2L);
              session.setCreateDate(moment);
            });

    assertThat(
        messenger.countPendingEnquiriesAheadOf(
            later.getAgencyId(), later.getConsultingTypeId(), topic, moment, later.getId()),
        is(2L));
    var refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(later));
    assertThat(refused.getHttpStatus(), is(HttpStatus.CONFLICT));

    messenger.requireFirstLiveChatEnquiry(otherType);
    otherType.setStatus(Session.SessionStatus.IN_PROGRESS);
    otherAgency.setStatus(Session.SessionStatus.IN_PROGRESS);
    sessionRepository.saveAll(java.util.List.of(otherType, otherAgency));
    messenger.requireFirstLiveChatEnquiry(later);
  }

  /**
   * "Always take the first guest" (Frank, 9 Dec 2026): the first AWAKE guest is taken. A guest who
   * is away keeps their place at the head but is skipped while someone awake waits behind them.
   */
  @Test
  void awayGuestAtTheHeadIsSkippedWhileAnAwakeGuestWaitsBehindThem() {
    var moment = nowInUtc().minusMinutes(2).truncatedTo(ChronoUnit.SECONDS);
    long topic = 15005L;
    var away =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setCreateDate(moment.minusSeconds(30));
              session.setUpdateDate(nowInUtc().minusMinutes(5));
            });
    var awake =
        saveSession(
            session -> {
              session.setMainTopicId(topic);
              session.setCreateDate(moment);
              session.setUpdateDate(nowInUtc());
            });

    var refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(away));
    assertThat(refused.getHttpStatus(), is(HttpStatus.CONFLICT));
    assertThat(
        refused.getCustomHttpHeaders().getFirst("X-Reason"), is("LIVE_CHAT_QUEUE_NOT_FIRST"));
    messenger.requireFirstLiveChatEnquiry(awake);

    // Nobody awake left: the away guest at the head may be taken.
    awake.setStatus(Session.SessionStatus.IN_PROGRESS);
    sessionRepository.save(awake);
    messenger.requireFirstLiveChatEnquiry(away);
  }

  @Test
  void noTopicLookupStaysWithinItsConsultingType() {
    saveSession(session -> session.setConsultingTypeId(OTHER_CONSULTING_TYPE_ID));

    long count =
        messenger.countPendingEnquiriesAheadOf(
            null, CONSULTING_TYPE_ID_OFFENDER, null, referenceCreateDate, 0L);

    assertThat(count, is(0L));
  }

  private Session saveSession(java.util.function.Consumer<Session> customizer) {
    Session session = new Session(user, CONSULTING_TYPE_ID_OFFENDER, "12345", null, NEW, false);
    session.setRegistrationType(ANONYMOUS);
    session.setIsConsultantDirectlySet(false);
    session.setLanguageCode(de);
    session.setCreateDate(referenceCreateDate.minusMinutes(1));
    session.setUpdateDate(nowInUtc());
    customizer.accept(session);
    return sessionRepository.save(session);
  }
}
