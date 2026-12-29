package com.dtp.orderservice.client;

import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.CancellationStore.Release;
import com.dtp.orderservice.service.Placement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

@Component
public class PlacementClient {
    public enum Action { RESERVE, CHECK, RESOLVE, RELEASE }
    public enum Result { HELD, UNKNOWN, REJECTED, NOT_FOUND, RELEASED }
    private record Stock(Long id, String instrumentType, String status) {}
    private record Command(long ownerId, long accountId, BigDecimal amount) {}
    private record Receipt(UUID reference, String state) {}

    private final RestClient market;
    private final RestClient account;
    private final String token;

    public PlacementClient(@Value("${placement.account-origin}") URI accounts,
                           @Value("${placement.market-origin}") URI instruments,
                           @Value("${placement.connect-timeout:1s}") Duration connect,
                           @Value("${placement.read-timeout:3s}") Duration read,
                           @Value("${ORDER_RESERVATION_TOKEN:}") String token) {
        this.market = ServiceHttp.client(instruments, connect, read);
        this.account = ServiceHttp.client(accounts, connect, read);
        this.token = token;
    }

    public void validateStock(long id) {
        requireCredential();
        validateInstrument(id);
    }

    public void validateInstrument(long id) {
        Stock stock = market.get().uri("/api/v1/instruments/{id}", id)
                .header("Cache-Control", "no-cache").retrieve()
                .onStatus(s -> s.value() == 404, (req, res) -> {
                    throw new PlacementException(HttpStatus.NOT_FOUND, "Instrument not found.");
                })
                .onStatus(s -> s.value() != 200, (req, res) -> { throw PlacementException.uncertain(); })
                .body(Stock.class);
        if (stock == null || !Long.valueOf(id).equals(stock.id()) || stock.status() == null || stock.instrumentType() == null) {
            throw PlacementException.uncertain();
        }
        if (!"ACTIVE".equals(stock.status()) || !"STOCK".equals(stock.instrumentType())) {
            throw new PlacementException(HttpStatus.CONFLICT, "An active stock is required.");
        }
    }

    public Result send(Placement placement, Action action) {
        requireCredential();
        var r = placement.request();
        Receipt receipt = account.post().uri("/internal/v1/reservations/{reference}/{action}",
                        placement.reference(), action)
                .headers(h -> h.setBearerAuth(token))
                .body(new Command(placement.owner(), r.accountId(), r.reserve()))
                .retrieve().onStatus(s -> s.value() != 200, (req, res) -> { throw PlacementException.uncertain(); })
                .body(Receipt.class);
        if (receipt == null || !placement.reference().equals(receipt.reference()) || receipt.state() == null) {
            throw PlacementException.uncertain();
        }
        try {
            return Result.valueOf(receipt.state());
        } catch (IllegalArgumentException malformed) {
            throw PlacementException.uncertain();
        }
    }

    private record Refund(UUID reference, String state, BigDecimal releasedAmount) {}

    public void releaseAccepted(Release release) {
        requireCredential();
        Refund refund = account.post().uri("/internal/v1/reservations/{reference}/RELEASE", release.reference())
                .headers(h -> h.setBearerAuth(token))
                .header("X-Accepted-Order", "true")
                .body(new Command(release.ownerId(), release.accountId(), release.amount()))
                .retrieve()
                .onStatus(s -> s.value() == 409, (req, res) -> {
                    throw new PlacementException(HttpStatus.CONFLICT, "Reservation inconsistency.");
                })
                .onStatus(s -> s.value() != 200, (req, res) -> { throw PlacementException.uncertain(); })
                .body(Refund.class);
        if (refund == null || !release.reference().equals(refund.reference()) || !"RELEASED".equals(refund.state())
                || refund.releasedAmount() == null || refund.releasedAmount().compareTo(release.amount()) != 0) {
            throw PlacementException.uncertain();
        }
    }

    private void requireCredential() {
        if (!token.matches("[a-fA-F0-9]{64}")) {
            throw PlacementException.uncertain();
        }
    }
}
