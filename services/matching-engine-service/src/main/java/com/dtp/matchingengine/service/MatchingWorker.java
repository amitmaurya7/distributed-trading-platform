package com.dtp.matchingengine.service;

import com.dtp.matchingengine.client.OrderBook;
import com.dtp.matchingengine.client.OrderBook.Claim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.function.Supplier;

@Component
@ConditionalOnProperty(name="matching.enabled", havingValue="true")
public class MatchingWorker {
    private static final Logger log = LoggerFactory.getLogger(MatchingWorker.class);
    private final OrderBook orders;
    private final TradeWriter trades;

    private final int batch;

    public MatchingWorker(OrderBook orders, TradeWriter trades, @Value("${matching.batch-size:10}") int batch) {
        this.batch = Math.clamp(batch, 1, 100);
        this.orders = orders;
        this.trades = trades;
    }

    @Scheduled(fixedDelayString = "#{T(java.lang.Math).max(100L, ${matching.delay-ms:1000}L)}")
    public void poll() {
        // Independent budgets keep a damaged claim from blocking fresh work.
        drain(orders::recover, "recovery");
        drain(orders::next, "discovery");
    }

    private void drain(Supplier<Claim> source, String phase) {
        try {
            for (int i = 0; i < batch; i++) {
                var claim = source.get();
                if (claim == null) return;
                trades.record(claim);
                log.info("event=trade_recorded buy={} sell={}", claim.buy(), claim.sell());
                orders.confirm(claim.executionId());
                io.micrometer.core.instrument.Metrics.counter("dtp.matching", "outcome", "confirmed", "phase", phase).increment();
                log.info("event=execution_confirmed buy={} sell={}", claim.buy(), claim.sell());
            }
        } catch (RuntimeException failure) {
            log.warn("event=matching_failed phase={} type={}", phase, failure.getClass().getSimpleName());
            io.micrometer.core.instrument.Metrics.counter("dtp.matching", "outcome", "failure", "phase", phase).increment();
        }
    }
}
