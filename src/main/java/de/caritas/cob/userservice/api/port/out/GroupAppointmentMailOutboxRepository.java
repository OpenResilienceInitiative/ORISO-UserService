package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface GroupAppointmentMailOutboxRepository
    extends CrudRepository<GroupAppointmentMailOutbox, Long> {
  boolean
      existsBySeriesIdAndOccurrenceIndexAndOccurrenceRevisionAndEventTypeAndRecipientRoleAndRecipientId(
          Long seriesId,
          int occurrenceIndex,
          long occurrenceRevision,
          GroupAppointmentMailOutbox.EventType eventType,
          GroupAppointmentMailOutbox.RecipientRole recipientRole,
          String recipientId);

  boolean
      existsBySeriesIdAndOccurrenceIndexAndOccurrenceRevisionAndRecipientRoleAndRecipientIdAndEventTypeIn(
          Long seriesId,
          int occurrenceIndex,
          long occurrenceRevision,
          GroupAppointmentMailOutbox.RecipientRole recipientRole,
          String recipientId,
          List<GroupAppointmentMailOutbox.EventType> eventTypes);

  boolean existsBySeriesIdAndEventTypeAndStatusIn(
      Long seriesId,
      GroupAppointmentMailOutbox.EventType eventType,
      List<GroupAppointmentMailOutbox.Status> statuses);

  List<GroupAppointmentMailOutbox>
      findTop100ByStatusAndDueAtUtcLessThanEqualAndNextAttemptAtUtcLessThanEqualOrderByDueAtUtcAsc(
          GroupAppointmentMailOutbox.Status status,
          LocalDateTime dueAtUtc,
          LocalDateTime nextAttemptAtUtc);

  @Modifying
  @Query(
      "update GroupAppointmentMailOutbox mail set mail.nextAttemptAtUtc = :nextAttempt, "
          + "mail.failureCount = mail.failureCount + 1 "
          + "where mail.id = :id and mail.status = :pending")
  int deferConfigurationFailure(
      @Param("id") Long id,
      @Param("pending") GroupAppointmentMailOutbox.Status pending,
      @Param("nextAttempt") LocalDateTime nextAttempt);

  @Modifying
  @Query(
      "update GroupAppointmentMailOutbox mail set mail.status = :claimed, "
          + "mail.claimedAt = :claimedAt where mail.id = :id and mail.status = :pending")
  int claim(
      @Param("id") Long id,
      @Param("pending") GroupAppointmentMailOutbox.Status pending,
      @Param("claimed") GroupAppointmentMailOutbox.Status claimed,
      @Param("claimedAt") LocalDateTime claimedAt);
}
