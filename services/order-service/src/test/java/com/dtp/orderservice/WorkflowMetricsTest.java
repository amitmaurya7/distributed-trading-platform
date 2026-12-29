package com.dtp.orderservice;

import com.dtp.orderservice.service.WorkflowMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@Import(PostgresTestConfig.class)
@SpringBootTest(properties = {"spring.flyway.enabled=true", "dtp.observability=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
class WorkflowMetricsTest {
    @Test void emptyBookHasNoBacklogAndScrapesAreInMemory(@Autowired DataSource source) {
        var meters = new SimpleMeterRegistry();
        var metrics = new WorkflowMetrics(source, meters);
        metrics.sample();
        metrics.sample();
        var db = new JdbcTemplate(source);
        assertThat(meters.get("dtp.workflow.sampled").gauge().value()).isPositive();
        for (String key : "reserving releasing cancelling overdue claims claims_overdue settlements paused settlement_age outbox outbox_age".split(" ")) {
            assertThat(meters.get("dtp.workflow." + key).gauge().value()).isZero();
        }
        assertThat(db.queryForObject("select count(*) from orders", Long.class)).isZero();
    }

    @Test void unavailableDatabaseDoesNotReportZeroBacklog() throws Exception {
        var source = mock(DataSource.class);
        when(source.getConnection()).thenThrow(new SQLException());
        var meters = new SimpleMeterRegistry();
        new WorkflowMetrics(source, meters).sample();
        assertThat(meters.get("dtp.sample.failure").counter().count()).isOne();
        assertThat(meters.find("dtp.workflow.settlements").gauge()).isNull();
    }
}
