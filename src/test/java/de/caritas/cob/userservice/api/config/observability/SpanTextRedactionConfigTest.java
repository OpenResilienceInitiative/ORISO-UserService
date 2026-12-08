package de.caritas.cob.userservice.api.config.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class SpanTextRedactionConfigTest {

  private static final String PLAIN = "@synthetic.person:example.org";
  private static final String ENCODED = "%40synthetic.person%3Aexample.org";

  private final RecordingExporter exporter = new RecordingExporter();

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  OpenTelemetrySdkAutoConfiguration.class,
                  OpenTelemetryTracingAutoConfiguration.class))
          .withPropertyValues("management.tracing.sampling.probability=1.0")
          .withUserConfiguration(SpanTextRedactionConfig.class)
          .withBean(SpanExporter.class, () -> exporter);

  @Test
  void exportedErrorsKeepTypeAndFramesButNoFreeText() {
    var cause = new IllegalStateException("{\"error\":\"" + PLAIN + " not found\"}");
    var error = new IllegalArgumentException("GET https://matrix/users/" + ENCODED, cause);
    error.addSuppressed(new RuntimeException("also " + PLAIN));

    var span = exportFailed(error);

    assertThat(span.toString() + span.getEvents() + span.getStatus())
        .doesNotContain("synthetic.person");
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(span.getStatus().getDescription()).isEmpty();
    assertThat(span.getEvents()).hasSize(1);
    var attributes = span.getEvents().get(0).getAttributes();
    assertThat(span.getEvents().get(0).getName()).isEqualTo("exception");
    assertThat(attributes.get(AttributeKey.stringKey("exception.type")))
        .isEqualTo("java.lang.IllegalArgumentException");
    assertThat(attributes.get(AttributeKey.stringKey("exception.message"))).isNull();
    assertThat(attributes.get(AttributeKey.stringKey("exception.stacktrace")))
        .startsWith("java.lang.IllegalArgumentException\n\tat ")
        .contains("SpanTextRedactionConfigTest.")
        .contains("\nCaused by: java.lang.IllegalStateException\n\tat ");
  }

  @Test
  void circularCausesDoNotBlockTheExport() {
    var first = new RuntimeException(PLAIN);
    first.initCause(new RuntimeException(ENCODED, first));

    var span = exportFailed(first);

    assertThat(span.getEvents().toString()).doesNotContain("synthetic.person");
  }

  @Test
  void exceptionEventsWithoutThrowableLoseTheirText() {
    runner.run(
        context -> {
          var span =
              context
                  .getBean(io.opentelemetry.api.trace.Tracer.class)
                  .spanBuilder("op")
                  .startSpan();
          span.addEvent(
              "exception",
              io.opentelemetry.api.common.Attributes.builder()
                  .put("exception.type", "X")
                  .put("exception.message", PLAIN)
                  .put("exception.stacktrace", "X: " + PLAIN)
                  .build());
          span.end();
          context
              .getBean(SdkTracerProvider.class)
              .forceFlush()
              .join(5, java.util.concurrent.TimeUnit.SECONDS);
        });

    assertThat(exporter.spans.get(0).getEvents().toString())
        .contains("exception.type")
        .doesNotContain("synthetic.person");
  }

  @Test
  void startsWithoutAnyExporter() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                OpenTelemetrySdkAutoConfiguration.class,
                OpenTelemetryTracingAutoConfiguration.class))
        .withUserConfiguration(SpanTextRedactionConfig.class)
        .run(context -> assertThat(context).hasNotFailed());
  }

  private SpanData exportFailed(Throwable error) {
    runner.run(
        context -> {
          var span = context.getBean(Tracer.class).nextSpan().name("op").start();
          span.error(error);
          span.end();
          context
              .getBean(SdkTracerProvider.class)
              .forceFlush()
              .join(5, java.util.concurrent.TimeUnit.SECONDS);
        });
    assertThat(exporter.spans).hasSize(1);
    return exporter.spans.get(0);
  }

  private static final class RecordingExporter implements SpanExporter {
    private final List<SpanData> spans = new ArrayList<>();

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
