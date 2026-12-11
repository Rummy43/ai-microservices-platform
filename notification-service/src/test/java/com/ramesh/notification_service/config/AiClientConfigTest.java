package com.ramesh.notification_service.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiClientConfigTest {

    @Test
    void thePreviousSettingsAreRejected() {
        // 360 s read timeout × 500 records (Kafka default) against a 300 s poll interval:
        // the configuration that produced the zombie consumer on 2026-12-10.
        assertThatThrownBy(() -> AiClientConfig.validateTimeoutBudget(
                Duration.ofSeconds(360), 500, Duration.ofMinutes(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("evicted from its group");
    }

    @Test
    void theNewDefaultsFitWithHeadroom() {
        // application.yaml defaults: 5 s read timeout × 20 records = 100 s, under 150 s.
        assertThatCode(() -> AiClientConfig.validateTimeoutBudget(
                Duration.ofSeconds(5), 20, Duration.ofMinutes(5)))
                .doesNotThrowAnyException();
    }

    @Test
    void fiveSecondsTimesFiftyRecordsIsRejected() {
        // 250 s worst case leaves no headroom under a 300 s poll interval.
        assertThatThrownBy(() -> AiClientConfig.validateTimeoutBudget(
                Duration.ofSeconds(5), 50, Duration.ofMinutes(5)))
                .isInstanceOf(IllegalStateException.class);
    }
}
