package de.caritas.cob.userservice.api.model;

import de.caritas.cob.userservice.api.service.appointmentcrypto.EncryptedColumn;
import de.caritas.cob.userservice.api.service.appointmentcrypto.FieldEncrypted;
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
import jakarta.persistence.PostLoad;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "calendar_group_appointment")
@Getter
@Setter
public class CalendarGroupAppointment implements FieldEncrypted {

  /** The title is free text (UserService#1947); times stay plaintext, the finders filter them. */
  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<CalendarGroupAppointment>text(
              "title",
              "storedTitle",
              "titleEncrypted",
              CalendarGroupAppointment::getTitle,
              (e, v) -> e.title = v));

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

  @Transient private String title;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "title")
  private String storedTitle;

  /** UTF-8 can take 4 bytes a character: 255 characters plus key version, nonce and tag. */
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "title_enc", length = 1100)
  private byte[] titleEncrypted;

  /** The data key the title is sealed with; empty while it is stored in plaintext. */
  @Setter(AccessLevel.NONE)
  @Column(name = "key_tenant_id")
  private Long keyTenantId;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_version")
  private Integer keyVersion;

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

  /** Clearing the sealed copy too makes a change to null reach the database. */
  public void setTitle(String title) {
    this.title = title;
    this.storedTitle = title;
    this.titleEncrypted = null;
  }

  @PostLoad
  void loadStoredValues() {
    title = storedTitle;
  }

  @Override
  public String cryptoRowId() {
    return String.valueOf(id);
  }

  @Override
  public Long cryptoTenantId() {
    return tenantId;
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }

  public Optional<Seat> invitation(String askerId) {
    return seats.values().stream().filter(s -> s.getAskerId().equals(askerId)).findFirst();
  }
}
