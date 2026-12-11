package com.ramesh.notification_service.ai;

import com.ramesh.notification_service.config.AiClientConfig;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The AI call against a real HTTP server that hangs (accepts, never answers), the
 * failure that turned the consumer into a zombie on 2026-12-10. Enrichment must give up
 * at the read timeout, and once the breaker opens, stop calling the hung service.
 */
class AiEnrichmentClientTest {

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private String start(boolean hang) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            if (hang) {
                try { Thread.sleep(60_000); } catch (InterruptedException ignored) { }
                return;
            }
            byte[] body = """
                    {"success":true,"message":"ok","data":{"enrichedMessage":"Welcome, Ada!","modelUsed":"test","processingTimeMs":3}}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private AiEnrichmentClient client(String baseUrl, Duration readTimeout) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(1));
        f.setReadTimeout(readTimeout);
        RestClient rest = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
        return new AiEnrichmentClient(rest, CircuitBreaker.of("test", AiClientConfig.circuitBreakerConfig()));
    }

    @Test
    void returnsTheEnrichedMessageWhenTheServiceAnswers() throws IOException {
        AiEnrichmentClient c = client(start(false), Duration.ofSeconds(2));
        assertThat(c.enrich(UUID.randomUUID(), "Ada", "ada@example.test")).contains("Welcome, Ada!");
    }

    @Test
    void aHungServiceCostsAtMostTheReadTimeout() throws IOException {
        AiEnrichmentClient c = client(start(true), Duration.ofMillis(300));
        long t0 = System.nanoTime();
        Optional<String> result = c.enrich(UUID.randomUUID(), "Ada", "ada@example.test");
        long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();

        assertThat(result).isEmpty();
        assertThat(ms).isBetween(250L, 2_000L);
    }

    @Test
    void afterRepeatedFailuresTheBreakerStopsCallingTheHungService() throws IOException {
        AiEnrichmentClient c = client(start(true), Duration.ofMillis(200));
        for (int i = 0; i < 5; i++) {
            c.enrich(UUID.randomUUID(), "Ada", "ada@example.test"); // 5 timeouts → breaker opens
        }
        int hitsWhenOpened = hits.get();

        long t0 = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            assertThat(c.enrich(UUID.randomUUID(), "Ada", "ada@example.test")).isEmpty();
        }
        long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();

        assertThat(hitsWhenOpened).isEqualTo(5);
        assertThat(hits.get()).isEqualTo(5);   // no further calls reached the hung service
        assertThat(ms).isLessThan(500L);       // 100 records' enrichment skipped instantly
    }
}
