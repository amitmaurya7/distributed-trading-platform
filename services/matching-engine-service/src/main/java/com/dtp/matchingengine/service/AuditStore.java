package com.dtp.matchingengine.service;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;

@Repository
public class AuditStore {
    enum Outcome { PROCESSED, DUPLICATE, CONFLICT }

    private final JdbcTemplate db;

    public AuditStore(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(timeout = 5)
    public Outcome append(String group, AuditEvent event, ConsumerRecord<byte[],byte[]> source) {
        int inserted = db.update("""
                insert into audit_inbox(consumer_name,event_id,source_topic,source_partition,source_offset)
                values(?,?,?,?,?) on conflict (consumer_name,event_id) do nothing
                """,group,event.id(),source.topic(),source.partition(),source.offset());
        if (inserted == 0) {
            // READ COMMITTED refreshes the snapshot after a competing insert commits.
            boolean same = db.queryForObject("""
                    select envelope=?::jsonb from trading_event_audit where consumer_name=? and event_id=?
                    """,Boolean.class,event.json(),group,event.id());
            return same ? Outcome.DUPLICATE : Outcome.CONFLICT;
        }
        int written = db.update("""
                insert into trading_event_audit(consumer_name,event_id,event_type,aggregate_type,
                    aggregate_id,aggregate_sequence,occurred_at,envelope) values(?,?,?,?,?,?,?,?::jsonb)
                """,group,event.id(),event.type(),event.aggregate(),event.key(),event.sequence(),
                Timestamp.from(event.time()),event.json());
        if (written != 1) throw new IllegalStateException("Missing audit effect");
        return Outcome.PROCESSED;
    }
}
