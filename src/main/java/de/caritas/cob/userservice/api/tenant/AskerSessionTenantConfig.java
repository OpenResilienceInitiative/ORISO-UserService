package de.caritas.cob.userservice.api.tenant;

import de.caritas.cob.userservice.api.port.out.SessionRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.handler.MappedInterceptor;

/** Without tenants there is no other Träger a conversation could belong to. */
@Configuration
@ConditionalOnProperty(name = "multitenancy.enabled", havingValue = "true")
class AskerSessionTenantConfig {

  @Bean
  MappedInterceptor askerSessionTenant(
      SessionRepository sessions,
      ServingTenant servingTenant,
      OwnAskerFilterParameterResolver ownAsker) {
    return new MappedInterceptor(
        null, new AskerSessionTenantInterceptor(sessions, servingTenant, ownAsker));
  }
}
