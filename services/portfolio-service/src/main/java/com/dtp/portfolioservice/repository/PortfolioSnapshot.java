package com.dtp.portfolioservice.repository;

import com.dtp.portfolioservice.client.PortfolioClient.Scope;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;

@Repository
public class PortfolioSnapshot {
    public record Row(long accountId, long instrumentId, String symbol, boolean active,
                      BigDecimal quantity, BigDecimal blocked, BigDecimal average) {
        public Row {
            Assert.state(blocked.signum() >= 0, "Negative inventory hold");
            Assert.state(quantity.compareTo(blocked) >= 0, "Insufficient inventory");
            Assert.state(average.signum() >= 0, "Negative acquisition cost");
        }
    }

    private final JdbcTemplate db;
    private final MeterRegistry meters;

    public PortfolioSnapshot(JdbcTemplate db, MeterRegistry meters) {
        this.db = db;
        this.meters = meters;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public List<Row> read(Scope scope, Long account, Long instrument, int limit, long offset) {
        return meters.timer("portfolio.holdings.query").record(() -> {
            // Verify the Account Service decision again in the same MVCC view as the positions.
            var ids = scope.accounts().keySet().toArray();
            var persisted = new HashMap<Long, Boolean>();
            db.query("select id, status='ACTIVE' and account_type='CASH' from accounts where user_id=? and id=any(?)",
                    rs -> { persisted.put(rs.getLong(1), rs.getBoolean(2)); }, scope.owner(), new SqlArrayValue("bigint", ids));
            if (!persisted.equals(scope.accounts())) {
                meters.counter("portfolio.authorization.failure").increment();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            if (account != null) {
                if (!persisted.containsKey(account)) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                }
                if (!persisted.get(account)) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                }
            }
            return db.query("""
                    select h.account_id,h.instrument_id,i.symbol,i.status='ACTIVE',
                           h.quantity,h.blocked_quantity,h.average_price
                    from holdings h join accounts a on a.id=h.account_id
                    join instruments i on i.id=h.instrument_id
                    where a.user_id=? and h.account_id=any(?) and a.status='ACTIVE' and a.account_type='CASH'
                      and (h.quantity<>0 or h.blocked_quantity<>0)
                      and (?::bigint is null or h.account_id=?)
                      and (?::bigint is null or h.instrument_id=?)
                    order by h.account_id,h.instrument_id limit ? offset ?
                    """, (rs, n) -> new Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getBoolean(4),
                    rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getBigDecimal(7)),
                    scope.owner(), new SqlArrayValue("bigint", ids), account, account, instrument, instrument, limit, offset);
        });
    }
}
