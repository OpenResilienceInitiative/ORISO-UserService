package de.caritas.cob.userservice.api.service;

import org.springframework.stereotype.Service;

/**
 * Compatibility state for the existing master-key update API. Appointment encryption has its own
 * keyring and does not use this value.
 */
@Service
public class DecryptionService {

  private volatile String masterKey = "initialMasterKey";

  public void updateMasterKey(String masterKey) {
    this.masterKey = masterKey;
  }

  public String getMasterKey() {
    return masterKey;
  }
}
