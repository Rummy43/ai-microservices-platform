package com.ramesh.user_service.kafka;

import com.ramesh.events.UserCreatedEvent;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The outbox marks a row PUBLISHED only if publishUserCreatedEvent returns normally,
 * so a failed broker acknowledgement must surface as an exception (which sends the
 * row down the retry path) instead of being logged and swallowed in a callback.
 */
class EventPublisherAckTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
    private final EventPublisher eventPublisher = new EventPublisher(kafkaTemplate);

    @Test
    void failedAcknowledgementPropagatesSoTheOutboxRetries() {
        CompletableFuture<SendResult<String, Object>> failed = new CompletableFuture<>();
        failed.completeExceptionally(new org.apache.kafka.common.errors.TimeoutException("Expiring 1 record(s)"));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failed);

        assertThatThrownBy(() -> eventPublisher.publishUserCreatedEvent(sampleEvent(), "trace-1", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Kafka did not acknowledge")
                .hasRootCauseMessage("Expiring 1 record(s)");
    }

    private UserCreatedEvent sampleEvent() {
        return UserCreatedEvent.newBuilder()
                .setEventId("11111111-1111-1111-1111-111111111111")
                .setId("22222222-2222-2222-2222-222222222222")
                .setEmail("ack@example.test")
                .setFirstName("Ack")
                .setLastName("Test")
                .build();
    }
}
