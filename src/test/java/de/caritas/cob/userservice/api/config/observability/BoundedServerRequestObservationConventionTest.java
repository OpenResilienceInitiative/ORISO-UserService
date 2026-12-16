package de.caritas.cob.userservice.api.config.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration;
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.WebMvcObservationAutoConfiguration;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ServerHttpObservationFilter;

class BoundedServerRequestObservationConventionTest {

  private static final String VALUE = "synthetic-path-value";
  private static final String ROUTE = "/items/{id}";

  private final RecordingExporter exporter = new RecordingExporter();

  private final WebApplicationContextRunner runner =
      new WebApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  ObservationAutoConfiguration.class,
                  OpenTelemetrySdkAutoConfiguration.class,
                  OpenTelemetryTracingAutoConfiguration.class,
                  MicrometerTracingAutoConfiguration.class,
                  WebMvcObservationAutoConfiguration.class))
          .withPropertyValues("management.tracing.sampling.probability=1.0")
          .withUserConfiguration(
              SpanTextRedactionConfig.class, BoundedServerRequestObservationConvention.class)
          .withBean(SpanExporter.class, () -> exporter);

  @Test
  void exportedRequestKeepsRouteButNotPath() {
    var span = exportRequest(200, ROUTE);

    assertThat(allText(span)).doesNotContain(VALUE);
    assertThat(attribute(span, "http.url")).isEqualTo("redacted");
    assertThat(attribute(span, "uri")).isEqualTo(ROUTE);
    assertThat(attribute(span, "status")).isEqualTo("200");
  }

  @Test
  void exportedUnmatchedRequestDoesNotKeepPath() {
    var span = exportRequest(404, null);

    assertThat(allText(span)).doesNotContain(VALUE);
    assertThat(attribute(span, "http.url")).isEqualTo("redacted");
  }

  private SpanData exportRequest(int status, String route) {
    runner.run(
        context -> {
          var filter =
              (ServerHttpObservationFilter)
                  context
                      .getBean("webMvcObservationFilter", FilterRegistrationBean.class)
                      .getFilter();
          var handler =
              new HttpServlet() {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response) {
                  ServerHttpObservationFilter.findObservationContext(request)
                      .orElseThrow()
                      .setPathPattern(route);
                  response.setStatus(status);
                }
              };
          filter.doFilter(
              new MockHttpServletRequest("POST", "/items/" + VALUE),
              new MockHttpServletResponse(),
              new MockFilterChain(handler));
          context.getBean(SdkTracerProvider.class).forceFlush().join(5, TimeUnit.SECONDS);
        });
    assertThat(exporter.spans).hasSize(1);
    return exporter.spans.get(0);
  }

  private static String attribute(SpanData span, String key) {
    return span.getAttributes().get(AttributeKey.stringKey(key));
  }

  private static String allText(SpanData span) {
    return span.getName() + span.getAttributes() + span.getEvents() + span.getStatus();
  }

  private static final class RecordingExporter implements SpanExporter {
    private final List<SpanData> spans = new CopyOnWriteArrayList<>();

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
