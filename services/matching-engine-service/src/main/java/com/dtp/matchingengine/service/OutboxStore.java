package com.dtp.matchingengine.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public class OutboxStore {
    record Event(UUID id, UUID token, String aggregate, String key, String json, long attempt) {}

    private final JdbcTemplate db;

    public OutboxStore(JdbcTemplate db) {
        this.db = db;
    }

    // One autocommitted statement per claim. Never lease a batch that waits behind slow sends.
    Event claim(long leaseMs) {
        return db.query("""
                with candidate as (
                    select o.id from domain_outbox o
                    where o.status in ('PENDING','SENDING') and o.due_at<=now()
                      and not exists (
                        select from domain_outbox p where p.aggregate_type=o.aggregate_type
                          and p.aggregate_id=o.aggregate_id and p.aggregate_sequence<o.aggregate_sequence
                          and p.status<>'PUBLISHED')
                    order by o.due_at,o.id limit 1 for update of o skip locked
                )
                update domain_outbox e set lease_token=gen_random_uuid(),status='SENDING',
                    attempts=attempts+1,due_at=clock_timestamp()+?*interval '1 millisecond'
                from candidate where e.id=candidate.id
                returning e.id,lease_token,aggregate_type,aggregate_id,attempts,
                    case when valid_event(event_type,payload) then jsonb_build_object(
                        'eventId',e.id,'eventType',event_type,'schemaVersion',schema_version,
                        'aggregateType',aggregate_type,'aggregateId',aggregate_id,
                        'aggregateSequence',aggregate_sequence,'producerService',producer_service,
                        'occurredAt',to_char(occurred_at at time zone 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                        'payload',payload)::text end as envelope
                """, (r,n) -> new Event(r.getObject("id",UUID.class), r.getObject("lease_token",UUID.class),
                r.getString("aggregate_type"),r.getString("aggregate_id"),r.getString("envelope"),
                r.getLong("attempts")), leaseMs).stream().findFirst().orElse(null);
    }

    int complete(Event event, String status, String error, long delayMs) {
        return db.update("""
                update domain_outbox set status=?,last_error_code=?,lease_token=null,
                    published_at=case when ?='PUBLISHED' then clock_timestamp() end,
                    due_at=clock_timestamp()+?*interval '1 millisecond'
                where id=? and status='SENDING' and lease_token=? and due_at>clock_timestamp()
                """,status,error,status,delayMs,event.id(),event.token());
    }
}
