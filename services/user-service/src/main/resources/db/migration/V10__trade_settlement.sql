-- Matching owns scheduling only. Immutable receipts form a one-way proof chain.
create table settlements (
    execution_id uuid primary key references trades(execution_id),
    started_at timestamptz not null default now(),
    retry_at timestamptz default now(),
    attempts int not null default 0 check (attempts >= 0)
);
create index settlement_due on settlements(retry_at,execution_id) where retry_at is not null;
create table cash_captures (
    execution_id uuid primary key references settlements(execution_id),
    recorded_at timestamptz not null default now()
);
create trigger immutable_receipt before update or delete on cash_captures
    for each row execute function protect_execution();
create table inventory_transfers (
    execution_id uuid primary key references cash_captures(execution_id),
    recorded_at timestamptz not null default now()
);
create trigger immutable_receipt before update or delete on inventory_transfers
    for each row execute function protect_execution();
create table cash_payouts (
    execution_id uuid primary key references inventory_transfers(execution_id),
    recorded_at timestamptz not null default now()
);
create trigger immutable_receipt before update or delete on cash_payouts
    for each row execute function protect_execution();
create table order_fills (
    execution_id uuid primary key references cash_payouts(execution_id),
    recorded_at timestamptz not null default now()
);
create trigger immutable_receipt before update or delete on order_fills
    for each row execute function protect_execution();

-- Preserve V8's composite FK fence. Only HELD and proven CONSUMED retain backing.
alter table match_claims drop constraint claimed_cash_held, drop constraint claimed_inventory_held;
alter table wallet_reservations
    drop constraint wallet_reservations_state_check,
    add check (state in ('HELD','RELEASED','REJECTED','NOT_FOUND','CONSUMED')),
    add column backing varchar(16) generated always as
        (case when state='CONSUMED' then 'HELD' else state end) stored,
    add unique(reference,backing);
alter table match_claims add constraint claimed_cash_held foreign key (buy_reference,required_state)
    references wallet_reservations(reference,backing);
create function guard_wallet_consumption() returns trigger language plpgsql as $$
begin
    if new.state='CONSUMED' and (tg_op='INSERT' or old.state<>'HELD'
        or to_jsonb(old)-array['state','backing','updated_at'] <> to_jsonb(new)-array['state','backing','updated_at']
        or not exists(select from match_claims join cash_captures using(execution_id)
                      where buy_reference=new.reference)) then
        raise exception 'Missing consumption proof' using errcode='23514';
    end if;
    return new;
end $$;
create trigger check_consumption before insert or update on wallet_reservations
    for each row execute function guard_wallet_consumption();
create trigger immutable_consumption before update or delete on wallet_reservations
    for each row when (old.state='CONSUMED') execute function protect_execution();
alter table share_reservations
    drop constraint share_reservations_state_check,
    add check (state in ('HELD','RELEASED','REJECTED','NOT_FOUND','CONSUMED')),
    add column backing varchar(16) generated always as
        (case when state='CONSUMED' then 'HELD' else state end) stored,
    add unique(reference,backing);
alter table match_claims add constraint claimed_inventory_held foreign key (sell_reference,required_state)
    references share_reservations(reference,backing);
create function guard_share_consumption() returns trigger language plpgsql as $$
begin
    if new.state='CONSUMED' and (tg_op='INSERT' or old.state<>'HELD'
        or to_jsonb(old)-array['state','backing','updated_at'] <> to_jsonb(new)-array['state','backing','updated_at']
        or not exists(select from match_claims join inventory_transfers using(execution_id)
                      where sell_reference=new.reference)) then
        raise exception 'Missing consumption proof' using errcode='23514';
    end if;
    return new;
end $$;
create trigger check_consumption before insert or update on share_reservations
    for each row execute function guard_share_consumption();
create trigger immutable_consumption before update or delete on share_reservations
    for each row when (old.state='CONSUMED') execute function protect_execution();

-- Reserve headroom during clearing. Existing account updates cannot spend this capacity.
alter table accounts add column incoming_settlement numeric(19,4) not null default 0,
    add constraint settlement_capacity check (incoming_settlement>=0 and
        (incoming_settlement=0 or available_balance+blocked_balance+incoming_settlement<1e15));
create view settlement_clearing as
    select t.execution_id,t.reserved_cash,t.total_amount,t.price_improvement,
           case when p.execution_id is null then t.total_amount else 0 end as seller_due,
           case when p.execution_id is null then t.price_improvement else 0 end as buyer_due
    from settlement_terms t join cash_captures c using(execution_id) left join cash_payouts p using(execution_id);

-- V2 uniqueness is account-scoped. Bind each new settlement entry to its one
-- authorized account and amount, including entries arriving after finalization.
create index trade_ledger_by_execution on wallet_transactions(reference_id)
    where transaction_type in ('TRADE_DEBIT','TRADE_CREDIT','TRADE_REFUND');
create function check_trade_posting() returns trigger language plpgsql as $$
begin
    if new.status <> 'COMPLETED' or new.balance_after is null or not exists (
        select from settlement_terms t join settlements s using(execution_id)
        where t.execution_id=new.reference_id::uuid and t.execution_id::text=new.reference_id
          and case new.transaction_type
              when 'TRADE_DEBIT' then (new.account_id,new.amount)=(t.buyer_account,t.reserved_cash)
              when 'TRADE_CREDIT' then (new.account_id,new.amount)=(t.seller_account,t.total_amount)
              when 'TRADE_REFUND' then (new.account_id,new.amount)=(t.buyer_account,t.price_improvement)
          end
    ) then
        raise exception 'Conflicting settlement ledger entry' using errcode='23514';
    end if;
    return new;
end $$;
create trigger validate_trade_ledger before insert on wallet_transactions
    for each row when (new.transaction_type in ('TRADE_DEBIT','TRADE_CREDIT','TRADE_REFUND'))
    execute function check_trade_posting();

create trigger immutable_trade_ledger before update or delete on wallet_transactions
    for each row when (old.transaction_type in ('TRADE_DEBIT','TRADE_CREDIT','TRADE_REFUND'))
    execute function protect_execution();

-- A missing row is a reconciliation conflict. Revalidate both accepted snapshots and
-- original reservation/ledger evidence at every step, including completed replays.
create view settlement_progress as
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
join wallet_reservations w on w.reference=t.buy_reference
join share_reservations h on h.reference=t.sell_reference
left join cash_captures d on d.execution_id=t.execution_id
left join inventory_transfers i on i.execution_id=t.execution_id
left join cash_payouts p on p.execution_id=t.execution_id
left join order_fills f on f.execution_id=t.execution_id
where t.buyer_id<>t.seller_id and t.buyer_account<>t.seller_account
    and b.reserved_amount=t.reserved_cash and s.reserved_amount is null
    and t.price between s.price and b.price
    and t.price=case when (b.created_at,b.id)<(s.created_at,s.id) then b.price else s.price end
    and t.total_amount=t.price*t.quantity and t.total_amount>0 and t.reserved_cash<'NaN'::numeric
    and (w.owner_id,w.account_id,w.amount)=(t.buyer_id,t.buyer_account,t.reserved_cash)
    and (h.owner_id,h.account_id,h.instrument_id,h.quantity)=(t.seller_id,t.seller_account,t.instrument_id,t.quantity)
    and w.state=case when d.execution_id is null then 'HELD' else 'CONSUMED' end
    and h.state=case when i.execution_id is null then 'HELD' else 'CONSUMED' end
    and (t.settlement_status='PENDING' or f.execution_id is not null)
    and b.status=case when f.execution_id is null then 'MATCHED_PENDING_SETTLEMENT' else 'FILLED' end
    and b.filled_quantity=case when f.execution_id is null then 0 else t.quantity end
    and b.order_type='LIMIT' and b.quantity=t.quantity and b.instrument_id=t.instrument_id
    and b.order_side='BUY'
    and exists(select from order_placements a where a.reference=t.buy_reference and a.state='ACCEPTED'
        and (a.order_id,a.order_side,a.quantity,a.price,a.owner_id,a.account_id,a.instrument_id)
          =(b.id,b.order_side,b.quantity,b.price,b.owner_id,b.account_id,b.instrument_id))
    and s.status=case when f.execution_id is null then 'MATCHED_PENDING_SETTLEMENT' else 'FILLED' end
    and s.filled_quantity=case when f.execution_id is null then 0 else t.quantity end
    and s.order_type='LIMIT' and s.quantity=t.quantity and s.instrument_id=t.instrument_id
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
        and l.amount=t.reserved_cash)) = (true)
    and (exists(select from wallet_transactions l where l.account_id=t.buyer_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='TRADE_DEBIT' and l.reference_id=t.execution_id::text
        and l.amount=t.reserved_cash)) = (d.execution_id is not null)
    and (exists(select from wallet_transactions l where l.account_id=t.seller_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='TRADE_CREDIT' and l.reference_id=t.execution_id::text
        and l.amount=t.total_amount)) = (p.execution_id is not null)
    and (exists(select from wallet_transactions l where l.account_id=t.buyer_account and l.status='COMPLETED'
        and l.balance_after is not null and l.transaction_type='TRADE_REFUND' and l.reference_id=t.execution_id::text
        and l.amount=t.price_improvement)) = (p.execution_id is not null and t.price_improvement>0);

alter table trades drop constraint pending_execution, add column settled_at timestamptz,
    add constraint execution_lifecycle check (execution_id is null or
        (settlement_status is not null and ((settlement_status='PENDING' and settled_at is null)
         or (settlement_status='SETTLED' and settled_at is not null))));
drop trigger immutable_trade on trades;
create function guard_settlement() returns trigger language plpgsql as $$
begin
    if tg_op='INSERT' and new.settlement_status='PENDING' then return new; end if;
    if tg_op='UPDATE' and old.settlement_status='PENDING' and new.settlement_status='SETTLED'
        and to_jsonb(old)-array['settled_at','settlement_status']=to_jsonb(new)-array['settled_at','settlement_status']
        and exists(select from settlement_progress where execution_id=old.execution_id and next_step='FINALIZE') then
        return new;
    end if;
    raise exception 'Execution evidence is immutable' using errcode='23514';
end $$;
create trigger immutable_trade before insert or update or delete on trades
    for each row execute function guard_settlement();
