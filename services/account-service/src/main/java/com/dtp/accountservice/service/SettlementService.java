package com.dtp.accountservice.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@Service
public class SettlementService {
    private final JdbcTemplate db;

    public SettlementService(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public UUID apply(UUID id, String step) {
        // Take a fresh READ COMMITTED snapshot after waiting for a competing delivery.
        db.queryForObject("select execution_id from settlements where execution_id=? for update", UUID.class, id);
        var terms = db.queryForMap("""
                select p.* from settlement_progress p join settlements s using(execution_id)
                where execution_id=? and (s.retry_at is not null or p.next_step='DONE')
                """, id);
        if ("CAPTURE".equals(step)) {
            if (db.queryForObject("select exists(select from cash_captures where execution_id=?)", Boolean.class, id)) return id;
            require(step.equals(terms.get("next_step")));
            capture(id, terms);
        } else if ("PAYOUT".equals(step)) {
            if (db.queryForObject("select exists(select from cash_payouts where execution_id=?)", Boolean.class, id)) return id;
            require(step.equals(terms.get("next_step")));
            payout(id, terms);
        } else {
            throw new IllegalArgumentException();
        }
        // A receipt with mismatched economics must roll back with its mutation.
        db.queryForObject("select execution_id from settlement_progress where execution_id=?", UUID.class, id);
        return id;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Settlement conflict");
    }

    private void capture(UUID id, Map<String,Object> terms) {
        var reference = terms.get("buy_reference");
        db.queryForObject("select reference from wallet_reservations where reference=? and state='HELD' for update",
                UUID.class, reference);
        lockAccounts(terms);
        var buyer = terms.get("buyer_account");
        var amount = terms.get("reserved_cash");
        require(db.update("""
                update accounts set blocked_balance=blocked_balance-?,incoming_settlement=incoming_settlement+?,
                    updated_at=now(),version=version+1
                where id=? and blocked_balance>=? and available_balance>=0
                    and blocked_balance=(select sum(outstanding) from cash_backing where account_id=? and state='HELD')
                """, amount, terms.get("price_improvement"), buyer, amount, buyer) == 1);
        require(db.update("""
                update accounts set incoming_settlement=incoming_settlement+?,updated_at=now(),version=version+1
                where id=? and available_balance>=0 and blocked_balance>=0
                """, terms.get("total_amount"), terms.get("seller_account")) == 1);
        ledger(id, buyer, "TRADE_DEBIT", amount);
        db.update("insert into cash_captures(execution_id) values(?)", id);
        require(db.update("""
                update wallet_reservations w set state=case when b.outstanding=0 then 'CONSUMED' else 'HELD' end
                from cash_backing b where b.reference=w.reference and w.reference=? and w.state='HELD'
                    and b.outstanding>=0
                """, reference) == 1);
    }

    private void lockAccounts(Map<String,Object> terms) {
        require(db.queryForList("""
                select id from accounts where (id,user_id) in ((?,?),(?,?)) and account_type='CASH'
                order by id for update
                """, Long.class, terms.get("buyer_account"), terms.get("buyer_id"),
                terms.get("seller_account"), terms.get("seller_id")).size() == 2);
    }

    private void payout(UUID id, Map<String,Object> terms) {
        lockAccounts(terms);
        credit(id, terms.get("seller_account"), "TRADE_CREDIT", terms.get("total_amount"));
        var refund = (BigDecimal) terms.get("price_improvement");
        if (refund.signum() > 0) credit(id, terms.get("buyer_account"), "TRADE_REFUND", refund);
        db.update("insert into cash_payouts(execution_id) values(?)", id);
    }

    private void credit(UUID id, Object account, String type, Object amount) {
        require(db.update("""
                update accounts set incoming_settlement=incoming_settlement-?,available_balance=available_balance+?,
                    updated_at=now(),version=version+1 where id=? and incoming_settlement>=?
                """, amount, amount, account, amount) == 1);
        ledger(id, account, type, amount);
    }

    private void ledger(UUID id, Object account, String type, Object amount) {
        require(db.update("""
                insert into wallet_transactions(account_id,transaction_type,amount,status,reference_id,balance_after)
                select id,?,?,'COMPLETED',?,available_balance from accounts where id=?
                """, type, amount, id.toString(), account) == 1);
    }
}
