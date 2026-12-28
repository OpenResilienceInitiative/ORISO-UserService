package de.caritas.cob.userservice.api.port.out;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/**
 * ORISO-UserService#1697: the anonymous queue, the deactivation and the deletion of guests decide
 * "is a guest" from the stored registration facts (registration type ANONYMOUS, or the live-chat
 * postcode 00000 of the early REGISTERED guest sessions), never from the User-ID text.
 *
 * <p>Every earlier attempt to give guests an animal User-ID broke one of these paths because they
 * matched {@code LIKE 'Anonymous-%'} or parsed the number after {@code anon_}. The same scenarios
 * run on H2 in every build ({@link GuestRegistrationTypeQueriesIT}) and on the real MariaDB schema
 * built by Liquibase ({@link GuestRegistrationTypeQueriesMariaDbIT}).
 */
// Declared here as well: the subclasses' slice annotation alone did not open the test transaction.
@org.springframework.transaction.annotation.Transactional
abstract class GuestRegistrationTypeQueriesContract {

  private static final long TENANT = 1L;
  private static final long TOPIC = 916_970L;
  private static final int CONSULTING_TYPE = 1;

  @Autowired SessionRepository sessionRepository;
  @Autowired EntityManager entityManager;

  /** A new guest: animal User-ID, written with registration type and conversation type. */
  private Session animalGuest;

  /** An animal guest whose session predates the stored conversation type. */
  private Session animalGuestWithoutModality;

  /** An existing counter guest from before ORISO-Frontend#2346. */
  private Session counterGuest;

  /** An early live-chat / invite guest: REGISTERED, postcode 00000, timestamp User-ID. */
  private Session timestampGuest;

  private Session regularAsker;

  /** A regular registration that merely carries a guest-looking name: not a guest any more. */
  private Session regularAskerWithGuestLookingName;

  @BeforeEach
  void givenGuestsOfEveryNamingGenerationAndTwoRegularAskers() {
    var animal = new UsernameTranscoder().encodeUsername("katze_sam_4821");
    animalGuest = session(user(animal), ANONYMOUS, "00000", ConversationType.LIVE_CHAT);
    animalGuestWithoutModality =
        session(
            user(new UsernameTranscoder().encodeUsername("eule_mia_1203")),
            ANONYMOUS,
            // Not 00000: only the registration type marks this guest, so a postcode-only
            // predicate would drop it.
            "12345",
            null);
    counterGuest = session(user("anon_7"), ANONYMOUS, "00000", null);
    timestampGuest = session(user("Anonymous-1700000000000"), REGISTERED, "00000", null);
    regularAsker = session(user("enc.regular-" + UUID.randomUUID()), REGISTERED, "12345", null);
    regularAskerWithGuestLookingName =
        session(user("Anonymous-1700000000001"), REGISTERED, "12345", null);
    entityManager.flush();
  }

  @Test
  void registeredCountsAndWindowsShareAgencyTopicConsentAndDraftRules() {
    var agencies = Set.of(846_101L);
    var topics = Set.of(TOPIC);
    var now = nowInUtc().withNano(0);
    regularAsker.setAgencyId(846_101L);
    regularAsker.setEnquiryMessageDate(now);
    regularAsker.setCreateDate(now);
    regularAskerWithGuestLookingName.setEnquiryMessageDate(now);
    timestampGuest.setAgencyId(846_101L);
    timestampGuest.setCreateDate(now);
    timestampGuest.getUser().setDataPrivacyConfirmation(null);
    var draft = session(user("registered-draft"), REGISTERED, "12345", null);
    draft.setAgencyId(846_101L);
    var topicOnly = session(user("registered-invite"), REGISTERED, "00000", null);
    topicOnly.getUser().setDataPrivacyConfirmation(now);
    topicOnly.setCreateDate(now);
    var waiting = session(user("registered-waiting"), REGISTERED, "12345", null);
    waiting.setAgencyId(846_101L);
    waiting.setEnquiryMessageDate(now);
    waiting.setStatus(IN_PROGRESS);
    entityManager.flush();

    var cutoff = now.minusMinutes(15);
    assertThat(sessionRepository.countRegisteredEnquiries(agencies, topics, cutoff, ANONYMOUS))
        .isEqualTo(new RegisteredEnquiryCounts(2, 1));
    assertThat(sessionRepository.countRegisteredEnquiries(Set.of(), topics, cutoff, ANONYMOUS))
        .isEqualTo(new RegisteredEnquiryCounts(1, 1));
    assertThat(sessionRepository.countRegisteredEnquiries(agencies, Set.of(), cutoff, ANONYMOUS))
        .isEqualTo(new RegisteredEnquiryCounts(1, 0));

    // A consented invitation matching both sources still contributes only one row.
    timestampGuest.getUser().setDataPrivacyConfirmation(now);
    entityManager.flush();
    var expected =
        java.util.stream.Stream.of(timestampGuest.getId(), regularAsker.getId(), topicOnly.getId())
            .sorted()
            .toList();
    entityManager.clear();
    withStatistics(
        stats -> {
          long before = stats.getEntityLoadCount();
          var counts =
              sessionRepository.countRegisteredEnquiries(agencies, topics, cutoff, ANONYMOUS);
          assertThat(counts).isEqualTo(new RegisteredEnquiryCounts(3, 2));
          var queue = sessionRepository.countAnonymousEnquiries(topics, NEW, cutoff, ANONYMOUS);
          assertThat(counts.uniqueWith(queue)).isEqualTo(6L);
          assertThat(
                  sessionRepository.countRegisteredEnquiries(
                      agencies, topics, now.plusDays(1), ANONYMOUS))
              .isEqualTo(new RegisteredEnquiryCounts(3, 0));
          assertThat(stats.getEntityLoadCount()).isEqualTo(before);
        });
    var all = sessionRepository.findRegisteredEnquiries(agencies, topics, PageRequest.of(0, 20));
    assertThat(ids(all.getContent())).containsExactlyElementsOf(expected);
    var range =
        de.caritas.cob.userservice.api.conversation.model.PageableListRequest.builder()
            .offset(1)
            .count(2)
            .build();
    var page = sessionRepository.findRegisteredEnquiries(agencies, topics, range.pageable());
    assertThat(ids(page.getContent())).containsExactlyElementsOf(expected.subList(1, 3));
    assertThat(page.getTotalElements()).isEqualTo(3L);
    assertThat(sessionRepository.findRegisteredEnquiries(agencies, topics, PageRequest.of(2, 2)))
        .isEmpty();
  }

  @Test
  void anonymousCountAndExactWindowUseTheSameQueueAndHoldCutoff() {
    var cutoff = nowInUtc().minusMinutes(15).withNano(0);
    // MariaDB's session_update trigger always replaces update_date on UPDATE. Set the
    // boundary values on INSERT so H2 and the production schema exercise the same data.
    var expired = session(user("expired-guest"), ANONYMOUS, "00000", null, cutoff.minusSeconds(1));
    var atCutoff = session(user("at-cutoff"), REGISTERED, "00000", null, cutoff);
    animalGuest.getUser().setDataPrivacyConfirmation(null);
    entityManager.flush();
    entityManager.clear();
    var topics = Set.of(TOPIC);
    var all =
        sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            topics, NEW, cutoff, ANONYMOUS, PageRequest.of(0, 50));
    assertThat(ids(all.getContent()))
        .containsExactlyInAnyOrder(
            animalGuest.getId(),
            animalGuestWithoutModality.getId(),
            counterGuest.getId(),
            timestampGuest.getId(),
            atCutoff.getId());
    var count = sessionRepository.countAnonymousEnquiries(topics, NEW, cutoff, ANONYMOUS);
    assertThat(count).isEqualTo(all.getTotalElements()).isEqualTo(5L);
    var range =
        de.caritas.cob.userservice.api.conversation.model.PageableListRequest.builder()
            .offset(1)
            .count(2)
            .build();
    var page =
        sessionRepository.findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
            topics, NEW, cutoff, ANONYMOUS, range.pageable());
    assertThat(ids(page.getContent()))
        .containsExactlyElementsOf(ids(all.getContent()).subList(1, 3));
    assertThat(page.getTotalElements()).isEqualTo(count);

    // Time alone cannot revoke a request that left the queue between display and click.
    var selected = Set.of(expired.getId(), atCutoff.getId());
    var opened =
        sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
            selected, topics, NEW, ANONYMOUS);
    assertThat(ids(opened)).containsExactlyInAnyOrderElementsOf(selected);
  }

  @Test
  void theAnonymousQueue_Should_listEveryGuest_AndNoRegularAsker() {
    var queue =
        ids(
            sessionRepository
                .findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
                    Set.of(TOPIC), NEW, nowInUtc().minusHours(1), ANONYMOUS, PageRequest.of(0, 50))
                .getContent());

    assertThat(queue)
        .contains(guestIds().toArray(Long[]::new))
        .doesNotContain(regularAsker.getId(), regularAskerWithGuestLookingName.getId());
  }

  @Test
  void openingAQueueEntry_Should_findEveryGuest_AndNoRegularAsker() {
    var requested = Set.copyOf(allIds());
    entityManager.clear();
    withStatistics(
        stats -> {
          long before = stats.getPrepareStatementCount();
          var opened =
              sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
                  requested, Set.of(TOPIC), NEW, ANONYMOUS);
          assertThat(ids(opened)).containsExactlyInAnyOrderElementsOf(guestIds());
          var mapper = new SessionMapper();
          opened.forEach(mapper::toConsultantSessionDto);
          assertThat(stats.getPrepareStatementCount() - before)
              .as("One lookup including all guest profiles and at most one session data batch")
              .isLessThanOrEqualTo(2L);
        });
  }

  @Test
  void theQueuePosition_Should_countEveryGuest_AndNoRegularAsker() {
    long ahead =
        sessionRepository.countPendingEnquiriesAheadOf(
            NEW,
            nowInUtc().plusDays(1),
            Long.MAX_VALUE,
            CONSULTING_TYPE,
            TOPIC,
            null,
            nowInUtc().minusHours(1),
            ANONYMOUS);

    assertThat(ahead).isEqualTo(guestIds().size());
  }

  @Test
  void theDeactivation_Should_pickUpEveryGuest_AndNoRegularAsker() {
    var candidates =
        ids(sessionRepository.findLiveChatSessionsByStatusIn(Set.of(NEW, IN_PROGRESS), ANONYMOUS));

    assertThat(candidates)
        .contains(guestIds().toArray(Long[]::new))
        .doesNotContain(regularAsker.getId(), regularAskerWithGuestLookingName.getId());
  }

  /** The deletion seeds from registration type ANONYMOUS: animal and counter guests alike. */
  @Test
  void theDeletion_Should_pickUpAnimalGuestsExactlyLikeCounterGuests() {
    // The regular asker is DONE too, so only the registration type keeps it out.
    for (var session :
        List.of(
            animalGuest,
            animalGuestWithoutModality,
            counterGuest,
            regularAskerWithGuestLookingName)) {
      session.setStatus(DONE);
      sessionRepository.save(session);
    }
    entityManager.flush();

    var candidates =
        ids(sessionRepository.findByStatusInAndRegistrationType(Set.of(DONE), ANONYMOUS));

    assertThat(candidates)
        .contains(animalGuest.getId(), animalGuestWithoutModality.getId(), counterGuest.getId())
        .doesNotContain(regularAsker.getId(), regularAskerWithGuestLookingName.getId());
  }

  /**
   * ORISO-UserService#1050: the postcode decides nothing. An ordinary registration that happens to
   * carry 00000 is an enquiry of its own counselling centre only: a counsellor who merely shares
   * the topic does not get it, in neither feed, and it holds no place in the guests' queue.
   */
  @Test
  void anOrdinaryRegistrationWithThePlaceholderPostcode_Should_stayWithItsCentre() {
    var now = nowInUtc();
    var ownCentre = Set.of(846_201L);
    var otherCentre = Set.of(846_202L);
    var topics = Set.of(TOPIC);
    // Created unmarked; the mark is write-once, the postcode is not.
    var ordinary = session(user("ordinary-00000"), REGISTERED, "12345", null);
    ordinary.setPostcode("00000");
    ordinary.setAgencyId(846_201L);
    ordinary.setEnquiryMessageDate(now);
    ordinary.getUser().setDataPrivacyConfirmation(now);
    entityManager.flush();
    var page = PageRequest.of(0, 50);
    var cutoff = now.minusHours(1);

    assertThat(
            ids(sessionRepository.findRegisteredEnquiries(ownCentre, Set.of(), page).getContent()))
        .contains(ordinary.getId());
    assertThat(
            ids(sessionRepository.findRegisteredEnquiries(otherCentre, topics, page).getContent()))
        .doesNotContain(ordinary.getId());
    assertThat(ids(sessionRepository.findRegisteredEnquiries(Set.of(), topics, page).getContent()))
        .doesNotContain(ordinary.getId());
    assertThat(
            ids(
                sessionRepository
                    .findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
                        topics, NEW, cutoff, ANONYMOUS, page)
                    .getContent()))
        .doesNotContain(ordinary.getId());
    assertThat(
            ids(
                sessionRepository.findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
                    Set.of(ordinary.getId()), topics, NEW, ANONYMOUS)))
        .isEmpty();
    // Nor is it a stale guest chat: the hourly clean-up must not deactivate its account.
    assertThat(
            ids(
                sessionRepository.findLiveChatSessionsByStatusIn(
                    Set.of(NEW, IN_PROGRESS), ANONYMOUS)))
        .doesNotContain(ordinary.getId());
  }

  private void withStatistics(Consumer<Statistics> check) {
    var stats =
        entityManager.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      check.accept(stats);
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  private List<Long> guestIds() {
    return List.of(
        animalGuest.getId(),
        animalGuestWithoutModality.getId(),
        counterGuest.getId(),
        timestampGuest.getId());
  }

  private List<Long> allIds() {
    var all = new java.util.ArrayList<>(guestIds());
    all.add(regularAsker.getId());
    all.add(regularAskerWithGuestLookingName.getId());
    return all;
  }

  private static List<Long> ids(List<Session> sessions) {
    return sessions.stream().map(Session::getId).collect(Collectors.toList());
  }

  private User user(String username) {
    var user = new User();
    user.setUserId(UUID.randomUUID().toString());
    user.setUsername(username);
    user.setEmail(user.getUserId() + "@example.invalid");
    user.setTenantId(TENANT);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    entityManager.persist(user);
    return user;
  }

  private Session session(
      User user, RegistrationType type, String postcode, ConversationType conversationType) {
    return session(user, type, postcode, conversationType, nowInUtc());
  }

  private Session session(
      User user,
      RegistrationType type,
      String postcode,
      ConversationType conversationType,
      LocalDateTime updated) {
    var session = new Session();
    session.setUser(user);
    session.setConsultingTypeId(CONSULTING_TYPE);
    session.setPostcode(postcode);
    session.setMainTopicId(TOPIC);
    session.setStatus(NEW);
    session.setTenantId(TENANT);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(type);
    // As the #1050 backfill marks the rows written before the mark existed.
    session.setAnonymousStyle(type == ANONYMOUS || "00000".equals(postcode));
    session.setConversationType(conversationType);
    session.setCreateDate(nowInUtc().minusMinutes(1));
    session.setUpdateDate(updated);
    entityManager.persist(session);
    return session;
  }
}
