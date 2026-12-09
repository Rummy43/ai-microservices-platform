package com.ramesh.api_gateway.ratelimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Per-client-address limit on {@code /api/**}, before Spring Security, so a flood is
 * shed without spending JWT validation on it. Each address has its own bucket: an
 * unauthenticated flood from one address no longer locks out everyone else.
 *
 * <p>The address is {@code request.getRemoteAddr()}. Behind a load balancer this is
 * the client only if forwarded headers are honoured from trusted proxies
 * ({@code server.forward-headers-strategy}).
 */
@Slf4j
@Component
@Order(-200) // before Spring Security's filter chain (order -100)
public class ClientIpRateLimitFilter extends OncePerRequestFilter {

    private final KeyedRateLimiter limiter;
    private final RateLimitResponder responder;

    public ClientIpRateLimitFilter(@Qualifier("clientIpRateLimiter") KeyedRateLimiter limiter,
                                   RateLimitResponder responder) {
        this.limiter = limiter;
        this.responder = responder;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        KeyedRateLimiter.Decision decision = limiter.tryAcquire(request.getRemoteAddr());
        if (decision == KeyedRateLimiter.Decision.ALLOWED) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("Request rate limited | layer: client_ip | reason: {} | path: {} | remote: {}",
                decision, request.getRequestURI(), request.getRemoteAddr());
        responder.reject(response, limiter.layer(), decision);
    }
}
