package de.caritas.cob.userservice.api.service.user.restore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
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

  private final StringRedisTemplate redisTemplate;
  private final int maxAttempts;
  private final Duration window;

  public AccountRestoreAttemptLimiter(
      StringRedisTemplate redisTemplate,
      @Value("${account.restore.maxAttempts:5}") int maxAttempts,
      @Value("${account.restore.attemptWindow:PT15M}") Duration window) {
    this.redisTemplate = redisTemplate;
    this.maxAttempts = maxAttempts;
    this.window = window;
  }

  /**
   * Counts one try.
   *
   * @return false once the user name has used up its tries for the current window
   */
  public boolean tryAcquire(String username) {
    String key = keyOf(username);
    Long attempts = redisTemplate.opsForValue().increment(key);
    if (attempts == null) {
      throw new IllegalStateException("Account restore attempt count unavailable");
    }
    if (attempts == 1L) {
      redisTemplate.expire(key, window);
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
