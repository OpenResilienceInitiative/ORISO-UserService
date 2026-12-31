package de.caritas.cob.userservice.api.service.user.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@ExtendWith(MockitoExtension.class)
class AccountRestoreAttemptLimiterTest {

  private static final Duration WINDOW = Duration.ofMinutes(15);

  @Mock private StringRedisTemplate redisTemplate;
  @Mock private ValueOperations<String, String> values;
  private AccountRestoreAttemptLimiter limiter;

  @BeforeEach
  void setUp() {
    limiter = new AccountRestoreAttemptLimiter(redisTemplate, 5, WINDOW);
  }

  @Test
  void theFirstTryStartsTheWindow() {
    when(redisTemplate.opsForValue()).thenReturn(values);
    when(values.increment(anyString())).thenReturn(1L);

    assertThat(limiter.tryAcquire("anna")).isTrue();

    verify(redisTemplate).expire(anyString(), eq(WINDOW));
  }

  @Test
  void allowsTheLastTryAndRefusesTheNext() {
    when(redisTemplate.opsForValue()).thenReturn(values);
    when(values.increment(anyString())).thenReturn(5L, 6L);

    assertThat(limiter.tryAcquire("anna")).isTrue();
    assertThat(limiter.tryAcquire("anna")).isFalse();

    verify(redisTemplate, never()).expire(anyString(), any(Duration.class));
  }

  @Test
  void countsSpellingsOfOneUserNameTogetherAndKeepsTheNameOutOfTheKey() {
    when(redisTemplate.opsForValue()).thenReturn(values);
    when(values.increment(anyString())).thenReturn(2L);

    limiter.tryAcquire("Anna ");
    limiter.tryAcquire("anna");

    ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
    verify(values, org.mockito.Mockito.times(2)).increment(keys.capture());
    assertThat(keys.getAllValues().get(0)).isEqualTo(keys.getAllValues().get(1));
    assertThat(keys.getValue()).doesNotContain("anna");
  }

  @Test
  void failsClosedWhenTheCountIsUnavailable() {
    when(redisTemplate.opsForValue()).thenReturn(values);
    when(values.increment(anyString())).thenReturn(null);

    assertThrows(IllegalStateException.class, () -> limiter.tryAcquire("anna"));
  }

  @Test
  void resetRemovesTheCount() {
    limiter.reset("anna");

    verify(redisTemplate).delete(anyString());
  }
}
