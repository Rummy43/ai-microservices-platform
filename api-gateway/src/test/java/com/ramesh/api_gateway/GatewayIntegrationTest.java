package com.ramesh.api_gateway;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The gateway end to end over real HTTP: Tomcat, Spring Security, both rate-limit
 * layers, identity propagation and proxying to a stub downstream service that records
 * what it receives. Only token signature checking is replaced (JwtDecoder), so no
 * Keycloak is needed. Clients at different addresses are simulated with
 * X-Forwarded-For, which the gateway honours from trusted proxies (127.0.0.1 here).
 *
 * <p>Refresh periods are set to 60s so a bucket cannot refill mid-test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limit.client-ip.limit-for-period=50",
        "gateway.rate-limit.client-ip.refresh-period=60s",
        "gateway.rate-limit.user.limit-for-period=20",
        "gateway.rate-limit.user.refresh-period=60s",
        "gateway.rate-limit.idle-ttl=120s"
})
class GatewayIntegrationTest {

    /** Stand-in for user-service: records the identity headers of every request it receives. */
    static final HttpServer downstream;
    static final ConcurrentLinkedQueue<Map<String, String>> received = new ConcurrentLinkedQueue<>();

    static {
        try {
            downstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        downstream.createContext("/", exchange -> {
            var h = exchange.getRequestHeaders();
            received.add(Map.of(
                    "name", String.valueOf(h.getFirst("X-User-Name")),
                    "email", String.valueOf(h.getFirst("X-User-Email")),
                    "roles", String.valueOf(h.getFirst("X-User-Roles")),
                    "nameHeaderCount", String.valueOf(h.getOrDefault("X-User-Name", List.of()).size())));
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        downstream.start();
    }

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        registry.add("USER_SERVICE_URI", () -> "http://127.0.0.1:" + downstream.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        downstream.stop(0);
    }

    @LocalServerPort
    int port;

    @MockitoBean
    JwtDecoder jwtDecoder;

    @Autowired
    io.micrometer.core.instrument.MeterRegistry meterRegistry;

    private final HttpClient http = HttpClient.newHttpClient();

    /** Tokens are "user.<name>.<ROLE>" (bearer tokens allow only [A-Za-z0-9-._~+/]); anything else is an invalid token. */
    @BeforeEach
    void tokens() {
        when(jwtDecoder.decode(anyString())).thenAnswer(inv -> {
            String token = inv.getArgument(0);
            String[] parts = token.split("\\.");
            if (parts.length != 3 || !parts[0].equals("user")) {
                throw new BadJwtException("invalid token");
            }
            Instant now = Instant.now();
            return Jwt.withTokenValue(token)
                    .header("alg", "RS256")
                    .subject("sub-" + parts[1])
                    .claim("preferred_username", parts[1])
                    .claim("email", parts[1] + "@example.test")
                    .claim("realm_access", Map.of("roles", List.of(parts[2])))
                    .issuedAt(now)
                    .expiresAt(now.plusSeconds(300))
                    .build();
        });
        received.clear();
    }

    @Test
    void anonymousFloodFromOneAddressDoesNotLockOutOtherClients() throws Exception {
        List<Integer> flood = IntStream.range(0, 60)
                .mapToObj(i -> call("/api/v1/users", null, "203.0.113.66", Map.of()))
                .toList();

        assertThat(count(flood, s -> s == 401)).isEqualTo(50);
        assertThat(count(flood, s -> s == 429)).isEqualTo(10);
        assertThat(received).isEmpty(); // nothing unauthenticated reached the service

        assertThat(call("/api/v1/users", "user.alice.USER", "198.51.100.1", Map.of())).isEqualTo(200);
    }

    @Test
    void userLimitFollowsTheUserAcrossAddressesAndOnlyAffectsThatUser() {
        List<Integer> burst = IntStream.range(0, 25)
                .mapToObj(i -> call("/api/v1/users", "user.bob.USER", "198.51.100." + (10 + i), Map.of()))
                .toList();

        assertThat(count(burst, s -> s == 200)).isEqualTo(20);
        assertThat(count(burst, s -> s == 429)).isEqualTo(5);
        assertThat(call("/api/v1/users", "user.carol.USER", "198.51.100.10", Map.of())).isEqualTo(200);
    }

    @Test
    void perAddressLimitAlsoCoversAuthenticatedTraffic() {
        List<Integer> statuses = IntStream.range(0, 51)
                .mapToObj(i -> call("/api/v1/users", "user.u" + i + ".USER", "203.0.113.7", Map.of()))
                .toList();

        assertThat(count(statuses.subList(0, 50), s -> s == 200)).isEqualTo(50);
        assertThat(statuses.get(50)).isEqualTo(429);
        assertThat(meterRegistry.get("gateway_ratelimit_rejected").tag("layer", "client_ip").counter().count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void spoofedIdentityHeadersAreReplacedWithTheTokenIdentity() {
        int status = call("/api/v1/users", "user.dave.USER", "198.51.100.40", Map.of(
                "X-User-Name", "admin",
                "x-user-roles", "ADMIN",
                "X-User-Email", "boss@evil.test"));

        assertThat(status).isEqualTo(200);
        Map<String, String> seen = received.poll();
        assertThat(seen).containsEntry("name", "dave")
                .containsEntry("email", "dave@example.test")
                .containsEntry("roles", "USER")
                .containsEntry("nameHeaderCount", "1");
    }

    @Test
    void authenticationAndAuthorizationAreEnforced() {
        assertThat(call("/api/v1/users", null, "198.51.100.50", Map.of())).isEqualTo(401);
        assertThat(call("/api/v1/users", "garbage", "198.51.100.50", Map.of())).isEqualTo(401);
        assertThat(call("/api/v1/admin/health", "user.erin.USER", "198.51.100.50", Map.of())).isEqualTo(403);
        assertThat(call("/api/v1/admin/health", "user.root.ADMIN", "198.51.100.50", Map.of())).isEqualTo(200);
    }

    @Test
    void actuatorIsNeverRateLimited() {
        List<Integer> statuses = IntStream.range(0, 80)
                .mapToObj(i -> call("/actuator/health", null, "203.0.113.99", Map.of()))
                .toList();
        assertThat(count(statuses, s -> s == 200)).isEqualTo(80);
    }

    private int call(String path, String token, String clientIp, Map<String, String> headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-For", clientIp)
                    .GET();
            if (token != null) b.header("Authorization", "Bearer " + token);
            headers.forEach(b::header);
            return http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long count(List<Integer> statuses, IntPredicate p) {
        return statuses.stream().filter(p::test).count();
    }
}
