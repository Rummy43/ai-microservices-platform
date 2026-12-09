package com.ramesh.notification_service.service;

import com.ramesh.events.UserCreatedEvent;
import com.ramesh.notification_service.ai.AiEnrichmentClient;
import com.ramesh.notification_service.entity.NotificationLog;
import com.ramesh.notification_service.identity.IdentityContext;
import com.ramesh.notification_service.identity.IdentityContextHolder;
import com.ramesh.notification_service.metrics.NotificationMetricsService;
import com.ramesh.notification_service.repository.NotificationLogRepository;
import com.ramesh.notification_service.repository.ProcessedEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class NotificationService {

    private final ProcessedEventRepository processedEventRepository;
    private final NotificationLogRepository notificationLogRepository;
    private final NotificationMetricsService notificationMetricsService;
    private final AiEnrichmentClient aiEnrichmentClient;

    private static final String FALLBACK_MESSAGE = "Welcome! Your account has been created successfully.";

    /**
     * Processes a UserCreatedEvent so that concurrent deliveries of the same eventId
     * produce one notification: exactly one consumer can win the claim.
     *
     * <p>Order matters: (1) fast-path duplicate check, (2) AI enrichment (no side effects,
     * safe to repeat), (3) claim the eventId with INSERT ... ON CONFLICT DO NOTHING, and
     * only if the claim is won, (4) the side effect and the SENT record. A consumer that
     * loses a concurrent race gets claim = 0 and stops before the side effect. Metrics are
     * recorded after commit, so a rolled-back attempt is never counted as sent. (If the
     * commit itself fails after the side effect, the claim rolls back too and a redelivery
     * can send again: at-least-once for that narrow case, never a silent drop.)
     *
     * @return true if this call sent the notification, false if the event was a duplicate
     */
    @Transactional
    public boolean sendWelcomeNotification(UserCreatedEvent event,
                                        String topic,
                                        int partition,
                                        long offset,
                                        int attempt) {

        String eventId = event.getEventId().toString();

        // Fast path for the common, non-concurrent redelivery. Not a guarantee.
        if (processedEventRepository.existsByEventId(eventId)) {
            recordDuplicate(event, eventId, attempt, "Duplicate event detected — skipping");
            return false;
        }

        try {
            // AI enrichment is non-fatal — falls back to FALLBACK_MESSAGE on any failure
            UUID userId = UUID.fromString(event.getId().toString());
            String userName = event.getFirstName().toString() + " " + event.getLastName().toString();
            String message = aiEnrichmentClient.enrich(userId, userName, event.getEmail().toString())
                    .orElse(FALLBACK_MESSAGE);

            // The guarantee: the database decides who processes this eventId.
            int claimed = processedEventRepository.claim(eventId, "USER_CREATED", topic, partition, offset);
            if (claimed == 0) {
                recordDuplicate(event, eventId, attempt, "Duplicate event lost the processing claim — skipping");
                return false;
            }

            log.info("Sending welcome notification | userId: {} | email: {} | attempt: {}",
                    event.getId(), event.getEmail(), attempt);

            logNotification(event, attempt, "SENT", null, message);
            afterCommit(notificationMetricsService::incrementSent);

            log.info("Welcome notification sent | userId: {} | email: {} | message: {}",
                    event.getId(), event.getEmail(), message);
            return true;

        } catch (Exception ex) {
            log.error("Failed to send welcome notification | userId: {} | email: {} | error: {}",
                    event.getId(), event.getEmail(), ex.getMessage());
            notificationMetricsService.incrementFailed();
            logNotification(event, attempt, "FAILED", ex.getMessage(), null);
            throw ex;
        }
    }

    private void recordDuplicate(UserCreatedEvent event, String eventId, int attempt, String reason) {
        log.warn("{} | eventId: {} | userId: {} | attempt: {}", reason, eventId, event.getId(), attempt);
        logNotification(event, attempt, "SKIPPED", reason, null);
        afterCommit(notificationMetricsService::incrementDuplicate);
    }

    /** Runs the action only if the surrounding transaction commits. */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void logNotification(UserCreatedEvent event,
                                 int attempt,
                                 String status,
                                 String errorMessage,
                                 String message) {

        // Identity is bound to the consumer thread by KafkaConsumerService from
        // the event's propagated Kafka headers.
        IdentityContext actor = IdentityContextHolder.get().orElse(null);

        notificationLogRepository.save(NotificationLog.builder()
                .userId(event.getId().toString())
                .email(event.getEmail().toString())
                .notificationType("WELCOME")
                .status(status)
                .attemptNumber(attempt)
                .errorMessage(errorMessage)
                .message(message)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .actorUsername(actor != null ? actor.username() : null)
                .actorEmail(actor != null ? actor.email() : null)
                .actorRoles(actor != null && !actor.roles().isEmpty() ? actor.rolesAsString() : null)
                .build());
    }
}
