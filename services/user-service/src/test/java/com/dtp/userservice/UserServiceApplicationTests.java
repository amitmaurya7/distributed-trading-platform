package com.dtp.userservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import({PostgresTestConfig.class, JwtTestConfig.class})
class UserServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
