package com.dtp.telemetry;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.*;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizer;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.data.*;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Runs inside the optional Java agent. No application classloader dependencies. */
public final class Policy implements AutoConfigurationCustomizerProvider {
    static final Set<String> TAGS = Set.of("group", "status", "outcome", "worker", "phase", "operation",
            "http.response.status_code", "http.request.method", "http.route", "area", "pool", "state",
            "jvm.memory.type", "jvm.memory.pool.name", "jvm.gc.name", "action", "cause", "id");
    static final AttributeKey<String> SERVICE = AttributeKey.stringKey("service.name");

    @Override public void customize(AutoConfigurationCustomizer sdk) {
        sdk.addResourceCustomizer((resource, config) -> Resource.create(
                Attributes.of(SERVICE, config.getString("otel.service.name", "dtp"))));
        sdk.addPropagatorCustomizer((original, config) ->
                new Boundary("api-gateway".equals(config.getString("otel.service.name"))));
        sdk.addMeterProviderCustomizer((builder, config) -> builder.registerView(
                InstrumentSelector.builder().setName("*").build(),
                View.builder().setAttributeFilter(TAGS).setCardinalityLimit(256).build()));
        sdk.addSpanExporterCustomizer((delegate, config) -> new SafeExporter(delegate));
    }

    // The edge starts new roots. Private clients inject only the standard trace context.
    record Boundary(boolean edge) implements TextMapPropagator {
        static final TextMapPropagator W3C = W3CTraceContextPropagator.getInstance();
        public Collection<String> fields() { return W3C.fields(); }
        public <C> void inject(Context c, C carrier, TextMapSetter<C> setter) {
            W3C.inject(c, carrier, setter);
        }
        public <C> Context extract(Context c, C carrier, TextMapGetter<C> getter) {
            return edge ? c : W3C.extract(c, carrier, getter);
        }
    }

    static final class SafeSpan extends DelegatingSpanData {
        private static final Pattern ACTION = Pattern.compile(
                "^/(?:api|internal)/v1/(?:accounts/[0-9]+/|orders/[0-9]+/|users/|auth/)?"
                + "(register|login|deposit|withdraw|cancel|accounts|orders|matching|settlements|"
                + "share-reservations|reservations|account-eligibility|portfolio|market|instruments|trades|me)(?:/.*)?$");
        private final String name;
        SafeSpan(SpanData span) {
            super(span);
            var path = String.valueOf(span.getAttributes().get(AttributeKey.stringKey("url.path")));
            var action = ACTION.matcher(path);
            name = span.getKind().name() + " " + (action.matches() ? action.group(1) : "operation");
        }
        public String getName() { return name; }
        public Attributes getAttributes() { return Attributes.empty(); }
        public List<EventData> getEvents() { return List.of(); }
        public List<LinkData> getLinks() { return List.of(); }
        public int getTotalRecordedEvents() { return 0; }
        public int getTotalRecordedLinks() { return 0; }
        public int getTotalAttributeCount() { return 0; }
        public StatusData getStatus() { return StatusData.create(super.getStatus().getStatusCode(), ""); }
    }

    // Runs on the bounded BatchSpanProcessor thread, never inside a trading transaction.
    record SafeExporter(SpanExporter delegate) implements SpanExporter {
        public CompletableResultCode export(Collection<SpanData> spans) {
            List<SpanData> safe = spans.stream().<SpanData>map(SafeSpan::new).toList();
            for (SpanData span : safe) {
                if (span.getKind() == SpanKind.SERVER && !span.getName().endsWith(" operation")) {
                    System.out.printf("{\"timestamp\":\"%s\",\"severity\":\"INFO\",\"environment\":\"local\","
                            + "\"service\":\"%s\",\"operation\":\"%s\",\"status\":\"%s\","
                            + "\"trace_id\":\"%s\",\"span_id\":\"%s\"}%n",
                            Instant.now(), span.getResource().getAttribute(SERVICE), span.getName(),
                            span.getStatus().getStatusCode(), span.getTraceId(), span.getSpanId());
                }
            }
            return delegate.export(safe);
        }
        public CompletableResultCode flush() { return delegate.flush(); }
        public CompletableResultCode shutdown() { return delegate.shutdown(); }
    }
}
