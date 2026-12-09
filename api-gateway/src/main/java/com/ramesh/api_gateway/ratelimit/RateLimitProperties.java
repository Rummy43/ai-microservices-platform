package com.ramesh.api_gateway.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Edge rate limits. {@code clientIp} runs before authentication and sheds floods
 * (including unauthenticated ones) per source address; {@code user} runs after
 * authentication and limits each caller by identity, whatever address it uses.
 */
@ConfigurationProperties(prefix = "gateway.rate-limit")
public record RateLimitProperties(Layer clientIp, Layer user, int maxKeys, Duration idleTtl) {

    public record Layer(int limitForPeriod, Duration refreshPeriod) { }
}
