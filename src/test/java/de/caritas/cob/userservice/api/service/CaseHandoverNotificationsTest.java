package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class CaseHandoverNotificationsTest {
  private final EventNotificationService events = mock(EventNotificationService.class);
  private final MatrixSessionSystemMessageService cards =
      mock(MatrixSessionSystemMessageService.class);
  private final CaseHandoverNotifications notifications =
      new CaseHandoverNotifications(events, cards, new ConsultantDisplayNameResolver());

  @Test
  void failedDeliveriesKeepOtherRecipientsAndOmitSensitiveDetailsFromWarnings() {
    var session = new Session();
    session.setId(987654321L);
    session.setTenantId(7L);
    var recipient = new Consultant();
    recipient.setId("recipient");
    var initiator = new Consultant();
    initiator.setId("initiator");
    var offer =
        CaseHandoverRequest.builder()
            .id(42L)
            .session(session)
            .requesterConsultant(recipient)
            .initiatorConsultant(initiator)
            .build();
    doThrow(new IllegalStateException("private-recipient"))
        .when(events)
        .createEventOnce(
            any(), eq("recipient"), any(), any(), any(), any(), any(), any(), any(), any());
    doThrow(new IllegalArgumentException("private-room"))
        .when(cards)
        .postCaseHandoverGrantedMessage(eq(session), any(), any(), any());
    var logger = (Logger) LoggerFactory.getLogger(CaseHandoverNotifications.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      notifications.offerWithdrawn(offer);
      notifications.reassigned(session, "Display", false, "Notice");
      verify(events)
          .createEventOnce(
              eq("case-handover-offer-withdrawn:42:requester"),
              eq("initiator"),
              eq("case.handover.offer.withdrawn"),
              any(),
              any(),
              any(),
              any(),
              any(),
              eq(987654321L),
              eq(7L));
      assertThat(appender.list)
          .hasSize(2)
          .allSatisfy(
              entry -> {
                assertThat(entry.getFormattedMessage())
                    .doesNotContain("private-recipient", "private-room", "987654321");
                assertThat(entry.getThrowableProxy()).isNull();
              });
      assertThat(appender.list.getFirst().getFormattedMessage()).contains("IllegalStateException");
      assertThat(appender.list.getLast().getFormattedMessage())
          .contains("IllegalArgumentException");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }
}
