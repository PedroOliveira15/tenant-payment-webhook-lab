package br.dev.pedro.tenantpayments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@TestConfiguration(proxyBeanMethods = false)
class PostgresTestConfiguration {
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() throws IOException {
        var image = new ClassPathResource("postgres-image.txt");
        return new PostgreSQLContainer(image.getContentAsString(StandardCharsets.UTF_8).strip());
    }
}
