-- Empty at cutover. No references to, or writes on, operational tables.
create table audit_inbox (
    consumer_name text not null,
    event_id uuid not null,
    processed_at timestamptz not null default clock_timestamp(),
    source_topic text not null,
    source_partition integer not null check(source_partition >= 0),
    source_offset bigint not null check(source_offset >= 0),
    primary key(consumer_name,event_id)
);

create table trading_event_audit (
    consumer_name text not null,
    event_id uuid not null,
    event_type text not null,
    aggregate_type text not null,
    aggregate_id text not null,
    aggregate_sequence smallint not null check(aggregate_sequence in (1,2)),
    occurred_at timestamptz not null,
    envelope jsonb not null,
    primary key(consumer_name,event_id),
    foreign key(consumer_name,event_id) references audit_inbox,
    check(event_id=(envelope->>'eventId')::uuid and valid_event(event_type,envelope->'payload'))
);
create index audit_history on trading_event_audit(consumer_name,aggregate_type,aggregate_id,aggregate_sequence);
create index audit_time on trading_event_audit(occurred_at,event_type);

create function protect_audit() returns trigger language plpgsql as $$
begin
    raise exception 'Immutable trading audit evidence' using errcode='23514';
end $$;
create trigger immutable_inbox before update or delete on audit_inbox
    for each row execute function protect_audit();
create trigger immutable_audit before update or delete on trading_event_audit
    for each row execute function protect_audit();
