package com.dtp.orderservice.service;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.dto.response.OrderResponse;
import com.dtp.orderservice.enums.OrderStatus;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.CancellationStore.Target;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

@Service
public class CancellationService {
    private static final Logger log = LoggerFactory.getLogger(CancellationService.class);
    private final CancellationStore store;
    private final PlacementClient client;
    private final OrderService orders;

    public CancellationService(CancellationStore store, PlacementClient client, OrderService orders) {
        this.store = store;
        this.client = client;
        this.orders = orders;
    }

    public OrderResponse cancel(long owner, long id) {
        Target target = new Target(id, owner);
        advance(target);
        OrderResponse order = orders.get(owner, id);
        if (order.status() != OrderStatus.CANCELLED) {
            throw uncertain();
        }
        return order;
    }

    // Both callers use the same committed intent. Never span HTTP with a database transaction.
    private void advance(Target target) {
        store.begin(target).ifPresent(release -> {
            try {
                client.releaseAccepted(release);
            } catch (PlacementException ex) {
                if (ex.status() == HttpStatus.CONFLICT) {
                    store.pause(target);
                    log.error("Cancellation requires ledger review for order {}", target.id());
                }
                throw uncertain();
            } catch (RestClientException ex) {
                throw uncertain();
            }
            store.finish(target);
        });
    }

    private PlacementException uncertain() {
        return new PlacementException(HttpStatus.SERVICE_UNAVAILABLE, "Cancellation unconfirmed. Retry this order.");
    }

    @Scheduled(fixedDelayString = "${placement.recovery-delay-ms}", initialDelayString = "${placement.recovery-delay-ms}")
    public void recover() {
        for (Target target : store.claimDue()) {
            try {
                advance(target);
            } catch (RuntimeException failure) {
                log.warn("Cancellation pending for order {} ({})", target.id(), failure.getClass().getName());
            }
        }
    }
}
