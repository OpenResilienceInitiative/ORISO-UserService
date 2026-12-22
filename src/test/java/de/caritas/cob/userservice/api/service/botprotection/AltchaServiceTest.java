package de.caritas.cob.userservice.api.service.botprotection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;

/** ORISO-Helm#99: a live-chat guest is created only for a solved, unexpired, unused challenge. */
class AltchaServiceTest {

  private static final String KEY = "synthetic-test-key-synthetic-test-key";
  private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
  private static final int MAX = 500;

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> values = mock(ValueOperations.class);

  private final AltchaService service = at(NOW);

  @BeforeEach
  void redisAcceptsEveryFirstUse() {
    when(redis.opsForValue()).thenReturn(values);
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
  }

  private AltchaService at(Instant instant) {
    return new AltchaService(
        redis, Clock.fixed(instant, ZoneOffset.UTC), true, KEY, MAX, Duration.ofMinutes(5));
  }

  @Test
  void aSolvedChallengeIsAcceptedAndRecordedAsUsed() throws Exception {
    var challenge = service.createChallenge().orElseThrow();

    service.requireSolved(solve(challenge));

    verify(values).setIfAbsent("altcha:used:" + challenge.challenge(), "1", Duration.ofMinutes(5));
  }

  @Test
  void aSolutionWorksOnlyOnce() throws Exception {
    var solution = solve(service.createChallenge().orElseThrow());
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true, false);

    service.requireSolved(solution);

    assertRefused(service, solution);
  }

  @Test
  void anExpiredSolutionIsRefused() throws Exception {
    var solution = solve(service.createChallenge().orElseThrow());

    assertRefused(at(NOW.plus(Duration.ofMinutes(5))), solution);
  }

  @Test
  void aChallengeSignedWithAnotherKeyIsRefused() throws Exception {
    var foreign =
        new AltchaService(
            redis,
            Clock.fixed(NOW, ZoneOffset.UTC),
            true,
            "another-synthetic-key-another-synthetic",
            MAX,
            Duration.ofMinutes(5));

    assertRefused(service, solve(foreign.createChallenge().orElseThrow()));
  }

  @Test
  void aWrongNumberIsRefused() throws Exception {
    var challenge = service.createChallenge().orElseThrow();

    assertRefused(service, solve(challenge, p -> p.put("number", (int) p.get("number") + 1)));
  }

  /** The signed text is salt + number; no digit may move between the two to reuse a solution. */
  @Test
  void digitsMovedFromTheNumberIntoTheSaltAreRefused() throws Exception {
    AltchaService.Challenge challenge;
    int number;
    do {
      challenge = service.createChallenge().orElseThrow();
      number = numberOf(challenge);
    } while (number < 11 || String.valueOf(number).charAt(1) == '0');
    var digits = String.valueOf(number);
    var spliced =
        solve(
            challenge,
            p -> {
              p.put("salt", p.get("salt") + digits.substring(0, 1));
              p.put("number", Integer.parseInt(digits.substring(1)));
            });

    assertRefused(service, spliced);
  }

  @Test
  void aLaterExpiryWrittenIntoTheSaltIsRefused() throws Exception {
    var challenge = service.createChallenge().orElseThrow();

    assertRefused(
        service,
        solve(
            challenge,
            p ->
                p.put(
                    "salt",
                    p.get("salt").toString().replaceAll("expires=\\d+", "expires=9999999999"))));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "not base64!", "bm90IGpzb24=", "bnVsbA==", "W10=", "e30="})
  void aMissingOrMalformedSolutionIsRefused(String payload) {
    assertRefused(service, payload);
    verifyNoInteractions(redis);
  }

  @Test
  void anOversizedSolutionIsRefusedBeforeItIsParsed() {
    assertRefused(service, "A".repeat(5000));
  }

  /** People in need of help still get in while Redis is down; the proof itself is still checked. */
  @Test
  void aRedisOutageSkipsOnlyTheSingleUseCheck() throws Exception {
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
        .thenThrow(new RedisConnectionFailureException("down"));
    var solution = solve(service.createChallenge().orElseThrow());

    assertThatCode(() -> service.requireSolved(solution)).doesNotThrowAnyException();
    assertRefused(service, null);
  }

  /** The Redis client itself would wait up to a minute here. */
  @Test
  void aRedisThatHangsHoldsNobodyUp() throws Exception {
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
        .thenAnswer(
            hangs -> {
              Thread.sleep(60_000);
              return true;
            });

    // More visitors than Redis threads: a hanging call must also give its thread back.
    for (int visitor = 0; visitor < 6; visitor++) {
      var solution = solve(service.createChallenge().orElseThrow());
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> service.requireSolved(solution));
    }
    assertRefused(service, null);
  }

  /** The real client against a server that accepts the connection and never answers. */
  @Test
  void anUnresponsiveRedisServerHoldsNobodyUp() throws Exception {
    try (var silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      var connections =
          new LettuceConnectionFactory(
              silent.getInetAddress().getHostAddress(), silent.getLocalPort());
      connections.afterPropertiesSet();
      connections.start();
      try {
        var stuck =
            new AltchaService(
                new StringRedisTemplate(connections),
                Clock.fixed(NOW, ZoneOffset.UTC),
                true,
                KEY,
                MAX,
                Duration.ofMinutes(5));
        var solution = solve(stuck.createChallenge().orElseThrow());

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> stuck.requireSolved(solution));
      } finally {
        connections.destroy();
      }
    }
  }

  @Test
  void switchedOffItOffersNoChallengeAndAsksForNone() {
    var off = new AltchaService(redis, Clock.systemUTC(), false, "", MAX, Duration.ofMinutes(5));

    assertThat(off.createChallenge()).isEmpty();
    assertThatCode(() -> off.requireSolved(null)).doesNotThrowAnyException();
    verifyNoInteractions(redis);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "too-short"})
  void switchedOnWithoutAStrongKeyItRefusesToStart(String key) {
    var clock = Clock.systemUTC();
    var ttl = Duration.ofMinutes(5);
    assertThatThrownBy(() -> new AltchaService(redis, clock, true, key, MAX, ttl))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ALTCHA_HMAC_KEY");
  }

  @Test
  void switchedOnWithoutWorkOrLifetimeItRefusesToStart() {
    var clock = Clock.systemUTC();
    var ttl = Duration.ofMinutes(5);
    assertThatThrownBy(() -> new AltchaService(redis, clock, true, KEY, 0, ttl))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ALTCHA_MAX_NUMBER");
    assertThatThrownBy(() -> new AltchaService(redis, clock, true, KEY, MAX, Duration.ZERO))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ALTCHA_TTL");
  }

  private static void assertRefused(AltchaService service, String payload) {
    assertThatThrownBy(() -> service.requireSolved(payload))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            refused -> {
              assertThat(refused.getHttpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(refused.getCustomHttpHeaders().getFirst("X-Reason"))
                  .isEqualTo("BOT_CHECK_FAILED");
            });
  }

  private static String solve(AltchaService.Challenge challenge) throws Exception {
    return solve(challenge, p -> {});
  }

  /** What the browser sends: the ALTCHA v1 payload, base64 of the JSON. */
  private static String solve(
      AltchaService.Challenge challenge, Consumer<Map<String, Object>> tamper) throws Exception {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("algorithm", challenge.algorithm());
    payload.put("challenge", challenge.challenge());
    payload.put("number", numberOf(challenge));
    payload.put("salt", challenge.salt());
    payload.put("signature", challenge.signature());
    payload.put("took", 12);
    tamper.accept(payload);
    return Base64.getEncoder().encodeToString(new ObjectMapper().writeValueAsBytes(payload));
  }

  private static int numberOf(AltchaService.Challenge challenge) throws Exception {
    var sha = MessageDigest.getInstance("SHA-256");
    for (int n = 0; n <= challenge.maxnumber(); n++) {
      var hash = sha.digest((challenge.salt() + n).getBytes(StandardCharsets.UTF_8));
      if (HexFormat.of().formatHex(hash).equals(challenge.challenge())) {
        return n;
      }
    }
    throw new AssertionError("unsolvable challenge");
  }
}
