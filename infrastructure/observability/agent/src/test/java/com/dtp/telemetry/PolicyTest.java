package com.dtp.telemetry;

import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

class PolicyTest {
    @Test void trustBoundary() {
        var carrier = new HashMap<String,String>();
        var edge = new Policy.Boundary(true);
        var internal = new Policy.Boundary(false);
        var span = SpanContext.create("1".repeat(32), "2".repeat(16), TraceFlags.getSampled(), TraceState.getDefault());
        edge.inject(Context.root().with(Span.wrap(span)), carrier, Map::put);
        carrier.put("baggage", "private");
        TextMapGetter<Map<String,String>> getter = new TextMapGetter<>() {
            public Iterable<String> keys(Map<String,String> map) { return map.keySet(); }
            public String get(Map<String,String> map, String key) { return map.get(key); }
        };
        assertThat(edge.fields()).doesNotContain("baggage");
        assertThat(edge.extract(Context.root(),carrier,getter)).isSameAs(Context.root());
        assertThat(Span.fromContext(internal.extract(Context.root(),carrier,getter)).getSpanContext().getTraceId()).isEqualTo(span.getTraceId());
        carrier.clear();
        assertThat(internal.extract(Context.root(),carrier,getter)).isSameAs(Context.root());
    }

    @Test void sanitizedExport() {
        List<SpanData> output = new ArrayList<>();
        SpanExporter sink = new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> spans) {
                output.addAll(spans);
                return CompletableResultCode.ofSuccess();
            }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return flush(); }
        };
        var exporter = new Policy.SafeExporter(sink);
        try (var sdk = AutoConfiguredOpenTelemetrySdk.builder().disableShutdownHook()
                .addPropertiesSupplier(() -> Map.of("otel.service.name","api-gateway",
                        "otel.traces.exporter","none","otel.metrics.exporter","none","otel.logs.exporter","none"))
                .addTracerProviderCustomizer((builder,c) -> builder.addSpanProcessor(
                        io.opentelemetry.sdk.trace.export.SimpleSpanProcessor.create(exporter)))
                .build().getOpenTelemetrySdk()) {
            for (var kind : List.of(SpanKind.SERVER, SpanKind.CLIENT)) {
                for (String path : List.of("/api/v1/accounts/123/deposit","/api/v1/orders/345/cancel","/user@example.org")) {
                    sdk.getTracer("test").spanBuilder("private").setSpanKind(kind).startSpan()
                            .setAttribute("url.path",path).setAttribute("token","private")
                            .addEvent("private").setStatus(StatusCode.ERROR,"private").end();
                }
            }
            exporter.flush();
        }
        assertThat(output).hasSize(6).extracting(SpanData::getName).contains("SERVER deposit","SERVER cancel","CLIENT operation");
        for (var span : output) {
            assertThat(span.getAttributes().isEmpty()).isTrue();
            assertThat(span.getEvents()).isEmpty();
            assertThat(span.getLinks()).isEmpty();
            assertThat(span.getTotalRecordedEvents()+span.getTotalRecordedLinks()+span.getTotalAttributeCount()).isZero();
            assertThat(span.getStatus().getDescription()).isEmpty();
        }
    }
}
