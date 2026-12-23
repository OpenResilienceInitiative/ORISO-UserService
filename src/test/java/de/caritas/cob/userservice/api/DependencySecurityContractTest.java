package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.springframework.boot.security.autoconfigure.SecurityProperties;
import org.springframework.data.util.Version;

class DependencySecurityContractTest {

  @Test
  void httpCoreMustStayOnTheFixedStableRelease() throws IOException {
    assertThat(Files.readString(Path.of("pom.xml")))
        .contains("<httpcore5.version>5.4.3</httpcore5.version>");
  }

  @Test
  void bootSecurityMustUseAPatchedRelease() {
    String resolved = SecurityProperties.class.getPackage().getImplementationVersion();
    assertThat(resolved).matches("[0-9]+[.][0-9]+[.][0-9]+");
    String minimum = resolved.startsWith("4.0.") ? "4.0.10" : "4.1.3";
    assertThat(Version.parse(resolved)).isGreaterThanOrEqualTo(Version.parse(minimum));
  }

  @Test
  void tomcatMustStayOnTheFixedEmbeddedRelease() {
    String resolved = Tomcat.class.getPackage().getImplementationVersion();
    assertThat(resolved).matches("[0-9]+[.][0-9]+[.][0-9]+");
    assertThat(Version.parse(resolved)).isGreaterThanOrEqualTo(Version.parse("11.0.29"));
  }

  @Test
  void httpClientMustStayOnTheFixedRelease() throws IOException {
    assertThat(Files.readString(Path.of("pom.xml")))
        .contains("<httpclient5.version>5.6.4</httpclient5.version>");
  }
}
