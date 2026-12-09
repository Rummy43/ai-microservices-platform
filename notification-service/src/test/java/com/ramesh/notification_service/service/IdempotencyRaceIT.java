package com.ramesh.notification_service.service;

import com.ramesh.events.UserCreatedEvent;
import com.ramesh.notification_service.ai.AiEnrichmentClient;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Two consumers receive the same event at the same moment (two replicas, or a
 * redelivery during a rebalance). Exactly one may send the notification; the other
 * must lose the claim before the side effect, and both outcomes must show up in metrics.
 *
 * <p>Runs against a real PostgreSQL (Testcontainers) because the guarantee comes from
 * the database's unique constraint and ON CONFLICT semantics, which a mock can't prove.
 */
@Testcontainers
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.admin.fail-fast=false",
        "notification.dlt.reprocess-interval-ms=3600000"
})
class IdempotencyRaceIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired NotificationService notificationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meterRegistry;

    @MockitoBean AiEnrichmentClient aiEnrichmentClient;

    @Test
    void concurrentDuplicateDeliverySendsExactlyOnce() throws Exception {
        // Hold both consumers inside the window between the fast-path check and the claim.
        when(aiEnrichmentClient.enrich(any(), any(), any())).thenAnswer(inv -> {
            Thread.sleep(1000);
            return Optional.empty();
        });

        String eventId = UUID.randomUUID().toString();
        UserCreatedEvent event = UserCreatedEvent.newBuilder()
                .setEventId(eventId)
                .setId(UUID.randomUUID().toString())
                .setEmail("race@example.test")
                .setFirstName("Race")
                .setLastName("Test")
                .build();

        double sentBefore = counter("notifications_sent_total");
        double duplicateBefore = counter("notifications_duplicate_total");

        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int partition : new int[]{0, 2}) {
            results.add(pool.submit(() -> {
                start.await();
                return notificationService.sendWelcomeNotification(event, "user-created-topic", partition, 0L, 1);
            }));
        }
        List<Boolean> outcomes = new ArrayList<>();
        for (Future<Boolean> f : results) {
            outcomes.add(f.get(30, TimeUnit.SECONDS));   // neither call may throw
        }
        pool.shutdown();

        assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        assertThat(count("select count(*) from processed_events where event_id = ?", eventId)).isEqualTo(1);
        assertThat(count("select count(*) from notification_log where email = ? and status = 'SENT'", "race@example.test")).isEqualTo(1);
        assertThat(count("select count(*) from notification_log where email = ? and status = 'SKIPPED'", "race@example.test")).isEqualTo(1);
        assertThat(counter("notifications_sent_total") - sentBefore).isEqualTo(1.0);
        assertThat(counter("notifications_duplicate_total") - duplicateBefore).isEqualTo(1.0);
    }

    private int count(String sql, String arg) {
        return jdbc.queryForObject(sql, Integer.class, arg);
    }

    private double counter(String name) {
        return meterRegistry.get(name).counter().count();
    }
}
