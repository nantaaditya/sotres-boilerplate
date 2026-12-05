package com.nantaaditya.sotres;

import com.nantaaditya.sotres.e2e.support.E2eTestConfig;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(E2eTestConfig.class)
@AutoConfigureTestRestTemplate
public class BaseIntegrationTest {

  // One container for the whole JVM, never stopped here (Ryuk removes it): Spring caches contexts
  // across test classes, and a container stopped after one class leaves them pointing at nothing.
  @ServiceConnection
  protected static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine")
          .withInitScript("e2e/init.sql");

  static {
    POSTGRES.start();
  }
}
