package de.caritas.cob.userservice.api.config.observability;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationPredicate;
import java.util.Locale;
import java.util.Set;
import net.ttddyy.observation.tracing.QueryContext;
import net.ttddyy.observation.tracing.QueryObservationConvention;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Database calls as trace spans with system and operation; the library itself adds the database's
 * name, host and port. Its default would also export the SQL text, which can contain personal data.
 */
@Configuration
public class DatabaseSpanConvention implements QueryObservationConvention {

  private static final Set<String> OPERATIONS = Set.of("SELECT", "INSERT", "UPDATE", "DELETE");

  /**
   * Scheduled tasks poll the database all day; their spans would outnumber all others.
   * {@code @Async} work is left out too: it does not carry the trace of its request.
   */
  @Bean
  ObservationPredicate databaseSpansOnlyInsideRequests() {
    return (name, context) ->
        !(context instanceof QueryContext) || RequestContextHolder.getRequestAttributes() != null;
  }

  @Override
  public String getContextualName(QueryContext context) {
    return operation(context);
  }

  /** SigNoz draws the service map from {@code db.system}, not the newer {@code db.system.name}. */
  @Override
  public KeyValues getLowCardinalityKeyValues(QueryContext context) {
    return KeyValues.of("db.system", "mariadb", "db.operation", operation(context));
  }

  @Override
  public KeyValues getHighCardinalityKeyValues(QueryContext context) {
    return KeyValues.empty();
  }

  private static String operation(QueryContext context) {
    if (context.getQueries().isEmpty()) {
      return "OTHER";
    }
    var first = context.getQueries().get(0).strip().split("\\s", 2)[0].toUpperCase(Locale.ROOT);
    return OPERATIONS.contains(first) ? first : "OTHER";
  }
}
