package com.ramesh.notification_service.repository;

import com.ramesh.notification_service.entity.ProcessedEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, UUID> {

    boolean existsByEventId(String eventId);

    /**
     * Claims an event for processing. Returns 1 if this caller won the claim, 0 if
     * the event was already claimed.
     *
     * <p>The INSERT runs immediately (not deferred to commit), so the outcome is known
     * inside the transaction, before any side effect. When two consumers race on the same
     * eventId, PostgreSQL makes the second INSERT wait for the first transaction: if
     * the first commits, the second gets 0; if it rolls back, the second wins. No
     * exception is thrown, so the surrounding transaction is never marked rollback-only.
     */
    @Modifying
    @Query(value = """
            INSERT INTO processed_events (event_id, event_type, processed_at, topic, partition_number, offset_number)
            VALUES (:eventId, :eventType, now(), :topic, :partition, :offset)
            ON CONFLICT (event_id) DO NOTHING
            """, nativeQuery = true)
    int claim(@Param("eventId") String eventId,
              @Param("eventType") String eventType,
              @Param("topic") String topic,
              @Param("partition") int partition,
              @Param("offset") long offset);
}
