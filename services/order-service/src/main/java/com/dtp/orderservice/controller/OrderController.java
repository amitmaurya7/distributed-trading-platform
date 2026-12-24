package com.dtp.orderservice.controller;

import com.dtp.orderservice.dto.request.PlaceOrderRequest;
import com.dtp.orderservice.dto.response.OrderResponse;
import com.dtp.orderservice.enums.OrderStatus;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.CancellationService;
import com.dtp.orderservice.service.OrderService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {
    private final OrderService orders;
    private final CancellationService cancellations;

    public OrderController(OrderService orders, CancellationService cancellations) {
        this.cancellations = cancellations;
        this.orders = orders;
    }

    @PostMapping
    public ResponseEntity<OrderResponse> place(@AuthenticationPrincipal Long owner,
            @RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9._:-]{1,100}") String key,
            @RequestBody @Valid PlaceOrderRequest request) {
        var outcome = orders.place(owner, key, request);
        return ResponseEntity.status(outcome.created() ? 201 : 200).body(outcome.order());
    }

    @PostMapping("/{id}/cancel")
    public OrderResponse cancel(@AuthenticationPrincipal Long owner, @PathVariable @Positive long id,
                                HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) {
            throw new PlacementException(HttpStatus.BAD_REQUEST, "Cancellation takes no body.");
        }
        return cancellations.cancel(owner, id);
    }

    @GetMapping("/{id}")
    public OrderResponse get(@AuthenticationPrincipal Long owner, @PathVariable @Positive long id) {
        return orders.get(owner, id);
    }

    @GetMapping("/me")
    public OrderService.History history(@AuthenticationPrincipal Long owner,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) OrderStatus status) {
        return orders.history(owner, page, size, status);
    }
}
