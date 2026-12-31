package de.caritas.cob.userservice.api.service.user.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

@ExtendWith(MockitoExtension.class)
class AccountRestoreAttemptLimiterTest {

  private static final Duration WINDOW = Duration.ofMinutes(15);

  @Mock private StringRedisTemplate redisTemplate;
  private AccountRestoreAttemptLimiter limiter;

  @BeforeEach
  void setUp() {
    limiter = new AccountRestoreAttemptLimiter(redisTemplate, 5, WINDOW);
  }

  @Test
  void allowsTheLastTryAndRefusesTheNext() {
    when(redisTemplate.execute(
            eq(AccountRestoreAttemptLimiter.COUNT_ATTEMPT), anyList(), eq("900000")))
        .thenReturn(1L, 5L, 6L);

    assertThat(limiter.tryAcquire("anna")).isTrue();
    assertThat(limiter.tryAcquire("anna")).isTrue();
    assertThat(limiter.tryAcquire("anna")).isFalse();
  }

  @Test
  void countsSpellingsOfOneUserNameTogetherAndKeepsTheNameOutOfTheKey() {
    when(redisTemplate.execute(
            eq(AccountRestoreAttemptLimiter.COUNT_ATTEMPT), anyList(), eq("900000")))
        .thenReturn(2L);

    limiter.tryAcquire("Anna ");
    limiter.tryAcquire("anna");

    limiter.tryAcquire("other");
    ArgumentCaptor<List<String>> keys = ArgumentCaptor.captor();
    verify(redisTemplate, org.mockito.Mockito.times(3))
        .execute(eq(AccountRestoreAttemptLimiter.COUNT_ATTEMPT), keys.capture(), eq("900000"));
    assertThat(keys.getAllValues().get(0)).isEqualTo(keys.getAllValues().get(1));
    var key = keys.getAllValues().getFirst().getFirst();
    assertThat(key).doesNotContain("anna").isNotEqualTo(keys.getValue().getFirst());
    limiter.reset("anna");
    verify(redisTemplate).delete(key);
  }

  @Test
  void failsClosedWhenTheCountIsUnavailable() {
    assertThrows(IllegalStateException.class, () -> limiter.tryAcquire("anna"));
  }

  @Test
  void failsClosedWhenRedisFails() {
    when(redisTemplate.execute(
            eq(AccountRestoreAttemptLimiter.COUNT_ATTEMPT), anyList(), eq("900000")))
        .thenThrow(new IllegalStateException("Redis unavailable"));
    assertThrows(IllegalStateException.class, () -> limiter.tryAcquire("anna"));
  }
}
