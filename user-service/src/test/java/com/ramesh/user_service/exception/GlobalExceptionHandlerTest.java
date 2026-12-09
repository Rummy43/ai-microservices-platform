package com.ramesh.user_service.exception;

import com.ramesh.user_service.dto.response.ErrorResponse;
import com.ramesh.user_service.metrics.UserMetricsService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;

import java.sql.SQLIntegrityConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrent sign-ups with the same email: the losing INSERT fails on the unique
 * constraint at commit. The API must answer 409, the same as the sequential path.
 * (The live race itself was exercised on the local stack: 8 parallel POSTs → 1×201, 7×409.)
 */
class GlobalExceptionHandlerTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(new UserMetricsService(registry));

    @Test
    void uniqueEmailViolationIsAConflict() {
        var ex = new DataIntegrityViolationException("could not execute statement",
                new SQLIntegrityConstraintViolationException("Duplicate entry 'a@b.test' for key 'users.email'"));

        ResponseEntity<ErrorResponse> response = handler.handleDataIntegrity(ex);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().message()).isEqualTo("Email already registered");
        assertThat(registry.get("users_creation_failed_total").tag("reason", "duplicate_email").counter().count()).isEqualTo(1.0);
    }

    @Test
    void otherIntegrityViolationsStayServerErrors() {
        var ex = new DataIntegrityViolationException("could not execute statement",
                new SQLIntegrityConstraintViolationException("Column 'first_name' cannot be null"));

        assertThat(handler.handleDataIntegrity(ex).getStatusCode().value()).isEqualTo(500);
    }
}
