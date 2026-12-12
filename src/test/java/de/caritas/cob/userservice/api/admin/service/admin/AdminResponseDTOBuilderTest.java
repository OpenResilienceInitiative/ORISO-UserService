package de.caritas.cob.userservice.api.admin.service.admin;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.Admin;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AdminResponseDTOBuilderTest {

  /**
   * #1481: the agency-admin delete now removes only agency admins. The links of a created, read or
   * updated admin must name the endpoints of its own kind.
   */
  @ParameterizedTest
  @CsvSource({
    "AGENCY, /useradmin/agencyadmins/admin-id",
    "TENANT, /useradmin/tenantadmins/admin-id",
    "STATISTICS, /useradmin/statisticsreaders/admin-id"
  })
  void buildAgencyAdminResponseDTO_Should_LinkToTheEndpointsOfTheAdminsKind(
      Admin.AdminType type, String expectedPath) {
    var admin = new Admin();
    admin.setId("admin-id");
    admin.setType(type);

    var links = AdminResponseDTOBuilder.getInstance(admin).buildAgencyAdminResponseDTO().getLinks();

    assertThat(
            List.of(links.getSelf(), links.getUpdate(), links.getDelete()).stream()
                .map(link -> URI.create(link.getHref()).getPath())
                .toList())
        .containsOnly(expectedPath);
  }

  @org.junit.jupiter.api.Test
  void buildAgencyAdminResponseDTO_Should_KeepTheAgencyAdminLinks_When_TheTypeIsUnknown() {
    var admin = new Admin();
    admin.setId("admin-id");

    var links = AdminResponseDTOBuilder.getInstance(admin).buildAgencyAdminResponseDTO().getLinks();

    assertThat(URI.create(links.getDelete().getHref()).getPath())
        .isEqualTo("/useradmin/agencyadmins/admin-id");
  }
}
