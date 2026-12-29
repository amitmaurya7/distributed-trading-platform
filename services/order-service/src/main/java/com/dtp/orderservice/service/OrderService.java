package com.dtp.orderservice.service;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.client.ShareClient;
import com.dtp.orderservice.client.PlacementClient.Action;
import com.dtp.orderservice.client.PlacementClient.Result;
import com.dtp.orderservice.dto.request.PlaceOrderRequest;
import com.dtp.orderservice.dto.response.OrderResponse;
import com.dtp.orderservice.enums.OrderStatus;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.repository.OrderRepository;
import com.dtp.orderservice.service.Placement.State;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class OrderService {
    public record Outcome(OrderResponse order, boolean created) {}
    public record History(List<OrderResponse> content, int page, int size, long totalElements, int totalPages) {}

    private final PlacementStore store;
    private final PlacementClient client;
    private final OrderRepository orders;
    private final ShareClient shares;

    public OrderService(PlacementStore store, PlacementClient client, OrderRepository orders, ShareClient shares) {
        this.shares = shares;
        this.store = store;
        this.client = client;
        this.orders = orders;
    }

    // Deliberately nontransactional. begin and finish commit separately around the HTTP call.
    public Outcome place(long owner, String key, PlaceOrderRequest request) {
        if (!request.sell()) {
            request.reserve();
        }
        UUID candidate = UUID.randomUUID();
        Placement p = store.find(owner, key).orElseGet(() -> {
            if (request.sell()) {
                shares.requireCredential();
                client.validateInstrument(request.instrumentId());
            } else {
                client.validateStock(request.instrumentId());
            }
            return store.begin(candidate, owner, key, request);
        });
        if (!p.request().equals(request)) {
            throw new PlacementException(HttpStatus.CONFLICT, "Idempotency key already used for a different order.");
        }
        boolean created = candidate.equals(p.reference());
        if (p.state() == State.RESERVING) {
            p = advance(p, created ? Action.RESERVE : Action.CHECK);
        }
        return switch (p.state()) {
            case ACCEPTED -> new Outcome(get(owner, p.orderId()), created);
            case NOT_FOUND -> throw new PlacementException(HttpStatus.NOT_FOUND,
                    request.sell() ? "Account or holding not found." : "Account not found.");
            case REJECTED -> throw new PlacementException(HttpStatus.CONFLICT,
                    request.sell() ? "Account ineligible or insufficient shares." : "Account ineligible or insufficient funds.");
            case RELEASED -> throw new PlacementException(HttpStatus.CONFLICT, "Placement abandoned. Use a new key.");
            default -> throw PlacementException.uncertain();
        };
    }

    Placement advance(Placement p, Action action) {
        Result result = p.request().sell() ? shares.send(p, action) : client.send(p, action);
        io.micrometer.core.instrument.Metrics.counter("dtp.reservation", "outcome", "response", "operation", action.name(), "state", result.name()).increment();
        if (action == Action.RELEASE) {
            if (result == Result.HELD || result == Result.UNKNOWN) {
                throw PlacementException.uncertain();
            }
            return store.finish(p.reference(), State.RELEASED);
        }
        State decision = switch (result) {
            case HELD -> State.ACCEPTED;
            case NOT_FOUND -> State.NOT_FOUND;
            case REJECTED -> State.REJECTED;
            case RELEASED -> State.RELEASED;
            case UNKNOWN -> throw PlacementException.uncertain();
        };
        return store.finish(p.reference(), decision);
    }

    public OrderResponse get(long owner, long id) {
        return orders.findByIdAndOwnerId(id, owner).map(OrderResponse::from)
                .orElseThrow(() -> new PlacementException(HttpStatus.NOT_FOUND, "Order not found."));
    }

    @Transactional(readOnly = true)
    public History history(long owner, int page, int size, OrderStatus status) {
        var result = orders.history(owner, status, PageRequest.of(page, size)).map(OrderResponse::from);
        return new History(result.getContent(), page, size, result.getTotalElements(), result.getTotalPages());
    }
}
