package com.ramesh.notification_service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Boots the full application context against a real PostgreSQL (Flyway migrations
 * included), so the test needs no locally running database. Kafka listeners stay
 * stopped: this test checks wiring and schema, not messaging.
 */
@Testcontainers
@SpringBootTest(properties = {
		"spring.kafka.listener.auto-startup=false",
		"spring.kafka.bootstrap-servers=localhost:1",
		"spring.kafka.admin.fail-fast=false",
		"notification.dlt.reprocess-interval-ms=3600000"
})
class NotificationServiceApplicationTests {

	@Container
	@ServiceConnection
	static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

	@Test
	void contextLoads() {
	}
}
