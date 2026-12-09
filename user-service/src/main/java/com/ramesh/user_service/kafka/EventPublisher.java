package com.ramesh.user_service.kafka;

import org.springframework.kafka.support.SendResult;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import com.ramesh.events.UserCreatedEvent;
import com.ramesh.user_service.common.CorrelationConstants;
import com.ramesh.user_service.common.IdentityHeaders;
import com.ramesh.user_service.identity.IdentityContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;

@Component
@RequiredArgsConstructor
@Slf4j
public class EventPublisher {

    private static final String TOPIC = "user-created-topic";
    private static final Duration ACK_TIMEOUT = Duration.ofSeconds(30);

    private final KafkaTemplate<String, Object> kafkaTemplate;

    /**
     * Publishes a {@link UserCreatedEvent} together with the originating request's
     * trace and identity context as Kafka headers.
     *
     * <p>The context is supplied explicitly (from the persisted outbox row) rather
     * than read from MDC/ThreadLocal, because publishing happens on the scheduled
     * outbox thread where that ambient context is not present.
     */
    public void publishUserCreatedEvent(UserCreatedEvent event,
                                        String traceId,
                                        IdentityContext actor) {

        log.info("Publishing UserCreatedEvent | userId: {} | email: {} | actor: {}",
                event.getId(), event.getEmail(), actor != null ? actor.username() : null);

        try {
            ProducerRecord<String, Object> record = new ProducerRecord<>(
                    TOPIC,
                    event.getId().toString(),
                    event
            );

            addHeader(record, CorrelationConstants.KAFKA_TRACE_ID_HEADER, traceId);
            if (actor != null) {
                addHeader(record, IdentityHeaders.KAFKA_USER_NAME, actor.username());
                addHeader(record, IdentityHeaders.KAFKA_USER_EMAIL, actor.email());
                addHeader(record, IdentityHeaders.KAFKA_USER_ROLES, actor.rolesAsString());
            }

            // Wait for the broker's acknowledgement. The caller (the outbox publisher) marks
            // the row PUBLISHED only if this returns normally; any failure propagates so the
            // row is retried. A retry after an ambiguous failure can create a duplicate, which
            // the idempotent consumer absorbs: at-least-once, never silently dropped.
            SendResult<String, Object> result = awaitAck(kafkaTemplate.send(record), event);
            try {
                if (traceId != null) {
                    MDC.put(CorrelationConstants.TRACE_ID, traceId);
                }
                log.info("Successfully published UserCreatedEvent | traceId: {} | userId: {} | email: {} | partition: {} | offset: {}",
                        traceId,
                        event.getId(),
                        event.getEmail(),
                        result.getRecordMetadata().partition(),
                        result.getRecordMetadata().offset());
            } finally {
                MDC.remove(CorrelationConstants.TRACE_ID);
            }
        } catch (Exception ex) {
            log.error("Exception while preparing UserCreatedEvent for userId: {} | error: {}",
                    event.getId(), ex.getMessage(), ex);
            throw ex;
        }
    }

    private SendResult<String, Object> awaitAck(CompletableFuture<SendResult<String, Object>> future,
                                                UserCreatedEvent event) {
        try {
            return future.get(ACK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException ex) {
            throw new IllegalStateException("Kafka did not acknowledge UserCreatedEvent " + event.getEventId()
                    + ": " + ex.getCause().getMessage(), ex.getCause());
        } catch (TimeoutException ex) {
            throw new IllegalStateException("No Kafka acknowledgement within " + ACK_TIMEOUT.toSeconds()
                    + "s for UserCreatedEvent " + event.getEventId(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting Kafka acknowledgement", ex);
        }
    }

    private void addHeader(ProducerRecord<String, Object> record, String key, String value) {
        if (StringUtils.hasText(value)) {
            record.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
        }
    }
}