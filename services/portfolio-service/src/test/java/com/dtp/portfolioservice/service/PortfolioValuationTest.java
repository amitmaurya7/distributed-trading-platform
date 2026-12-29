package com.dtp.portfolioservice.service;

import com.dtp.portfolioservice.client.PortfolioClient;
import com.dtp.portfolioservice.repository.PortfolioSnapshot.Row;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PortfolioValuationTest {
    private Row row(String units, String blocked, String average) {
        return new Row(1, 2, "XYZ", true, new BigDecimal(units), new BigDecimal(blocked), new BigDecimal(average));
    }

    @Test
    void decimalsAreExactBeyondStoragePrecision() {
        String maximum = "999999999999999.9999";
        var position = PortfolioValuation.position(row(maximum, maximum, maximum), new BigDecimal(maximum));
        assertThat(position.availableQuantity()).isEqualByComparingTo("0");
        assertThat(position.investedCost()).isEqualByComparingTo("999999999999999999800000000000.00000001");
        assertThat(position.unrealizedPnL()).isEqualByComparingTo("0");
        var small = PortfolioValuation.position(row("0.0001", "0", "0.0003"), new BigDecimal("0.0002"));
        assertThat(small.unrealizedPnL().toPlainString()).isEqualTo("-0.00000001");
        assertThat(small.unrealizedPnLPercentage()).isEqualByComparingTo("-33.3333");
    }

    @Test
    void noPercentageWithoutABasis() {
        var position = PortfolioValuation.position(row("2", "0", "0"), BigDecimal.ONE);
        assertThat(position.unrealizedPnLPercentage()).isNull();
        assertThat(PortfolioValuation.summarize(1L, List.of(position)).unrealizedPnLPercentage()).isNull();
    }

    @Test
    void impossibleInventoryIsRejected() {
        assertThatThrownBy(() -> row("1", "-1", "0")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> row("1", "2", "0")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> row("-1", "0", "0")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void saturationAndInterruptionDoNotInventQuotes() {
        var client = mock(PortfolioClient.class);
        var service = new PortfolioValuation(client, new SimpleMeterRegistry());
        var release = new java.util.concurrent.CountDownLatch(1);
        when(client.price("XYZ")).thenAnswer(call -> {
            release.await();
            return BigDecimal.ONE;
        });
        try {
            var rows = java.util.stream.LongStream.rangeClosed(1, 150)
                    .mapToObj(id -> new Row(1, id, "XYZ", true, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE))
                    .toList();
            var positions = service.value(rows);
            assertThat(positions).hasSize(150).allMatch(p -> p.currentPrice() == null);
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> service.value(rows)).hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            release.countDown();
            service.close();
        }
    }

    @Test
    void sameInstrumentAcrossAccountsUsesOnePrice() {
        var client = mock(PortfolioClient.class);
        when(client.price("XYZ")).thenReturn(BigDecimal.TEN);
        var service = new PortfolioValuation(client, new SimpleMeterRegistry());
        try {
            var result = service.value(List.of(row("2", "0", "10"),
                    new Row(2, 2, "XYZ", true, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)));
            verify(client).price("XYZ");
            assertThat(PortfolioValuation.summarize(null, result).unrealizedPnL()).isEqualByComparingTo("9");
        } finally {
            service.close();
        }
    }
}
