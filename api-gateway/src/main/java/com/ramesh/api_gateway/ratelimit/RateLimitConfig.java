package com.ramesh.api_gateway.ratelimit;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfig {

    @Bean
    @Qualifier("clientIpRateLimiter")
    KeyedRateLimiter clientIpRateLimiter(RateLimitProperties props, MeterRegistry registry) {
        return track(new KeyedRateLimiter("client_ip", props.clientIp().limitForPeriod(),
                props.clientIp().refreshPeriod(), props.maxKeys(), props.idleTtl(), Clock.systemUTC()), registry);
    }

    @Bean
    @Qualifier("userRateLimiter")
    KeyedRateLimiter userRateLimiter(RateLimitProperties props, MeterRegistry registry) {
        return track(new KeyedRateLimiter("user", props.user().limitForPeriod(),
                props.user().refreshPeriod(), props.maxKeys(), props.idleTtl(), Clock.systemUTC()), registry);
    }

    private KeyedRateLimiter track(KeyedRateLimiter limiter, MeterRegistry registry) {
        Gauge.builder("gateway_ratelimit_tracked_keys", limiter, KeyedRateLimiter::trackedKeys)
                .description("Clients currently holding a rate-limit bucket")
                .tag("layer", limiter.layer())
                .register(registry);
        return limiter;
    }
}
