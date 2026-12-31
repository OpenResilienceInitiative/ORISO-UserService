package de.caritas.cob.userservice.api.service.user.restore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Limits how often a deleted account's password can be tried through the public restore step
 * (ORISO-Frontend#3064). The count lives in Redis, so every replica sees it. A Redis failure
 * propagates: the restore step fails closed rather than running without a limit.
 *
 * <p>The key holds a hash of the user name, never the name itself.
 */
@Component
public class AccountRestoreAttemptLimiter {

  private static final String KEY_PREFIX = "userservice:account-restore:attempts:";
  // Repair any legacy counter with no expiry without extending an existing window.
  static final DefaultRedisScript<Long> COUNT_ATTEMPT =
      new DefaultRedisScript<>(
          """
          local count = redis.call('INCR', KEYS[1])
          if redis.call('PTTL', KEYS[1]) == -1 then
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
          end
          return count
          """,
          Long.class);

  private final StringRedisTemplate redisTemplate;
  private final int maxAttempts;
  private final Duration window;

  public AccountRestoreAttemptLimiter(
      StringRedisTemplate redisTemplate,
      @Value("${account.restore.maxAttempts:5}") int maxAttempts,
      @Value("${account.restore.attemptWindow:PT15M}") Duration window) {
    this.redisTemplate = redisTemplate;
    this.maxAttempts = maxAttempts;
    if (window.toMillis() < 1) {
      throw new IllegalArgumentException("Account restore attempt window must be at least 1 ms");
    }
    this.window = window;
  }

  /**
   * Counts one try.
   *
   * @return false once the user name has used up its tries for the current window
   */
  public boolean tryAcquire(String username) {
    String key = keyOf(username);
    Long attempts =
        redisTemplate.execute(COUNT_ATTEMPT, List.of(key), Long.toString(window.toMillis()));
    if (attempts == null) {
      throw new IllegalStateException("Account restore attempt count unavailable");
    }
    return attempts <= maxAttempts;
  }

  /** A restored account starts with a clean count. */
  public void reset(String username) {
    redisTemplate.delete(keyOf(username));
  }

  private static String keyOf(String username) {
    String normalized = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
      return KEY_PREFIX + HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
