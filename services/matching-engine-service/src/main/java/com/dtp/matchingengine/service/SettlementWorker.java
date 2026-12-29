package com.dtp.matchingengine.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

@Component
@ConditionalOnProperty(name="settlement.enabled", havingValue="true")
public class SettlementWorker {
    private static final Logger log = LoggerFactory.getLogger(SettlementWorker.class);
    private final JdbcTemplate db;
    private final Map<String, RestClient> destinations;

    public SettlementWorker(JdbcTemplate db, Environment env) {
        this.db = db;
        String token = env.getProperty("SETTLEMENT_TOKEN", "");
        if (!token.matches("[a-f0-9]{64}") || Stream.of("ORDER_RESERVATION_TOKEN", "ORDER_SHARE_TOKEN",
                "MATCHING_TOKEN", "PORTFOLIO_ACCOUNT_TOKEN", "JWT_SECRET_BASE64")
                .anyMatch(key -> token.equals(env.getProperty(key)))) {
            throw new IllegalArgumentException("Distinct settlement credential required");
        }
        var account = client(env.getProperty("ACCOUNT_SERVICE_BASE_URL", "http://localhost:8082"), token);
        destinations = Map.of("CAPTURE", account, "PAYOUT", account,
                "TRANSFER", client(env.getProperty("PORTFOLIO_SERVICE_BASE_URL", "http://localhost:8086"), token),
                "FILL", client(env.getProperty("ORDER_SERVICE_BASE_URL", "http://localhost:8084"), token));
    }

    private static RestClient client(String url, String token) {
        URI origin = URI.create(url);
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())
                || !("https".equals(origin.getScheme()) || ("http".equals(origin.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(origin.getHost())))) {
            throw new IllegalArgumentException("Expected trusted HTTPS or loopback origin");
        }
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().baseUrl(origin.resolve("/internal/v1/settlements").toString())
                .requestFactory(factory).defaultHeaders(h -> h.setBearerAuth(token))
                .defaultStatusHandler(s -> s.is3xxRedirection(), (req, res) -> {
                    throw new IllegalStateException("Settlement redirect refused");
                }).build();
    }

    // Every statement commits independently. Expiry permits redelivery, never compensation.
    @Scheduled(fixedDelay=1000)
    public void poll() {
        try {
            db.update("""
                    insert into settlements(execution_id)
                    select t.execution_id from settlement_terms t
                    where settlement_status='PENDING'
                      and not exists(select from settlements s where s.execution_id=t.execution_id)
                    order by t.execution_id limit 10 on conflict do nothing
                    """);
            for (int n=0; n<10; n++) {
                var work = db.query("""
                        update settlements set attempts=attempts+1,
                            retry_at=now()+make_interval(secs=>5*(1 << least(attempts,6)))
                        where execution_id=(select execution_id from settlements where retry_at<=now()
                            order by retry_at,execution_id limit 1 for update skip locked)
                        returning execution_id,attempts
                        """, (rs, row) -> new Lease(rs.getObject(1, UUID.class),rs.getInt(2)));
                if (work.isEmpty()) return;
                advance(work.getFirst());
            }
        } catch (RuntimeException failure) {
            log.warn("event=settlement_retry type={}", failure.getClass().getSimpleName());
            io.micrometer.core.instrument.Metrics.counter("dtp.settlement", "outcome", "retry").increment();
        }
    }

    record Lease(UUID id, int attempt) {}

    void advance(Lease lease) {
        UUID id = lease.id();
        var steps = db.queryForList("select next_step from settlement_progress where execution_id=?", String.class, id);
        if (steps.isEmpty()) {
            pause(lease);
            return;
        }
        String step = steps.getFirst();
        if ("FINALIZE".equals(step)) {
            db.update("""
                    with completed as (
                        update trades set settlement_status='SETTLED',settled_at=clock_timestamp()
                        where execution_id=? and settlement_status='PENDING' returning execution_id
                    ) update settlements set retry_at=null where execution_id in (select execution_id from completed)
                    """, id);
            return;
        }
        if ("DONE".equals(step)) return;
        try {
            var proof = destinations.get(step).post().uri("/{id}/{step}", id, step).retrieve().body(UUID.class);
            if (!id.equals(proof)) {
                pause(lease);
                return;
            }
            io.micrometer.core.instrument.Metrics.counter("dtp.settlement", "outcome", "receipt").increment();
            db.update("""
                    update settlements set retry_at=now(),attempts=0
                    where execution_id=? and attempts=? and retry_at is not null
                    """, id, lease.attempt());
        } catch (HttpClientErrorException.Conflict inconsistent) {
            pause(lease);
        }
    }

    private void pause(Lease lease) {
        db.update("update settlements set retry_at=null where execution_id=? and attempts=?", lease.id(), lease.attempt());
        log.error("event=settlement_reconciliation_required execution={}", lease.id());
        io.micrometer.core.instrument.Metrics.counter("dtp.settlement", "outcome", "paused").increment();
    }
}
