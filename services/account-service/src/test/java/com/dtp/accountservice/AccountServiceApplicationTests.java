package com.dtp.accountservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"
})
@Import(PostgresTestConfig.class)
class AccountServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
