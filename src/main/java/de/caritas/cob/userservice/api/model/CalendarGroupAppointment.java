package de.caritas.cob.userservice.api.model;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "calendar_group_appointment")
@Getter
@Setter
public class CalendarGroupAppointment {
  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @JdbcTypeCode(SqlTypes.CHAR)
  private UUID id;

  @Column(name = "owner_id")
  private String ownerId;

  @Column(name = "tenant_id")
  private Long tenantId;

  @Column(name = "start_time")
  private Instant start;

  @Column(name = "end_time")
  private Instant end;

  @Enumerated(EnumType.STRING)
  private SessionAppointment.Kind kind;

  private String title;

  @Column(name = "chat_id")
  private Long chatId;

  @Column(name = "matrix_room_id")
  private String matrixRoomId;

  @ElementCollection
  @CollectionTable(name = "calendar_group_seat", joinColumns = @JoinColumn(name = "appointment_id"))
  @MapKeyColumn(name = "session_id")
  private Map<Long, Seat> seats = new LinkedHashMap<>();

  public enum Answer {
    PENDING,
    CONFIRMED,
    DECLINED
  }

  @Embeddable
  @Getter
  @Setter
  public static class Seat {
    @Column(name = "asker_id")
    private String askerId;

    @Enumerated(EnumType.STRING)
    private Answer answer = Answer.PENDING;
  }

  public Optional<Seat> invitation(String askerId) {
    return seats.values().stream().filter(s -> s.getAskerId().equals(askerId)).findFirst();
  }
}
