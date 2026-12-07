package de.caritas.cob.userservice.api.config.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.ExceptionEventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SpanExporters;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Keeps free text out of exported spans. Error type, stack frames and status code remain; messages
 * are written by other systems and can contain anything, so they are removed, not searched.
 */
@Configuration
public class SpanTextRedactionConfig {

  private static final AttributeKey<String> MESSAGE = AttributeKey.stringKey("exception.message");
  private static final AttributeKey<String> STACKTRACE =
      AttributeKey.stringKey("exception.stacktrace");
  private static final int MAX_CAUSES = 10;

  /** Replaces Spring Boot's default bean, so every exporter is covered. */
  @Bean
  SpanExporters spanExporters(ObjectProvider<SpanExporter> exporters) {
    return SpanExporters.of(exporters.orderedStream().map(RedactingSpanExporter::new).toList());
  }

  private static EventData withoutText(EventData event) {
    var attributes = event.getAttributes().toBuilder().remove(MESSAGE).remove(STACKTRACE);
    if (event instanceof ExceptionEventData exceptionEvent) {
      attributes.put(STACKTRACE, frames(exceptionEvent.getException()));
    }
    return EventData.create(
        event.getEpochNanos(), event.getName(), attributes.build(), event.getTotalAttributeCount());
  }

  private static String frames(Throwable error) {
    var text = new StringBuilder();
    var current = error;
    // Bounded because a cause chain can be circular.
    for (var depth = 0; current != null && depth < MAX_CAUSES; depth++) {
      text.append(depth == 0 ? "" : "Caused by: ").append(current.getClass().getName());
      text.append('\n');
      for (var frame : current.getStackTrace()) {
        text.append("\tat ").append(frame).append('\n');
      }
      current = current.getCause();
    }
    return text.toString();
  }

  private static final class RedactedSpan extends DelegatingSpanData {

    private final List<EventData> events;

    private RedactedSpan(SpanData span) {
      super(span);
      events = span.getEvents().stream().map(SpanTextRedactionConfig::withoutText).toList();
    }

    @Override
    public List<EventData> getEvents() {
      return events;
    }

    @Override
    public StatusData getStatus() {
      return StatusData.create(super.getStatus().getStatusCode(), "");
    }
  }

  private record RedactingSpanExporter(SpanExporter delegate) implements SpanExporter {

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
      return delegate.export(spans.stream().<SpanData>map(RedactedSpan::new).toList());
    }

    @Override
    public CompletableResultCode flush() {
      return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
      return delegate.shutdown();
    }
  }
}
