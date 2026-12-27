package com.dtp.orderservice.controller;

import com.dtp.orderservice.exception.PlacementException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/v1/trades")
public class TradeController {
    public record Receipt(long id, long orderId, String side, long instrumentId, BigDecimal quantity,
                          BigDecimal price, BigDecimal totalAmount, LocalDateTime executedAt, String status, String settlementStatus) {}

    private static final String OWNED = """
            select e.id,o.id as order_id,o.order_side,e.instrument_id,e.quantity,e.price,e.total_amount,
                   e.executed_at,o.status,e.settlement_status from orders o
            join execution_evidence e on o.id in (e.buy_order_id,e.sell_order_id)
            join match_claims c using(execution_id)
            where o.owner_id=? and c.confirmed_at is not null
            """;
    private static final RowMapper<Receipt> RECEIPT = (r, n) -> new Receipt(r.getLong("id"),
            r.getLong("order_id"), r.getString("order_side"), r.getLong("instrument_id"),
            r.getBigDecimal("quantity"), r.getBigDecimal("price"), r.getBigDecimal("total_amount"),
            r.getObject("executed_at", LocalDateTime.class), r.getString("status"), r.getString("settlement_status"));
    private final JdbcTemplate db;

    public TradeController(JdbcTemplate db) {
        this.db = db;
    }

    @GetMapping("/{id}")
    public Receipt get(@AuthenticationPrincipal Long owner, @PathVariable @Positive long id) {
        return db.query(OWNED + " and e.id=?", RECEIPT, owner, id).stream().findFirst()
                .orElseThrow(() -> new PlacementException(HttpStatus.NOT_FOUND, "Trade not found."));
    }

    @GetMapping("/me")
    public List<Receipt> history(@AuthenticationPrincipal Long owner,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return db.query(OWNED + " order by e.executed_at desc,e.id desc limit ? offset ?",
                RECEIPT, owner, size, page * size);
    }
}
