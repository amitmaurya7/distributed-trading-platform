package com.dtp.orderservice.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledExecutorService;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** One bounded, read-only snapshot. Scraping never runs SQL. */
@Component
@ConditionalOnProperty(name = "dtp.observability", havingValue = "true")
public final class WorkflowMetrics {
    private static final String SNAPSHOT = """
        with placements as (
          select state, retry_at from order_placements where state in ('RESERVING','RELEASING')
          order by retry_at limit 10000
        ), cancellations as (
          select cancel_retry_at from orders where status='CANCELLING' limit 10000
        ), claims as (
          select retry_at from match_claims where confirmed_at is null order by retry_at limit 10000
        ), pending as (
          select execution_id, executed_at from trades
          where execution_id is not null and settlement_status='PENDING' order by executed_at limit 10000
        ), events as (
          select occurred_at from domain_outbox where status in ('PENDING','SENDING') order by occurred_at limit 10000
        )
        select (select count(*) from placements where state='RESERVING') reserving,
               (select count(*) from placements where state='RELEASING') releasing,
               (select count(*) from cancellations) cancelling,
               (select count(*) from cancellations where cancel_retry_at is null) cancel_paused,
               (select count(*) from placements where retry_at < now()-interval '60 seconds')
                 + (select count(*) from cancellations where cancel_retry_at < now()-interval '60 seconds') overdue,
               (select count(*) from claims) claims,
               (select count(*) from claims where retry_at < now()-interval '60 seconds') claims_overdue,
               (select count(*) from pending) settlements,
               (select count(*) from pending join settlements using(execution_id) where retry_at is null) paused,
               (select greatest(0,extract(epoch from (now() at time zone 'UTC')-min(executed_at))) from pending) settlement_age,
               (select count(*) from events) outbox,
               (select greatest(0,extract(epoch from now()-min(occurred_at))) from events) outbox_age,
               extract(epoch from now()) sampled
        """;
    private final JdbcTemplate db;
    private final MeterRegistry meters;
    private final AtomicReference<Map<String, Object>> latest = new AtomicReference<>(Map.of());

    public WorkflowMetrics(DataSource source, MeterRegistry meters) {
        this.meters = meters;
        db = new JdbcTemplate(source);
        db.setQueryTimeout(2);
    }

    // A slow diagnostic query must not occupy the recovery scheduler.
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("workflow-metrics").daemon().factory());

    @PostConstruct
    void start() {
        sampler.scheduleWithFixedDelay(this::sample, 0, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        sampler.shutdownNow();
    }

    public void sample() {
        try {
            var values = db.queryForMap(SNAPSHOT);
            if (!latest.getAndSet(values).isEmpty()) return;
            values.keySet().forEach(key -> meters.gauge("dtp.workflow." + key, latest,
                    snapshot -> ((Number) snapshot.get().get(key)).doubleValue()));
        } catch (RuntimeException unavailable) {
            meters.counter("dtp.sample.failure").increment();
        }
    }
}
