package com.ramesh.api_gateway.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.io.IOException;

/** Writes the 429 response and counts the rejection by layer and reason. */
@Component
@RequiredArgsConstructor
public class RateLimitResponder {

    private final MeterRegistry meterRegistry;

    public void reject(HttpServletResponse response, String layer, KeyedRateLimiter.Decision decision)
            throws IOException {
        meterRegistry.counter("gateway_ratelimit_rejected",
                "layer", layer,
                "reason", decision == KeyedRateLimiter.Decision.REJECTED_KEY_CAPACITY ? "key_capacity" : "limit")
                .increment();
        response.setStatus(429);
        response.setHeader("Retry-After", "1");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(
                "{\"error\":\"TOO_MANY_REQUESTS\",\"message\":\"Rate limit exceeded, please retry later\"}");
    }
}
