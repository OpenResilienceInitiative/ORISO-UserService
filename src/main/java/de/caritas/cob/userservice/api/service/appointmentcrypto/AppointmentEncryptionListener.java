package de.caritas.cob.userservice.api.service.appointmentcrypto;

import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceException;
import java.nio.charset.StandardCharsets;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PostLoadEvent;
import org.hibernate.event.spi.PostLoadEventListener;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.hibernate.event.spi.PreUpdateEvent;
import org.hibernate.event.spi.PreUpdateEventListener;
import org.hibernate.persister.entity.EntityPersister;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Seals and opens the appointment values of {@link FieldEncrypted} entities (ADR-042 §4,
 * UserService#1880).
 *
 * <p>Hibernate events, not JPA callbacks: the row id is bound into every value, and a JPA
 * {@code @PrePersist} runs before Hibernate generates it. The state array of an insert or update is
 * what Hibernate writes and keeps as the loaded snapshot, so a value set here is stored and does
 * not make the entity look changed on the next flush.
 *
 * <p>While encryption is on, a write stores the encrypted columns and clears the plaintext ones.
 * While it is off, a write stores the plaintext and clears the encrypted columns, so a row never
 * holds two different values. Reading an encrypted row needs the key, also when encryption has been
 * switched off since: the service then refuses rather than showing no time.
 */
@Component
public class AppointmentEncryptionListener
    implements PreInsertEventListener, PreUpdateEventListener, PostLoadEventListener {

  private static final long DEFAULT_TENANT = 0L;

  private final ObjectProvider<AppointmentFieldCipher> cipher;

  public AppointmentEncryptionListener(
      ObjectProvider<AppointmentFieldCipher> cipher, EntityManagerFactory entityManagerFactory) {
    this.cipher = cipher;
    var registry =
        entityManagerFactory
            .unwrap(SessionFactoryImplementor.class)
            .getServiceRegistry()
            .requireService(EventListenerRegistry.class);
    registry.appendListeners(EventType.PRE_INSERT, this);
    registry.appendListeners(EventType.PRE_UPDATE, this);
    registry.appendListeners(EventType.POST_LOAD, this);
  }

  @Override
  public boolean onPreInsert(PreInsertEvent event) {
    if (event.getEntity() instanceof FieldEncrypted entity) {
      seal(entity, event.getPersister(), event.getState());
    }
    return false;
  }

  @Override
  public boolean onPreUpdate(PreUpdateEvent event) {
    if (event.getEntity() instanceof FieldEncrypted entity) {
      seal(entity, event.getPersister(), event.getState());
    }
    return false;
  }

  @Override
  public void onPostLoad(PostLoadEvent event) {
    if (event.getEntity() instanceof FieldEncrypted entity) {
      open(entity, event.getPersister());
    }
  }

  private void seal(FieldEncrypted entity, EntityPersister persister, Object[] state) {
    var fieldCipher = cipher.getIfAvailable();
    var tenant = fieldCipher == null ? null : tenantOf(entity);
    // One key for the whole row: key_version names every field of it.
    DataKey rowKey = null;
    Integer version = null;
    for (var column : entity.encryptedColumns()) {
      var value = column.readFrom(entity);
      if (value == null && column.mandatory()) {
        throw new PersistenceException(
            persister.getEntityName() + "." + column.column() + " must not be empty");
      }
      byte[] sealed = null;
      Object stored = value;
      if (fieldCipher != null) {
        stored = null;
        if (value != null) {
          if (rowKey == null) {
            rowKey = fieldCipher.currentKey(tenant);
          }
          sealed =
              fieldCipher.encrypt(
                  rowKey,
                  tenant,
                  entity.cryptoRowId(),
                  column.column(),
                  column.encode().apply(value).getBytes(StandardCharsets.UTF_8));
          version = rowKey.version();
        }
      }
      set(persister, entity, state, column.storedProperty(), stored);
      set(persister, entity, state, column.encryptedProperty(), sealed);
    }
    set(persister, entity, state, FieldEncrypted.KEY_TENANT, version == null ? null : tenant);
    set(persister, entity, state, FieldEncrypted.KEY_VERSION, version);
  }

  private void open(FieldEncrypted entity, EntityPersister persister) {
    for (var column : entity.encryptedColumns()) {
      var sealed =
          (byte[]) persister.getValue(entity, index(persister, column.encryptedProperty()));
      if (sealed == null) {
        continue;
      }
      var fieldCipher = cipher.getIfAvailable();
      if (fieldCipher == null) {
        throw new AppointmentCryptoException(
            "An appointment is stored encrypted, but appointment encryption is switched off");
      }
      var tenant = entity.getKeyTenantId() == null ? DEFAULT_TENANT : entity.getKeyTenantId();
      var text =
          new String(
              fieldCipher.decrypt(tenant, entity.cryptoRowId(), column.column(), sealed),
              StandardCharsets.UTF_8);
      column.writeTo(entity, column.decode().apply(text));
    }
  }

  /**
   * Marks a loaded row as changed, so the next flush seals it again with the current key: the
   * backfill of plaintext rows and the re-encryption after a rotation.
   */
  public static void markForResealing(SessionImplementor session, Object entity, Long tenant) {
    var persister = session.getEntityPersister(null, entity);
    persister.setValue(entity, index(persister, FieldEncrypted.KEY_VERSION), -1);
    if (tenant != null) {
      persister.setValue(entity, index(persister, FieldEncrypted.KEY_TENANT), tenant);
    }
  }

  private static long tenantOf(FieldEncrypted entity) {
    if (entity.getKeyTenantId() != null) {
      return entity.getKeyTenantId();
    }
    return entity.cryptoTenantId() == null ? DEFAULT_TENANT : entity.cryptoTenantId();
  }

  private static void set(
      EntityPersister persister, Object entity, Object[] state, String property, Object value) {
    var index = index(persister, property);
    state[index] = value;
    persister.setValue(entity, index, value);
  }

  private static int index(EntityPersister persister, String property) {
    var names = persister.getPropertyNames();
    for (int i = 0; i < names.length; i++) {
      if (names[i].equals(property)) {
        return i;
      }
    }
    throw new IllegalStateException(
        persister.getEntityName() + " maps no property " + property + " for encryption");
  }
}
