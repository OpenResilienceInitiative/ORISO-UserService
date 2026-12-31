package de.caritas.cob.userservice.api.testutil;

import java.util.TimeZone;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Runs each test with a JVM default zone far from UTC, so a comparison of server-local time with a
 * stored UTC time fails instead of passing on a UTC host (ORISO-UserService#1158).
 */
public class NonUtcDefaultZone implements BeforeEachCallback, AfterEachCallback {

  private final String zone;
  private TimeZone previous;

  public NonUtcDefaultZone(String zone) {
    this.zone = zone;
  }

  @Override
  public void beforeEach(ExtensionContext context) {
    previous = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone(zone));
  }

  @Override
  public void afterEach(ExtensionContext context) {
    TimeZone.setDefault(previous);
  }
}
