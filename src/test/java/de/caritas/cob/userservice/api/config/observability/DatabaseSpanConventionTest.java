package de.caritas.cob.userservice.api.config.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.sql.DataSource;
import net.ttddyy.observation.boot.autoconfigure.DataSourceObservationAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration;
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ContextConsumer;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Runs with the real application.properties, so a changed setting cannot bring SQL text back. */
class DatabaseSpanConventionTest {

  private static final String PERSON = "synthetic.person";

  private final List<SpanData> spans = new ArrayList<>();
  private final MeterRegistry meters = new SimpleMeterRegistry();

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withConfiguration(
              AutoConfigurations.of(
                  DataSourceAutoConfiguration.class,
                  ObservationAutoConfiguration.class,
                  OpenTelemetrySdkAutoConfiguration.class,
                  OpenTelemetryTracingAutoConfiguration.class,
                  MicrometerTracingAutoConfiguration.class,
                  DataSourceObservationAutoConfiguration.class))
          .withPropertyValues(
              "spring.datasource.url=jdbc:h2:mem:db-spans",
              "spring.datasource.username=sa",
              "spring.datasource.password=",
              "spring.datasource.driver-class-name=org.h2.Driver",
              "management.tracing.sampling.probability=1.0")
          .withUserConfiguration(SpanTextRedactionConfig.class, DatabaseSpanConvention.class)
          .withBean(
              DefaultMeterObservationHandler.class,
              () -> new DefaultMeterObservationHandler(meters))
          .withBean(SpanExporter.class, RecordingExporter::new);

  @Test
  void queriesBecomeClientSpansThatSigNozCanPutOnTheServiceMap() {
    run(jdbc -> jdbc.queryForList("select 1"));

    assertThat(spans).hasSize(1);
    var span = spans.get(0);
    assertThat(span.getKind()).isEqualTo(SpanKind.CLIENT);
    assertThat(span.getName()).isEqualTo("SELECT");
    assertThat(span.getAttributes().get(AttributeKey.stringKey("db.system"))).isEqualTo("mariadb");
    assertThat(span.getAttributes().get(AttributeKey.stringKey("db.operation")))
        .isEqualTo("SELECT");
    assertThat(span.getAttributes().asMap().keySet())
        .extracting(AttributeKey::getKey)
        .containsExactlyInAnyOrder("db.system", "db.operation", "peer.service");
  }

  @Test
  void queriesBelongToTheTraceOfTheirRequest() {
    runInContext(
        context ->
            Observation.createNotStarted("request", context.getBean(ObservationRegistry.class))
                .observe(() -> jdbc(context).queryForList("select 1")));

    assertThat(spans).extracting(SpanData::getName).containsExactly("SELECT", "request");
    assertThat(spans.get(0).getTraceId()).isEqualTo(spans.get(1).getTraceId());
    assertThat(spans.get(0).getParentSpanId()).isEqualTo(spans.get(1).getSpanId());
  }

  @Test
  void databaseErrorsReachTheCallerUnchanged() {
    runInContext(
        context -> {
          var connection = context.getBean(DataSource.class).getConnection();
          var statement = connection.createStatement();
          connection.close();
          assertThatThrownBy(() -> statement.executeQuery("select 1"))
              .isInstanceOf(SQLException.class);
        });
  }

  @Test
  void sqlTextAndValuesNeverReachSpansOrMetrics() {
    run(
        jdbc -> {
          jdbc.execute("create table person (name varchar(50) primary key)");
          jdbc.update("insert into person values ('" + PERSON + "')");
          jdbc.queryForList("select * from person where name = ?", PERSON);
          assertThatThrownBy(() -> jdbc.update("insert into person values (?)", PERSON))
              .hasMessageContaining(PERSON);
        });

    assertThat(spans).hasSize(4);
    assertThat(spans)
        .allSatisfy(
            span ->
                assertThat(span.toString() + span.getEvents() + span.getStatus())
                    .doesNotContain(PERSON)
                    .doesNotContainIgnoringCase("person"));
    assertThat(meters.getMeters().stream().map(meter -> meter.getId().toString()).toList())
        .isNotEmpty()
        .noneMatch(id -> id.contains("person"));
  }

  @Test
  void backgroundTasksAreNotTraced() {
    RequestContextHolder.resetRequestAttributes();

    run(jdbc -> jdbc.queryForList("select 1"));

    assertThat(spans).isEmpty();
  }

  @BeforeEach
  void insideRequest() {
    RequestContextHolder.setRequestAttributes(
        new ServletRequestAttributes(new MockHttpServletRequest()));
  }

  @AfterEach
  void requestDone() {
    RequestContextHolder.resetRequestAttributes();
  }

  private static JdbcTemplate jdbc(ApplicationContext context) {
    return new JdbcTemplate(context.getBean(DataSource.class));
  }

  private void run(Consumer<JdbcTemplate> work) {
    runInContext(context -> work.accept(jdbc(context)));
  }

  private void runInContext(ContextConsumer<AssertableApplicationContext> work) {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          work.accept(context);
          context.getBean(SdkTracerProvider.class).forceFlush().join(5, TimeUnit.SECONDS);
        });
  }

  private final class RecordingExporter implements SpanExporter {

    @Override
    public CompletableResultCode export(Collection<SpanData> batch) {
      spans.addAll(batch);
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      return CompletableResultCode.ofSuccess();
    }
  }
}
