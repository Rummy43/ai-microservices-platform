package com.ramesh.api_gateway.ratelimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Per-user limit, keyed by the validated token's subject. Runs after Spring Security
 * (the request is already authenticated and authorized), before identity headers are
 * propagated. A user's bucket follows the user across addresses, and a user who
 * exhausts it does not affect anyone else.
 */
@Slf4j
@Component
@Order(1) // after Spring Security (-100), before IdentityPropagationFilter (2)
public class UserRateLimitFilter extends OncePerRequestFilter {

    private final KeyedRateLimiter limiter;
    private final RateLimitResponder responder;

    public UserRateLimitFilter(@Qualifier("userRateLimiter") KeyedRateLimiter limiter,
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
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwt)) {
            chain.doFilter(request, response); // unauthenticated paths are covered by the client-IP layer
            return;
        }
        String subject = jwt.getToken().getSubject() != null ? jwt.getToken().getSubject() : jwt.getName();
        KeyedRateLimiter.Decision decision = limiter.tryAcquire(subject);
        if (decision == KeyedRateLimiter.Decision.ALLOWED) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("Request rate limited | layer: user | reason: {} | path: {} | user: {}",
                decision, request.getRequestURI(), jwt.getName());
        responder.reject(response, limiter.layer(), decision);
    }
}
