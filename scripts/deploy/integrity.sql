-- One read-only snapshot. Reject inconsistent evidence, never repair it.
select not exists (
 select from accounts where least(available_balance,blocked_balance)<0
    or greatest(available_balance,blocked_balance)='NaN'
 union all select from holdings where blocked_quantity<0 or blocked_quantity>quantity or quantity='NaN'
 union all select from wallet_transactions where balance_after is not null
    group by account_id,transaction_type,reference_id having count(*)>1
 union all select from orders o join order_totals q using(id)
    left join order_placements p on p.order_id=o.id
    where (o.claimed_quantity,o.filled_quantity)<>(q.allocated,q.settled)
       or (o.owner_id is not null and (o.owner_id,o.account_id,o.instrument_id,o.quantity,o.price,o.order_side)
           is distinct from (p.owner_id,p.account_id,p.instrument_id,p.quantity,p.price,p.order_side))
       or (o.status='CANCELLED' and (q.allocated<>0 or o.cancelled_quantity<>o.quantity))
 union all select from orders o join order_placements p on p.order_id=o.id
    where o.status='CANCELLED' and o.order_side='BUY' and not exists (
      select from wallet_transactions w where w.account_id=o.account_id and w.transaction_type='ORDER_RELEASE'
        and w.reference_id=p.reference::text and w.amount=o.quantity*o.price and w.balance_after is not null)
 union all select from residual_releases r left join residual_authority a using(reference)
    where r.order_id is distinct from a.order_id or r.units<>case when a.order_side='BUY' then a.refund else a.residual end
 union all select from trades t left join order_fills f using(execution_id)
    where t.settlement_status='SETTLED' and f.execution_id is null
 union all select from pg_constraint where not convalidated and conname<>'new_trade_requires_claim' and connamespace='public'::regnamespace
);
select json_build_object(
 'placements',(select count(*) from order_placements where state in ('RESERVING','RELEASING')),
 'cancellations',(select count(*) from orders where status='CANCELLING'),
 'claims',(select count(*) from match_claims where confirmed_at is null),
 'pending',(select count(*) from trades where settlement_status='PENDING'),
 'events',(select count(*) from domain_outbox where status<>'PUBLISHED'));
