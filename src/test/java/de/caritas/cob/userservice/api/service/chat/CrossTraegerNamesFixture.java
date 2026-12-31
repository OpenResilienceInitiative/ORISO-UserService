package de.caritas.cob.userservice.api.service.chat;

import de.caritas.cob.userservice.api.tenant.OwnAskerFilterParameterResolver;
import de.caritas.cob.userservice.api.tenant.TenantFilterParameterResolver;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

/** {@link CrossTraegerNames} for tests that build their services by hand. */
public final class CrossTraegerNamesFixture {

  private CrossTraegerNamesFixture() {}

  /** As with multitenancy off: every counsellor is named, as before the rule. */
  public static CrossTraegerNames unrestricted() {
    var resolver = new TenantFilterParameterResolver();
    ReflectionTestUtils.setField(resolver, "multitenancyEnabled", false);
    return new CrossTraegerNames(
        resolver, Mockito.mock(MembersOnlyChatAccess.class), new OwnAskerFilterParameterResolver());
  }

  /** As in production with multitenancy on: the caller's tenant context decides. */
  public static CrossTraegerNames tenantFiltered(MembersOnlyChatAccess membersOnly) {
    return new CrossTraegerNames(
        new TenantFilterParameterResolver(), membersOnly, new OwnAskerFilterParameterResolver());
  }
}
