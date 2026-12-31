package de.caritas.cob.userservice.api.service.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreAttemptLimiter;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class RedisOneTimeTokenStoreIT {

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

  private LettuceConnectionFactory connectionFactory;
  private StringRedisTemplate redisTemplate;
  private String prefix;
  private RedisOneTimeTokenStore firstInstance;
  private RedisOneTimeTokenStore secondInstance;

  @BeforeEach
  void setUp() {
    connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
    connectionFactory.afterPropertiesSet();
    redisTemplate = new StringRedisTemplate(connectionFactory);
    redisTemplate.afterPropertiesSet();
    prefix = "test:auth:" + UUID.randomUUID() + ":";
    firstInstance = new RedisOneTimeTokenStore(redisTemplate, prefix);
    secondInstance = new RedisOneTimeTokenStore(redisTemplate, prefix);
  }

  @AfterEach
  void tearDown() {
    redisTemplate.delete(redisTemplate.keys(prefix + "*"));
    connectionFactory.destroy();
  }

  @Test
  void restoreAttemptsKeepAFixedWindowAndRepairMissingExpiry() {
    var limiter = new AccountRestoreAttemptLimiter(redisTemplate, 2, Duration.ofMinutes(15));
    var username = UUID.randomUUID().toString();
    try {
      assertThat(limiter.tryAcquire(username)).isTrue();
      var keys = redisTemplate.keys("userservice:account-restore:attempts:*");
      assertThat(keys).hasSize(1);
      var key = keys.iterator().next();
      assertThat(redisTemplate.getExpire(key)).isBetween(1L, 900L);
      redisTemplate.expire(key, Duration.ofSeconds(60));
      assertThat(limiter.tryAcquire(username)).isTrue();
      assertThat(redisTemplate.getExpire(key)).isBetween(1L, 60L);
      redisTemplate.persist(key);
      assertThat(limiter.tryAcquire(username)).isFalse();
      assertThat(redisTemplate.getExpire(key)).isBetween(1L, 900L);
    } finally {
      limiter.reset(username);
    }
  }

  @Test
  void tokenCreatedByOneInstanceIsConsumedExactlyOnceByAnother() {
    Instant expiresAt = Instant.ofEpochMilli(Instant.now().plusSeconds(30).toEpochMilli());
    firstInstance.store("magic", "token-a", "account-a", expiresAt, false);

    assertThat(secondInstance.claim("magic", "token-a"))
        .contains(new OneTimeTokenStore.TokenClaim("account-a", expiresAt));
    assertThat(firstInstance.claim("magic", "token-a")).isEmpty();
  }

  @Test
  void newerSinglePerSubjectTokenInvalidatesOlderTokenAcrossInstances() {
    Instant expiresAt = Instant.ofEpochMilli(Instant.now().plusSeconds(30).toEpochMilli());
    firstInstance.store("reset", "old-token", "account-a", expiresAt, true);
    secondInstance.store("reset", "new-token", "account-a", expiresAt, true);

    assertThat(firstInstance.claim("reset", "old-token")).isEmpty();
    assertThat(firstInstance.claim("reset", "new-token"))
        .contains(new OneTimeTokenStore.TokenClaim("account-a", expiresAt));
  }

  @Test
  void claimCanBeRestoredOnlyForItsRemainingTtl() {
    // The TTL must outlive the store/claim/restore round-trips on a slow CI runner; only the
    // final await depends on the token actually expiring.
    Instant expiresAt = Instant.ofEpochMilli(Instant.now().plusSeconds(3).toEpochMilli());
    firstInstance.store("reset", "retry-token", "account-a", expiresAt, true);
    OneTimeTokenStore.TokenClaim claim = secondInstance.claim("reset", "retry-token").orElseThrow();

    secondInstance.restore("reset", "retry-token", claim, true);
    assertThat(firstInstance.claim("reset", "retry-token")).contains(claim);

    firstInstance.restore("reset", "retry-token", claim, true);
    await()
        .atMost(Duration.ofSeconds(6))
        .untilAsserted(() -> assertThat(secondInstance.claim("reset", "retry-token")).isEmpty());
  }

  @Test
  void restoringAnOlderClaimCannotInvalidateANewerToken() {
    Instant expiresAt = Instant.ofEpochMilli(Instant.now().plusSeconds(30).toEpochMilli());
    firstInstance.store("reset", "old-token", "account-a", expiresAt, true);
    OneTimeTokenStore.TokenClaim oldClaim =
        secondInstance.claim("reset", "old-token").orElseThrow();
    secondInstance.store("reset", "new-token", "account-a", expiresAt, true);

    assertThat(firstInstance.restore("reset", "old-token", oldClaim, true)).isFalse();
    assertThat(firstInstance.claim("reset", "old-token")).isEmpty();
    assertThat(firstInstance.claim("reset", "new-token")).contains(oldClaim);
  }
}
