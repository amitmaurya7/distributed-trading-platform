package com.dtp.orderservice.service;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.client.ShareClient;
import com.dtp.orderservice.service.CancellationStore.Release;
import com.dtp.orderservice.service.CancellationStore.ShareRelease;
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

import java.util.Optional;

@Service
public class CancellationService {
    private static final Logger log = LoggerFactory.getLogger(CancellationService.class);
    private final CancellationStore store;
    private final PlacementClient client;
    private final ShareClient shares;
    private final OrderService orders;

    public CancellationService(CancellationStore store, PlacementClient client, ShareClient shares, OrderService orders) {
        this.shares = shares;
        this.store = store;
        this.client = client;
        this.orders = orders;
    }

    public OrderResponse cancel(long owner, long id) {
        Target target = new Target(id, owner);
        advance(target);
        OrderResponse order = orders.get(owner, id);
        if (!java.util.Set.of(OrderStatus.CANCELLED, OrderStatus.PARTIALLY_FILLED_CANCELLED,
                OrderStatus.CANCEL_PENDING_SETTLEMENT).contains(order.status())) {
            throw uncertain();
        }
        return order;
    }

    // Both callers use the same committed intent. Never span HTTP with a database transaction.
    private void advance(Target target) {
        Optional<CancellationStore.Instruction> instruction;
        try {
            instruction = store.begin(target);
        } catch (CancellationStore.InconsistentIntent ex) {
            throw pause(target);
        }
        if (instruction.isEmpty()) {
            return;
        }
        try {
            switch (instruction.get()) {
                case Release cash -> client.releaseAccepted(cash);
                case ShareRelease inventory -> shares.releaseAccepted(inventory);
            }
        } catch (PlacementException ex) {
            if (ex.status() == HttpStatus.CONFLICT) {
                throw pause(target);
            }
            throw uncertain();
        } catch (RestClientException ex) {
            throw uncertain();
        }
        store.finish(target);
    }

    private PlacementException pause(Target target) {
        store.pause(target);
        log.error("Cancellation requires reservation review for order {}", target.id());
        return uncertain();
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
                io.micrometer.core.instrument.Metrics.counter("dtp.recovery", "outcome", "cancellation_failure").increment();
            }
        }
    }
}
