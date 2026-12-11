package com.ramesh.notification_service.config;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * HTTP client and circuit breaker for the optional AI enrichment call.
 *
 * <p>The call runs on the Kafka listener thread, so its worst case is consumer
 * latency. Two guards keep a slow or hung AI service from stalling consumption:
 * a short read timeout, and a circuit breaker that skips the call (fallback message)
 * after repeated failures. At startup the timeout budget is checked against
 * Kafka's poll interval: if one poll's records could each wait the full read timeout
 * and exceed max.poll.interval.ms, the consumer would be evicted from its group while
 * still working, so the service refuses to start.
 */
@Configuration
public class AiClientConfig {

    static final String BREAKER_NAME = "aiEnrichment";
    private static final int DEFAULT_MAX_POLL_RECORDS = 500;          // Kafka default
    private static final Duration DEFAULT_MAX_POLL_INTERVAL = Duration.ofMinutes(5); // Kafka default

    @Value("${ai.service.url:http://localhost:8083}")
    private String aiServiceUrl;

    @Value("${ai.service.connect-timeout:2s}")
    private Duration connectTimeout;

    @Value("${ai.service.read-timeout:5s}")
    private Duration readTimeout;

    @Bean
    public RestClient aiRestClient(KafkaProperties kafkaProperties) {
        validateTimeoutBudget(readTimeout, maxPollRecords(kafkaProperties), maxPollInterval(kafkaProperties));

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);

        return RestClient.builder()
                .baseUrl(aiServiceUrl)
                .requestFactory(factory)
                .build();
    }

    @Bean
    public CircuitBreaker aiEnrichmentCircuitBreaker(MeterRegistry meterRegistry) {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(circuitBreakerConfig());
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        return registry.circuitBreaker(BREAKER_NAME);
    }

    /** 5+ calls in the last 10 with at least half failing → open for 30 s, then probe with 2 calls. */
    public static CircuitBreakerConfig circuitBreakerConfig() {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build();
    }

    /**
     * Worst case for one poll: every record waits the full read timeout. That must stay
     * under max.poll.interval.ms with headroom, or Kafka evicts a consumer that is still
     * processing (observed 2026-12-10 with 360 s × 500 against 300 s).
     */
    public static void validateTimeoutBudget(Duration readTimeout, int maxPollRecords, Duration maxPollInterval) {
        Duration worstCase = readTimeout.multipliedBy(maxPollRecords);
        Duration budget = maxPollInterval.dividedBy(2); // 50% headroom for DB work and commits
        if (worstCase.compareTo(budget) > 0) {
            throw new IllegalStateException(String.format(
                    "AI read timeout %ss × max.poll.records %d = %ss exceeds half of max.poll.interval.ms (%ss). "
                            + "A hung AI service would get this consumer evicted from its group while it is still "
                            + "processing. Lower ai.service.read-timeout or spring.kafka.consumer.max-poll-records.",
                    readTimeout.toSeconds(), maxPollRecords, worstCase.toSeconds(), maxPollInterval.toSeconds()));
        }
    }

    private static int maxPollRecords(KafkaProperties props) {
        Integer configured = props.getConsumer().getMaxPollRecords();
        return configured != null ? configured : DEFAULT_MAX_POLL_RECORDS;
    }

    private static Duration maxPollInterval(KafkaProperties props) {
        String configured = props.getConsumer().getProperties().get("max.poll.interval.ms");
        return configured != null ? Duration.ofMillis(Long.parseLong(configured)) : DEFAULT_MAX_POLL_INTERVAL;
    }
}
