package de.caritas.cob.userservice.api.service.appointmentcrypto;

import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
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
  AppointmentKeyring appointmentKeyring(MasterKey masterKey, DataKeyStore store, Clock clock) {
    return new AppointmentKeyring(masterKey, store, clock);
  }

  @Bean
  AppointmentFieldCipher appointmentFieldCipher(AppointmentKeyring keyring) {
    return new AppointmentFieldCipher(keyring);
  }
}
