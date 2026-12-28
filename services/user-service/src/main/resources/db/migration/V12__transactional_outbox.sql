-- Future transitions only. No historical notifications on upgrade.
create table domain_outbox (
    id uuid primary key default gen_random_uuid(),
    producer_service text not null,
    aggregate_type text not null,
    aggregate_id text not null,
    aggregate_sequence smallint not null,
    event_type text not null,
    schema_version smallint not null default 1 check (schema_version=1),
    occurred_at timestamptz not null default clock_timestamp(),
    payload jsonb not null check (jsonb_typeof(payload)='object'),
    unique (event_type,aggregate_id),
    unique (aggregate_type,aggregate_id,aggregate_sequence),
    check ((event_type,aggregate_type,aggregate_sequence,producer_service) in (
        ('ORDER_PLACED','ORDER',1,'order-service'),
        ('ORDER_CANCELLED','ORDER',2,'order-service'),
        ('TRADE_EXECUTED','TRADE',1,'order-service'),
        ('TRADE_SETTLED','TRADE',2,'matching-engine-service'))),
    status text not null default 'PENDING' check(status in ('PENDING','SENDING','PUBLISHED','QUARANTINED')),
    attempts bigint not null default 0 check(attempts>=0),
    due_at timestamptz not null default clock_timestamp(),
    lease_token uuid,
    published_at timestamptz,
    last_error_code text check(last_error_code in ('SEND_UNCERTAIN','INVALID_RECORD')),
    check ((status='SENDING')=(lease_token is not null)),
    check ((status='PUBLISHED')=(published_at is not null))
);
-- due_at is the lease expiration during SENDING, otherwise the next retry time.
create index outbox_due on domain_outbox(due_at,id) where status in ('PENDING','SENDING');
create index outbox_predecessor on domain_outbox(aggregate_type,aggregate_id,aggregate_sequence)
    where status <> 'PUBLISHED';

create function protect_outbox() returns trigger language plpgsql as $$
begin
    if tg_op='DELETE' or old.status='PUBLISHED' or
        (new.id,new.producer_service,new.aggregate_type,new.aggregate_id,new.aggregate_sequence,
         new.event_type,new.schema_version,new.occurred_at,new.payload) is distinct from
        (old.id,old.producer_service,old.aggregate_type,old.aggregate_id,old.aggregate_sequence,
         old.event_type,old.schema_version,old.occurred_at,old.payload) then
        raise exception 'Immutable outbox evidence' using errcode='23514';
    end if;
    return new;
end $$;
create trigger immutable_outbox before update or delete on domain_outbox
    for each row execute function protect_outbox();

-- PlacementStore.finish links the flushed order to its accepted placement.
create function order_event() returns trigger language plpgsql as $$
begin
    if tg_table_name='order_placements' then
        insert into domain_outbox(producer_service,aggregate_type,aggregate_id,aggregate_sequence,event_type,payload)
        values ('order-service','ORDER',new.order_id::text,1,'ORDER_PLACED',
                jsonb_build_object('instrumentId',new.instrument_id::text,'side',new.order_side,
                                   'quantity',new.quantity::text,'limitPrice',new.price::text));
    else
        insert into domain_outbox(producer_service,aggregate_type,aggregate_id,aggregate_sequence,event_type,payload)
        values ('order-service','ORDER',new.id::text,2,'ORDER_CANCELLED',
                jsonb_build_object('cancelledQuantity',new.cancelled_quantity::text,
                                   'committedQuantity',new.claimed_quantity::text));
    end if;
    return new;
end $$;
create trigger placed_outbox after update of state on order_placements
    for each row when (old.state='RESERVING' and new.state='ACCEPTED') execute function order_event();
-- The release is final even when other allocations still await settlement.
create trigger cancelled_outbox after update of status on orders
    for each row when (old.status='CANCELLING' and new.cancelled_quantity>0 and
        new.status in ('CANCELLED','CANCEL_PENDING_SETTLEMENT','PARTIALLY_FILLED_CANCELLED'))
    execute function order_event();

-- Execution confirmation follows TradeWriter. V10 guard_settlement enforces FINALIZE.
create function trade_event() returns trigger language plpgsql as $$
declare
    executed boolean := tg_table_name='match_claims';
    evidence trades%rowtype;
begin
    select * into strict evidence from trades where execution_id=new.execution_id;
    insert into domain_outbox(producer_service,aggregate_type,aggregate_id,aggregate_sequence,event_type,payload)
    values (case when executed then 'order-service' else 'matching-engine-service' end,
            'TRADE',new.execution_id::text,case when executed then 1 else 2 end,
            case when executed then 'TRADE_EXECUTED' else 'TRADE_SETTLED' end,
            jsonb_build_object('buyOrderId',evidence.buy_order_id::text,'sellOrderId',evidence.sell_order_id::text,
                               'instrumentId',evidence.instrument_id::text,'quantity',evidence.quantity::text,
                               'price',evidence.price::text,'totalAmount',evidence.total_amount::text));
    return new;
end $$;
create trigger executed_outbox after update of confirmed_at on match_claims
    for each row when (old.confirmed_at is null and new.confirmed_at is not null)
    execute function trade_event();
create trigger settled_outbox after update of settlement_status on trades
    for each row when (old.settlement_status='PENDING' and new.settlement_status='SETTLED')
    execute function trade_event();

-- Validate the exact allowlist before dispatch, including records imported by an operator.
create function valid_event(kind text, body jsonb) returns boolean language sql immutable as $$
    select (select array_agg(k order by k collate "C") from jsonb_object_keys(body) k) =
        case kind
            when 'ORDER_PLACED' then array['instrumentId','limitPrice','quantity','side']
            when 'ORDER_CANCELLED' then array['cancelledQuantity','committedQuantity']
            else array['buyOrderId','instrumentId','price','quantity','sellOrderId','totalAmount']
        end
        and (select bool_and(jsonb_typeof(v)='string' and
            case when k='side' then v#>>'{}' in ('BUY','SELL')
                 when k like '%Id' then v#>>'{}' ~ '^[0-9]+$'
                 else v#>>'{}' ~ '^[0-9]+[.][0-9]{4}$' end)
             from jsonb_each(body) e(k,v))
$$;
