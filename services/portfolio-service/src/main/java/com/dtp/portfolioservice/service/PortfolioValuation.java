package com.dtp.portfolioservice.service;

import com.dtp.portfolioservice.client.PortfolioClient;
import com.dtp.portfolioservice.repository.PortfolioSnapshot.Row;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Service
public class PortfolioValuation {
    public record Position(long accountId, long instrumentId, String symbol, BigDecimal totalQuantity,
                           BigDecimal blockedQuantity, BigDecimal availableQuantity, BigDecimal averagePrice,
                           BigDecimal investedCost, BigDecimal currentPrice, BigDecimal simulatedMarketValue,
                           BigDecimal unrealizedPnL, BigDecimal unrealizedPnLPercentage, String quoteStatus,
                           String priceSource) {}

    public record Summary(Long accountId, long distinctInstrumentCount, int positionCount, int valuedPositionCount,
                          BigDecimal investedCost, BigDecimal valuedInvestedCost, BigDecimal unvaluedInvestedCost,
                          BigDecimal simulatedMarketValue, BigDecimal unrealizedPnL,
                          BigDecimal unrealizedPnLPercentage, String valuationStatus, String priceSource) {}

    private final PortfolioClient client;
    private final MeterRegistry meters;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), (job, pool) -> ((Future<?>) job).cancel(false));

    public PortfolioValuation(PortfolioClient client, MeterRegistry meters) {
        this.client = client;
        this.meters = meters;
    }

    public List<Position> value(List<Row> rows) {
        return meters.timer("portfolio.valuation").record(() -> {
            var prices = prices(rows);
            var positions = rows.stream().map(row -> position(row, prices.get(row.instrumentId()))).toList();
            if (positions.stream().anyMatch(p -> p.currentPrice() == null)) {
                meters.counter("portfolio.partial").increment();
            }
            return positions;
        });
    }

    private Map<Long, BigDecimal> prices(List<Row> rows) {
        var instruments = rows.stream().filter(Row::active).collect(
                java.util.stream.Collectors.toMap(Row::instrumentId, Row::symbol, (first, other) -> first,
                        java.util.LinkedHashMap::new));
        var tasks = instruments.values().stream().<Callable<BigDecimal>>map(s -> () -> client.price(s)).toList();
        var prices = new HashMap<Long, BigDecimal>();
        try {
            // One shared deadline. Rejected work, failures and unfinished lookups stay unpriced.
            var results = workers.invokeAll(tasks, 3, TimeUnit.SECONDS).iterator();
            for (long id : instruments.keySet()) {
                var result = results.next();
                if (result.state() == Future.State.SUCCESS) {
                    prices.put(id, result.resultNow());
                } else {
                    meters.counter("portfolio.quote.failure").increment();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted valuation", interrupted);
        }
        return prices;
    }

    private static BigDecimal percent(BigDecimal pnl, BigDecimal cost) {
        return cost.signum() == 0 ? null : pnl.movePointRight(2).divide(cost, 4, RoundingMode.HALF_UP);
    }

    static Position position(Row row, BigDecimal price) {
        var units = row.quantity();
        var cost = units.multiply(row.average());
        var available = units.subtract(row.blocked());
        if (price == null) {
            return new Position(row.accountId(), row.instrumentId(), row.symbol(), units, row.blocked(), available,
                    row.average(), cost, null, null, null, null, "UNAVAILABLE", "SIMULATED");
        }
        var value = units.multiply(price);
        var pnl = value.subtract(cost);
        return new Position(row.accountId(), row.instrumentId(), row.symbol(), units, row.blocked(), available,
                row.average(), cost, price, value, pnl, percent(pnl, cost), "AVAILABLE", "SIMULATED");
    }

    public static Summary summarize(Long account, List<Position> positions) {
        var cost = BigDecimal.ZERO.setScale(8);
        var priced = cost;
        var value = cost;
        int count = 0;
        for (var p : positions) {
            cost = cost.add(p.investedCost());
            if (p.simulatedMarketValue() != null) {
                count++;
                priced = priced.add(p.investedCost());
                value = value.add(p.simulatedMarketValue());
            }
        }
        long distinct = positions.stream().map(Position::instrumentId).distinct().count();
        if (count != positions.size()) {
            return new Summary(account, distinct, positions.size(), count, cost, priced, cost.subtract(priced),
                    null, null, null, "PARTIAL", "SIMULATED");
        }
        var pnl = value.subtract(cost);
        return new Summary(account, distinct, positions.size(), count, cost, priced, cost.subtract(priced),
                value, pnl, percent(pnl, cost), "COMPLETE", "SIMULATED");
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
    }
}
