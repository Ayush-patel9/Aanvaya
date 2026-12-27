package dev.releaselens.access;

import java.sql.SQLTimeoutException;
import java.util.concurrent.TimeoutException;
import dev.releaselens.resilience.CircuitOpenException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiErrors {
    public ApiErrors() {
    }
    @ExceptionHandler(InvalidIngestionToken.class)
    ResponseEntity<ProblemDetail> invalidIngestionToken() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "Invalid project ingestion token"));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    ProblemDetail databaseUnavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Database temporarily unavailable");
    }

    @ExceptionHandler(CircuitOpenException.class)
    ProblemDetail circuitOpen(CircuitOpenException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, exception.getMessage());
    }

    @ExceptionHandler({QueryTimeoutException.class, SQLTimeoutException.class, TimeoutException.class})
    ProblemDetail requestTimeout() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.GATEWAY_TIMEOUT, "Request timed out");
    }
}
