-- Stop all matching, cancellation and settlement writers during this upgrade.
-- A claim is the allocation. The original accepted snapshot fixes its unit cost.
alter table orders add column claimed_quantity numeric(19,4) not null default 0,
    add column cancelled_quantity numeric(19,4) not null default 0;
update orders o set claimed_quantity=c.quantity from match_claims c
where o.id in (c.buy_order_id,c.sell_order_id);
update orders set cancelled_quantity=quantity where status='CANCELLED' and filled_quantity=0;
alter table orders add constraint allocation_capacity check
    (claimed_quantity>=0 and cancelled_quantity>=0 and claimed_quantity+cancelled_quantity<=quantity
     and (claimed_quantity=0 or filled_quantity between 0 and claimed_quantity));

-- min(remaining) exhausts at least one side, so a pair can never recur.
alter table match_claims drop constraint match_claims_buy_order_id_key,
    drop constraint match_claims_sell_order_id_key,
    drop constraint match_claims_buy_reference_key,
    drop constraint match_claims_sell_reference_key,
    add unique(buy_order_id,sell_order_id);
create index claims_by_sell on match_claims(sell_order_id);
create index claims_by_cash on match_claims(buy_reference);
create index claims_by_inventory on match_claims(sell_reference);
drop index executed_buy;
drop index executed_sell;
create unique index execution_pair on trades(buy_order_id,sell_order_id) where execution_id is not null;
create index execution_by_sell on trades(sell_order_id);

create function allocate_execution() returns trigger language plpgsql as $$
declare
    b orders%rowtype;
    s orders%rowtype;
begin
    perform id from orders where id in (new.buy_order_id,new.sell_order_id) order by id for update;
    select * into strict b from orders where id=new.buy_order_id;
    select * into strict s from orders where id=new.sell_order_id;
    if not coalesce((
        b.status in ('PENDING','PARTIALLY_FILLED','MATCHING','MATCHED_PENDING_SETTLEMENT')
        and s.status in ('PENDING','PARTIALLY_FILLED','MATCHING','MATCHED_PENDING_SETTLEMENT')
        and b.cancelled_quantity=0 and s.cancelled_quantity=0
        and b.order_side='BUY' and s.order_side='SELL' and b.owner_id<>s.owner_id
        and b.account_id<>s.account_id and b.order_type='LIMIT' and s.order_type='LIMIT'
        and new.instrument_id=b.instrument_id and new.instrument_id=s.instrument_id
        and b.claimed_quantity=(select coalesce(sum(quantity),0) from match_claims where buy_order_id=b.id and execution_id<>new.execution_id)
        and s.claimed_quantity=(select coalesce(sum(quantity),0) from match_claims where sell_order_id=s.id and execution_id<>new.execution_id)
        and new.quantity=least(b.quantity-b.claimed_quantity,s.quantity-s.claimed_quantity)
        and new.price between s.price and b.price
        and new.price=case when (b.created_at,b.id)<(s.created_at,s.id) then b.price else s.price end
        and new.quantity*b.price=trunc(new.quantity*b.price,4)
        and new.quantity*new.price=trunc(new.quantity*new.price,4)
        and b.reserved_amount=b.price*b.quantity and s.reserved_amount is null
        and exists(select from order_placements p join held_cash w using(reference)
            where p.reference=new.buy_reference and p.order_id=b.id and p.state='ACCEPTED'
            and (p.owner_id,p.account_id,p.instrument_id,p.quantity,p.price,p.order_side)
                =(b.owner_id,b.account_id,b.instrument_id,b.quantity,b.price,b.order_side)
            and (w.owner_id,w.account_id,w.amount)=(b.owner_id,b.account_id,b.reserved_amount))
        and exists(select from order_placements p join held_inventory h using(reference)
            where p.reference=new.sell_reference and p.order_id=s.id and p.state='ACCEPTED'
            and (p.owner_id,p.account_id,p.instrument_id,p.quantity,p.price,p.order_side)
                =(s.owner_id,s.account_id,s.instrument_id,s.quantity,s.price,s.order_side)
            and (h.owner_id,h.account_id,h.instrument_id,h.quantity)=(s.owner_id,s.account_id,s.instrument_id,s.quantity))
    ),false) then
        raise exception 'Invalid execution allocation' using errcode='23514';
    end if;
    update orders set claimed_quantity=claimed_quantity+new.quantity where id in (b.id,s.id);
    if (select sum(claimed_quantity) from orders where id in (b.id,s.id))
            <> b.claimed_quantity+s.claimed_quantity+2*new.quantity then
        raise exception 'Allocation failed' using errcode='23514';
    end if;
    return new;
end $$;
create trigger reserve_execution after insert on match_claims for each row execute function allocate_execution();

-- The cancellation fence is committed by Order before a release is requested.
create table residual_releases (
    reference uuid primary key references order_placements(reference),
    order_id bigint unique not null references orders(id),
    units numeric(19,4) not null check(units>0 and units<'NaN'::numeric),
    released_at timestamptz not null default now()
);
create trigger immutable_residual before update or delete on residual_releases
    for each row execute function protect_execution();

create view order_totals as
select o.id,coalesce(sum(c.quantity),0) allocated,
       coalesce(sum(c.quantity) filter(where f.execution_id is not null),0) settled
from orders o left join match_claims c on o.id in (c.buy_order_id,c.sell_order_id)
left join order_fills f on f.execution_id=c.execution_id group by o.id;

create view residual_authority as
select p.reference,o.id order_id,o.owner_id,o.account_id,o.instrument_id,o.order_side,
       o.quantity-o.claimed_quantity as residual,
       (o.quantity-o.claimed_quantity)*o.price as refund
from orders o join order_placements p on p.order_id=o.id join order_totals q on q.id=o.id
where p.state='ACCEPTED' and o.order_type='LIMIT' and o.claimed_quantity>0 and o.claimed_quantity<o.quantity
    and o.status in ('CANCELLING','CANCEL_PENDING_SETTLEMENT','PARTIALLY_FILLED_CANCELLED')
    and (p.owner_id,p.account_id,p.instrument_id,p.quantity,p.price,p.order_side)
        =(o.owner_id,o.account_id,o.instrument_id,o.quantity,o.price,o.order_side)
    and (o.claimed_quantity,o.filled_quantity)=(q.allocated,q.settled)
    and ((o.order_side='BUY' and o.reserved_amount=p.price*p.quantity and exists(
            select from wallet_reservations w where w.reference=p.reference
                and (w.owner_id,w.account_id,w.amount)=(o.owner_id,o.account_id,o.reserved_amount)))
        or (o.order_side='SELL' and o.reserved_amount is null and exists(
            select from share_reservations h where h.reference=p.reference
                and (h.owner_id,h.account_id,h.instrument_id,h.quantity)
                    =(o.owner_id,o.account_id,o.instrument_id,o.quantity))));
create function check_residual() returns trigger language plpgsql as $$
begin
    if not exists(select from residual_authority a where a.reference=new.reference and a.order_id=new.order_id
            and new.units=case when a.order_side='BUY' then a.refund else a.residual end) then
        raise exception 'Unproven residual' using errcode='23514';
    end if;
    return new;
end $$;
create trigger verify_residual before insert on residual_releases for each row execute function check_residual();

-- Receipts are written in the same local transaction as the corresponding movement.
create view cash_backing as
select w.*,w.amount-coalesce(r.units,0)-coalesce((
    select sum(c.quantity*p.price) from match_claims c join cash_captures d using(execution_id)
    join order_placements p on p.reference=c.buy_reference where c.buy_reference=w.reference
),0) as outstanding
from wallet_reservations w left join residual_releases r on r.reference=w.reference;
create view inventory_backing as
select h.*,h.quantity-coalesce(r.units,0)-coalesce((
    select sum(c.quantity) from match_claims c join inventory_transfers i using(execution_id)
    where c.sell_reference=h.reference
),0) as outstanding
from share_reservations h left join residual_releases r on r.reference=h.reference;

create or replace view eligible_limits as
select o.id,o.owner_id,o.account_id,o.instrument_id,o.quantity,o.price,o.created_at,
       o.order_side,o.reserved_amount,p.reference,o.quantity-o.claimed_quantity as remaining
from orders o join order_placements p on p.order_id=o.id and p.state='ACCEPTED'
    and p.owner_id=o.owner_id and p.account_id=o.account_id and p.instrument_id=o.instrument_id
    and p.order_side=o.order_side and p.price=o.price and p.quantity=o.quantity
join matchable_account a on a.id=o.account_id and a.user_id=o.owner_id
join matchable_stock i on i.id=o.instrument_id
where o.order_type='LIMIT' and o.cancelled_quantity=0 and o.claimed_quantity<o.quantity
    and ((o.status='PENDING' and o.filled_quantity=0 and o.claimed_quantity=0)
      or (o.status in ('PARTIALLY_FILLED','MATCHED_PENDING_SETTLEMENT') and o.claimed_quantity>0))
    and not exists(select from residual_releases where reference=p.reference)
    and o.price<'NaN'::numeric and o.quantity<'NaN'::numeric
    and not exists(select from execution_evidence t where t.execution_id is null
                   and o.id in (t.buy_order_id,t.sell_order_id));

create or replace view settlement_terms as
    SELECT c.execution_id,c.buy_reference,c.sell_reference,b.owner_id AS buyer_id,b.account_id AS buyer_account,
           s.owner_id AS seller_id,s.account_id AS seller_account,c.quantity*b.price AS reserved_cash,
           c.quantity AS reserved_shares,c.instrument_id,c.quantity,c.price,t.total_amount,
           c.quantity*b.price-t.total_amount AS price_improvement,t.settlement_status
    FROM match_claims c JOIN order_placements b ON b.reference=c.buy_reference
        JOIN order_placements s ON s.reference=c.sell_reference
        JOIN trades t USING(execution_id)
    WHERE c.confirmed_at IS NOT NULL;

create or replace view settlement_progress as
select t.*,c.buy_order_id,c.sell_order_id,
    case when t.settlement_status='SETTLED' then 'DONE'
         when f.execution_id is not null then 'FINALIZE'
         when p.execution_id is not null then 'FILL'
         when i.execution_id is not null then 'PAYOUT'
         when d.execution_id is not null then 'TRANSFER'
         else 'CAPTURE' end as next_step
from settlement_terms t
join match_claims c using(execution_id)
join orders b on b.id=c.buy_order_id
join orders s on s.id=c.sell_order_id
join accounts ba on ba.id=t.buyer_account and ba.user_id=t.buyer_id and ba.account_type='CASH'
join accounts sa on sa.id=t.seller_account and sa.user_id=t.seller_id and sa.account_type='CASH'
join cash_backing w on w.reference=t.buy_reference
join inventory_backing h on h.reference=t.sell_reference
left join cash_captures d on d.execution_id=t.execution_id
left join inventory_transfers i on i.execution_id=t.execution_id
left join cash_payouts p on p.execution_id=t.execution_id
left join order_fills f on f.execution_id=t.execution_id
where t.buyer_id<>t.seller_id and t.buyer_account<>t.seller_account
    and b.reserved_amount=b.quantity*b.price and s.reserved_amount is null
    and t.price between s.price and b.price
    and t.price=case when (b.created_at,b.id)<(s.created_at,s.id) then b.price else s.price end
    and t.total_amount=t.price*t.quantity and t.total_amount>0 and t.reserved_cash<'NaN'::numeric
    and (w.owner_id,w.account_id,w.amount)=(t.buyer_id,t.buyer_account,b.reserved_amount)
    and (h.owner_id,h.account_id,h.instrument_id,h.quantity)=(t.seller_id,t.seller_account,t.instrument_id,s.quantity)
    and ((w.outstanding>0 and w.state='HELD') or (w.outstanding=0 and w.state='CONSUMED'))
    and ((h.outstanding>0 and h.state='HELD') or (h.outstanding=0 and h.state='CONSUMED'))
    and (t.settlement_status='PENDING' or f.execution_id is not null)
    and b.status in ('MATCHING','MATCHED_PENDING_SETTLEMENT','PARTIALLY_FILLED','CANCELLING',
        'CANCEL_PENDING_SETTLEMENT','PARTIALLY_FILLED_CANCELLED','FILLED')
    and (b.status not in ('CANCELLING','CANCEL_PENDING_SETTLEMENT','PARTIALLY_FILLED_CANCELLED')
         or b.claimed_quantity<b.quantity)
    and (b.status='FILLED')=(b.filled_quantity=b.quantity)
    and exists(select from order_totals q where q.id=b.id
        and q.allocated=b.claimed_quantity and q.settled=b.filled_quantity)
    and b.order_type='LIMIT' and b.claimed_quantity>=t.quantity and b.instrument_id=t.instrument_id
    and b.order_side='BUY'
    and exists(select from order_placements a where a.reference=t.buy_reference and a.state='ACCEPTED'
        and (a.order_id,a.order_side,a.quantity,a.price,a.owner_id,a.account_id,a.instrument_id)
          =(b.id,b.order_side,b.quantity,b.price,b.owner_id,b.account_id,b.instrument_id))
    and s.status in ('MATCHING','MATCHED_PENDING_SETTLEMENT','PARTIALLY_FILLED','CANCELLING',
        'CANCEL_PENDING_SETTLEMENT','PARTIALLY_FILLED_CANCELLED','FILLED')
    and (s.status not in ('CANCELLING','CANCEL_PENDING_SETTLEMENT','PARTIALLY_FILLED_CANCELLED')
         or s.claimed_quantity<s.quantity)
    and (s.status='FILLED')=(s.filled_quantity=s.quantity)
    and exists(select from order_totals q where q.id=s.id
        and q.allocated=s.claimed_quantity and q.settled=s.filled_quantity)
    and s.order_type='LIMIT' and s.claimed_quantity>=t.quantity and s.instrument_id=t.instrument_id
    and s.order_side='SELL'
    and exists(select from order_placements a where a.reference=t.sell_reference and a.state='ACCEPTED'
        and (a.order_id,a.order_side,a.quantity,a.price,a.owner_id,a.account_id,a.instrument_id)
          =(s.id,s.order_side,s.quantity,s.price,s.owner_id,s.account_id,s.instrument_id))
    -- Reject surplus historical evidence even when every expected posting exists.
    and (select count(*) from wallet_transactions l where l.reference_id=t.execution_id::text
         and l.transaction_type in ('TRADE_DEBIT','TRADE_CREDIT','TRADE_REFUND'))
        = case when p.execution_id is not null then case when t.price_improvement>0 then 3 else 2 end
               when d.execution_id is not null then 1 else 0 end
    and (exists(select from wallet_transactions l where l.account_id=t.buyer_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='ORDER_BLOCK' and l.reference_id=t.buy_reference::text
        and l.amount=b.reserved_amount)) = (true)
    and (exists(select from wallet_transactions l where l.account_id=t.buyer_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='TRADE_DEBIT' and l.reference_id=t.execution_id::text
        and l.amount=t.reserved_cash)) = (d.execution_id is not null)
    and (exists(select from wallet_transactions l where l.account_id=t.seller_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='TRADE_CREDIT' and l.reference_id=t.execution_id::text
        and l.amount=t.total_amount)) = (p.execution_id is not null)
    and (exists(select from wallet_transactions l where l.account_id=t.buyer_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='TRADE_REFUND' and l.reference_id=t.execution_id::text
        and l.amount=t.price_improvement)) = (p.execution_id is not null and t.price_improvement>0);

-- One row per original matched BUY, with disjoint monetary partitions.
-- Unconfirmed claims are included. Captured amounts leave blocked cash and
-- remain in clearing until the atomic payout receipt appears.
create view cash_allocation_summary as
select p.reference,p.order_id,w.amount original,
    coalesce(sum(c.quantity*p.price) filter(where d.execution_id is null),0) as pending_capture,
    coalesce(sum(c.quantity*p.price) filter(where d.execution_id is not null and y.execution_id is null),0) as clearing,
    coalesce(sum(c.quantity*c.price) filter(where y.execution_id is not null),0) as paid,
    coalesce(sum(c.quantity*(p.price-c.price)) filter(where y.execution_id is not null),0) as improvement,
    w.amount-sum(c.quantity*p.price)-coalesce(r.units,0) as residual_hold,
    coalesce(r.units,0) as released
from order_placements p join match_claims c on c.buy_reference=p.reference
join wallet_reservations w on w.reference=p.reference
left join cash_captures d on d.execution_id=c.execution_id
left join cash_payouts y on y.execution_id=c.execution_id
left join residual_releases r on r.reference=p.reference
group by p.reference,w.amount,r.units;
