package de.caritas.cob.userservice.api.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.keycloak.ServiceTokenRenewal;
import de.caritas.cob.userservice.api.config.observability.OutboundHttpMetrics;
import java.time.Clock;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.PropertySource;
import org.springframework.context.annotation.PropertySources;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.client.RestTemplate;

/** Contains some general spring boot application configurations */
@Configuration
@ComponentScan(basePackages = {"de.caritas.cob.userservice"})
@PropertySources({@PropertySource("classpath:messages.properties")})
public class AppConfig {

  /**
   * Activate the messages.properties for validation messages
   *
   * @param messageSource
   * @return
   */
  @Bean
  public LocalValidatorFactoryBean validator(MessageSource messageSource) {
    LocalValidatorFactoryBean validatorFactoryBean = new LocalValidatorFactoryBean();
    validatorFactoryBean.setValidationMessageSource(messageSource);
    return validatorFactoryBean;
  }

  // RestTemplate Bean
  @Bean
  @Primary
  public RestTemplate restTemplate(
      RestTemplateBuilder builder,
      OutboundHttpMetrics outboundHttpMetrics,
      ServiceTokenRenewal serviceTokenRenewal) {
    var restTemplate =
        builder
            .requestFactoryBuilder(ClientHttpRequestFactoryBuilder.jdk())
            .connectTimeout(RestTemplateTimeouts.CONNECT_TIMEOUT)
            .readTimeout(RestTemplateTimeouts.READ_TIMEOUT)
            .build();
    outboundHttpMetrics.customize(restTemplate);
    // Outermost, so that the metrics count the rejected attempt and the repeated one.
    restTemplate.getInterceptors().add(0, serviceTokenRenewal);
    return restTemplate;
  }

  @Bean("matrixLongPollRestTemplate")
  public RestTemplate matrixLongPollRestTemplate(
      RestTemplateBuilder builder, OutboundHttpMetrics outboundHttpMetrics) {
    var restTemplate =
        builder
            .requestFactoryBuilder(ClientHttpRequestFactoryBuilder.jdk())
            .connectTimeout(RestTemplateTimeouts.CONNECT_TIMEOUT)
            .readTimeout(RestTemplateTimeouts.MATRIX_LONG_POLL_READ_TIMEOUT)
            .build();
    outboundHttpMetrics.customize(restTemplate);
    return restTemplate;
  }

  @Bean
  public Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  public ObjectMapper objectMapper() {
    return new ObjectMapper().findAndRegisterModules();
  }
}
