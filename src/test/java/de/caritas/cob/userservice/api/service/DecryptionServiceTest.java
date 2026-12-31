package de.caritas.cob.userservice.api.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class DecryptionServiceTest {

  @Test
  void preservesUpdateApiStateWithoutAnApplicationKey() {
    var service = new DecryptionService();
    assertEquals("initialMasterKey", service.getMasterKey());

    service.updateMasterKey("first");
    assertEquals("first", service.getMasterKey());

    service.updateMasterKey("second");
    assertEquals("second", service.getMasterKey());
    assertEquals("initialMasterKey", new DecryptionService().getMasterKey());
  }
}
