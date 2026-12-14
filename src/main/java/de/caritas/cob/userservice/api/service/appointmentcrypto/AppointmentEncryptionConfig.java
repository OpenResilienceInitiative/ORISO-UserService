package de.caritas.cob.userservice.api.service.appointmentcrypto;

import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Wires the appointment field encryption of ADR-042 §4 (UserService#1880). On when {@code
 * appointment.encryption.enabled} is true; then a missing or malformed master key stops the start,
 * rather than writing appointments that nobody can read later.
 */
@Configuration
@ConditionalOnProperty(name = "appointment.encryption.enabled", havingValue = "true")
public class AppointmentEncryptionConfig {

  @Bean
  MasterKey appointmentMasterKey(
      @Value("${appointment.encryption.master-key:}") String masterKey,
      @Value("${appointment.encryption.master-key-id:1}") String masterKeyId) {
    return MasterKey.of(masterKey, masterKeyId);
  }

  @Bean
  DataKeyStore appointmentDataKeyStore(
      AppointmentDataKeyRepository repository,
      EntityManager entityManager,
      PlatformTransactionManager transactionManager) {
    return new JpaDataKeyStore(repository, entityManager, transactionManager);
  }

  @Bean
  AppointmentKeyring appointmentKeyring(
      MasterKey masterKey,
      @Value("${appointment.encryption.previous-master-key:}") String previousMasterKey,
      @Value("${appointment.encryption.previous-master-key-id:}") String previousMasterKeyId,
      DataKeyStore store,
      Clock clock) {
    var keyOnly = previousMasterKey.isBlank() != previousMasterKeyId.isBlank();
    if (keyOnly) {
      throw new IllegalStateException(
          "appointment.encryption.previous-master-key and previous-master-key-id go together");
    }
    var previous =
        previousMasterKey.isBlank() ? null : MasterKey.of(previousMasterKey, previousMasterKeyId);
    return new AppointmentKeyring(masterKey, previous, store, clock);
  }

  /** Stops the start when the stored data keys do not open with the configured master keys. */
  @Bean
  ApplicationRunner appointmentMasterKeyCheck(AppointmentKeyring keyring) {
    return arguments -> keyring.checkMasterKeys();
  }

  @Bean
  BlockerFingerprint appointmentBlockerFingerprint(MasterKey masterKey) {
    return BlockerFingerprint.withKey(masterKey.derive(BlockerFingerprint.PURPOSE));
  }

  @Bean
  AppointmentFieldCipher appointmentFieldCipher(AppointmentKeyring keyring) {
    return new AppointmentFieldCipher(keyring);
  }
}
