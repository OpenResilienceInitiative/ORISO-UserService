package de.caritas.cob.userservice.api.workflow.inviteretention.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * A failing batch ends its stage for this run without stopping the other one (UserService#1026).
 */
@ExtendWith(MockitoExtension.class)
class InviteMailRetentionServiceTest {

  @Mock private InviteEmailDeliveryRepository deliveries;
  @Mock private PlatformTransactionManager transactionManager;

  private InviteMailRetentionService retention;

  @BeforeEach
  void setUp() {
    retention = new InviteMailRetentionService(deliveries, transactionManager);
    ReflectionTestUtils.setField(retention, "bodyRetentionDays", 30L);
    ReflectionTestUtils.setField(retention, "rowRetentionDays", 365L);
    ReflectionTestUtils.setField(retention, "batchSize", 2);
    ReflectionTestUtils.setField(retention, "maxBatches", 10);
    when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
  }

  @Test
  void aFailingDeletion_Should_StopTheRowStage_AndStillRunTheBodyStage() {
    when(deliveries.findIdsPastRowRetention(any(), any(), any(), any()))
        .thenReturn(List.of(1L, 2L));
    when(deliveries.deleteByIdIn(List.of(1L, 2L)))
        .thenReturn(2)
        .thenThrow(new IllegalStateException("db"));
    when(deliveries.findIdsWithMailTextCreatedBefore(any(), any())).thenReturn(List.of(3L));
    when(deliveries.clearMailTextByIdIn(List.of(3L))).thenReturn(1);

    var result = retention.purge();

    assertThat(result.deleted()).isEqualTo(2);
    assertThat(result.blanked()).isEqualTo(1);
    verify(deliveries, times(2)).deleteByIdIn(any());
  }

  @Test
  void aFailingLookup_Should_StopItsStageAtOnce() {
    when(deliveries.findIdsPastRowRetention(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("db"));
    when(deliveries.findIdsWithMailTextCreatedBefore(any(), any()))
        .thenThrow(new IllegalStateException("db"));

    var result = retention.purge();

    assertThat(result.deleted()).isZero();
    assertThat(result.blanked()).isZero();
    verify(deliveries, never()).deleteByIdIn(any());
    verify(deliveries, never()).clearMailTextByIdIn(any());
  }
}
