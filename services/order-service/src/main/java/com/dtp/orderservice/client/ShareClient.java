package com.dtp.orderservice.client;

import com.dtp.orderservice.client.PlacementClient.Action;
import com.dtp.orderservice.client.PlacementClient.Result;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.Placement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

@Component
public class ShareClient {
    private record Command(long ownerId, long accountId, long instrumentId, BigDecimal quantity) {}
    private record Receipt(UUID reference, Command command, String state) {}

    private final RestClient portfolio;
    private final String token;

    public ShareClient(@Value("${placement.portfolio-origin}") URI origin,
                       @Value("${placement.connect-timeout:1s}") Duration connect,
                       @Value("${placement.read-timeout:3s}") Duration read,
                       @Value("${ORDER_SHARE_TOKEN:}") String token,
                       @Value("${ORDER_RESERVATION_TOKEN:}") String walletToken) {
        if (!token.isEmpty() && token.equals(walletToken)) {
            throw new IllegalArgumentException("Internal service credentials must be distinct");
        }
        portfolio = ServiceHttp.client(origin, connect, read);
        this.token = token;
    }

    public void requireCredential() {
        if (!token.matches("[a-fA-F0-9]{64}")) {
            throw PlacementException.uncertain();
        }
    }

    public Result send(Placement placement, Action action) {
        requireCredential();
        var r = placement.request();
        Command expected = new Command(placement.owner(), r.accountId(), r.instrumentId(), r.quantity());
        Receipt receipt = portfolio.post().uri("/internal/v1/share-reservations/{reference}/{action}",
                        placement.reference(), action)
                .headers(h -> h.setBearerAuth(token)).body(expected)
                .retrieve().onStatus(s -> s.value() != 200, (req, res) -> { throw PlacementException.uncertain(); })
                .body(Receipt.class);
        if (receipt == null || !placement.reference().equals(receipt.reference())
                || !expected.equals(receipt.command()) || receipt.state() == null) {
            throw PlacementException.uncertain();
        }
        try {
            return Result.valueOf(receipt.state());
        } catch (IllegalArgumentException invalid) {
            throw PlacementException.uncertain();
        }
    }
}
