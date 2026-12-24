package com.dtp.marketdataservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"
})
class MarketDataServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
