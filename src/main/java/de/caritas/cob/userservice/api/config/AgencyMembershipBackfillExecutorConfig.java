package de.caritas.cob.userservice.api.config;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Dedicated workers for durable Matrix membership maintenance. */
@Configuration
public class AgencyMembershipBackfillExecutorConfig {

  public static final String EXECUTOR_BEAN = "agencyMembershipBackfillExecutor";

  public static final String REVOCATION_EXECUTOR_BEAN = "agencyEnquiryRevocationExecutor";

  @Bean(name = REVOCATION_EXECUTOR_BEAN)
  public ThreadPoolTaskExecutor agencyEnquiryRevocationExecutor() {
    return singleWorker("enquiry-revocation-");
  }

  @Bean(name = EXECUTOR_BEAN)
  public ThreadPoolTaskExecutor agencyMembershipBackfillExecutor() {
    return singleWorker("dept-membership-");
  }

  private static ThreadPoolTaskExecutor singleWorker(String threadNamePrefix) {
    var executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(1);
    executor.setMaxPoolSize(1);
    executor.setQueueCapacity(0);
    executor.setThreadNamePrefix(threadNamePrefix);
    executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
    return executor;
  }
}
