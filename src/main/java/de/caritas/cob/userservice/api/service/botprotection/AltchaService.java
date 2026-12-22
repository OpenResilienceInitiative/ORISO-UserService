package de.caritas.cob.userservice.api.service.botprotection;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;

/**
 * Self-hosted ALTCHA proof of work (protocol v1, SHA-256) for the anonymous live-chat entry
 * (ORISO-Helm#99).
 *
 * <p>A challenge is signed, not stored: the browser finds the number behind the hash, and the
 * signature proves that this service asked. Only used challenges are remembered, in Redis so that
 * every replica sees them, until they expire. A challenge says nothing about the person: no
 * address, no cookie, no third party.
 */
@Slf4j
@Service
public class AltchaService {

  private static final String ALGORITHM = "SHA-256";
  private static final int MIN_KEY_LENGTH = 32;
  private static final int MAX_PAYLOAD_LENGTH = 2048;
  private static final String USED_KEY_PREFIX = "altcha:used:";

  /** The longest a visitor waits for Redis; its client would wait up to a minute. */
  static final Duration REDIS_TIMEOUT = Duration.ofSeconds(1);

  private static final int REDIS_THREADS = 4;
  private static final int REDIS_QUEUE = 256;

  /**
   * Exactly what {@link #createChallenge()} writes. The closing '&' keeps salt and number apart, so
   * no digit of the number can be passed off as part of the salt or its expiry.
   */
  private static final Pattern SALT = Pattern.compile("[0-9a-f]{24}\\?expires=(\\d{1,12})&");

  private static final ObjectMapper JSON = new ObjectMapper();

  private final SecureRandom random = new SecureRandom();
  private final StringRedisTemplate redis;
  private final Clock clock;
  private final boolean enabled;
  private final String hmacKey;
  private final int maxNumber;
  private final Duration ttl;

  /** Only for the single-use check, so that its time limit does not touch other Redis users. */
  private final ThreadPoolExecutor redisCalls = redisCalls();

  @Autowired
  public AltchaService(
      StringRedisTemplate redis,
      @Value("${altcha.enabled:false}") boolean enabled,
      @Value("${altcha.hmac-key:}") String hmacKey,
      @Value("${altcha.max-number:50000}") int maxNumber,
      @Value("${altcha.ttl:PT5M}") Duration ttl) {
    this(redis, Clock.systemUTC(), enabled, hmacKey, maxNumber, ttl);
  }

  AltchaService(
      StringRedisTemplate redis,
      Clock clock,
      boolean enabled,
      String hmacKey,
      int maxNumber,
      Duration ttl) {
    if (enabled) {
      requireConfig(
          hmacKey != null && hmacKey.strip().length() >= MIN_KEY_LENGTH,
          "ALTCHA_HMAC_KEY must have at least " + MIN_KEY_LENGTH + " characters");
      requireConfig(
          maxNumber > 0 && maxNumber < Integer.MAX_VALUE, "ALTCHA_MAX_NUMBER must be positive");
      requireConfig(ttl.toSeconds() > 0, "ALTCHA_TTL must be at least one second");
    }
    this.redis = redis;
    this.clock = clock;
    this.enabled = enabled;
    this.hmacKey = hmacKey;
    this.maxNumber = maxNumber;
    this.ttl = ttl;
  }

  /** The challenge the browser has to solve, or empty while the check is switched off. */
  public Optional<Challenge> createChallenge() {
    if (!enabled) {
      return Optional.empty();
    }
    var nonce = new byte[12];
    random.nextBytes(nonce);
    var salt =
        HexFormat.of().formatHex(nonce)
            + "?expires="
            + clock.instant().plus(ttl).getEpochSecond()
            + "&";
    var challenge = hash(salt, random.nextInt(maxNumber + 1));
    return Optional.of(new Challenge(ALGORITHM, challenge, maxNumber, salt, sign(challenge)));
  }

  /**
   * Lets the caller go on only with a solution to one of our challenges that is neither expired nor
   * used before. Uses the solution up. Does nothing while the check is switched off.
   *
   * @param payload the ALTCHA payload: base64 of the solved challenge as JSON
   * @throws CustomValidationHttpStatusException 400 with {@code X-Reason: BOT_CHECK_FAILED}
   */
  public void requireSolved(String payload) {
    if (!enabled) {
      return;
    }
    var solution = parse(payload);
    if (solution == null
        || !ALGORITHM.equals(solution.algorithm())
        || solution.challenge() == null
        || solution.signature() == null
        || solution.salt() == null
        || solution.number() == null
        || solution.number() < 0) {
      throw refused("missing or malformed");
    }
    var salt = SALT.matcher(solution.salt());
    if (!salt.matches()) {
      throw refused("malformed salt");
    }
    var remaining =
        Duration.between(clock.instant(), Instant.ofEpochSecond(Long.parseLong(salt.group(1))));
    if (!remaining.isPositive()) {
      throw refused("expired");
    }
    var expected = hash(solution.salt(), solution.number());
    if (!same(expected, solution.challenge()) || !same(sign(expected), solution.signature())) {
      throw refused("wrong solution or signature");
    }
    if (!isFirstUse(expected, remaining)) {
      throw refused("used before");
    }
  }

  /**
   * A Redis outage must not lock people out of counselling, so only this step is skipped then: the
   * solution has already been checked and still expires within minutes. A Redis that does not
   * answer counts as an outage after {@link #REDIS_TIMEOUT}.
   */
  private boolean isFirstUse(String challenge, Duration remaining) {
    Future<Boolean> call = null;
    try {
      call =
          redisCalls.submit(
              () -> redis.opsForValue().setIfAbsent(USED_KEY_PREFIX + challenge, "1", remaining));
      return !Boolean.FALSE.equals(call.get(REDIS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
    } catch (TimeoutException | RejectedExecutionException unanswered) {
      return acceptedWithoutSingleUseCheck(unanswered);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return acceptedWithoutSingleUseCheck(interrupted);
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof DataAccessException unavailable) {
        return acceptedWithoutSingleUseCheck(unavailable);
      }
      throw new IllegalStateException("The single-use check failed", failed.getCause());
    } finally {
      if (call != null) {
        // Frees the thread when Redis did not answer; no effect on a finished call.
        call.cancel(true);
      }
    }
  }

  private static boolean acceptedWithoutSingleUseCheck(Exception reason) {
    log.warn(
        "Redis is unavailable: a live-chat proof of work was accepted without the single-use"
            + " check ({})",
        reason.getClass().getSimpleName());
    return true;
  }

  private static ThreadPoolExecutor redisCalls() {
    var threads = new CustomizableThreadFactory("altcha-redis-");
    threads.setDaemon(true);
    var pool =
        new ThreadPoolExecutor(
            REDIS_THREADS,
            REDIS_THREADS,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(REDIS_QUEUE),
            threads);
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  @PreDestroy
  void stopRedisCalls() {
    redisCalls.shutdownNow();
  }

  private static Solution parse(String payload) {
    if (payload == null || payload.isBlank() || payload.length() > MAX_PAYLOAD_LENGTH) {
      return null;
    }
    try {
      return JSON.readValue(Base64.getDecoder().decode(payload), Solution.class);
    } catch (IllegalArgumentException | IOException malformed) {
      return null;
    }
  }

  private static CustomValidationHttpStatusException refused(String why) {
    log.info("Live-chat entry refused by the bot check: {}", why);
    return new CustomValidationHttpStatusException(HttpStatusExceptionReason.BOT_CHECK_FAILED);
  }

  private static String hash(String salt, int number) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance(ALGORITHM).digest((salt + number).getBytes(UTF_8)));
    } catch (GeneralSecurityException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }

  private String sign(String challenge) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(hmacKey.getBytes(UTF_8), "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(challenge.getBytes(UTF_8)));
    } catch (GeneralSecurityException impossible) {
      throw new IllegalStateException("HmacSHA256 is unavailable", impossible);
    }
  }

  private static boolean same(String expected, String actual) {
    return MessageDigest.isEqual(expected.getBytes(UTF_8), actual.getBytes(UTF_8));
  }

  private static void requireConfig(boolean valid, String message) {
    if (!valid) {
      throw new IllegalStateException("ALTCHA_ENABLED=true: " + message);
    }
  }

  /** The ALTCHA v1 challenge, with the field names of the protocol. */
  public record Challenge(
      String algorithm, String challenge, int maxnumber, String salt, String signature) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record Solution(
      String algorithm, String challenge, Integer number, String salt, String signature) {}
}
