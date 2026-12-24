package com.dtp.marketdataservice.exception;

import com.dtp.marketdataservice.controller.InstrumentController;
import org.hibernate.TransactionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.sql.SQLException;

@RestControllerAdvice(assignableTypes = InstrumentController.class)
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HandlerMethodValidationException.class})
    ProblemDetail invalid() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid instrument request.");
    }

    @ExceptionHandler(InstrumentNotFoundException.class)
    ProblemDetail missing() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Instrument not found.");
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class,
            QueryTimeoutException.class})
    ProblemDetail unavailable(Exception ex) {
        log.warn("Market data unavailable ({})", ex.getClass().getName());
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Market data temporarily unavailable.");
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception ex) {
        // Hibernate can wrap a lost pooled connection in JpaSystemException.
        // SQLSTATE class 08 identifies connection failures, unlike syntax and mapping errors.
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().startsWith("08")) {
                return unavailable(ex);
            }
            // A rollback on Hikari's closed connection can replace the original 08xxx failure.
            if (cause instanceof TransactionException && cause.getCause() instanceof SQLException rollback
                    && "Connection is closed".equals(rollback.getMessage())) {
                return unavailable(ex);
            }
        }
        log.error("Instrument request failed ({})", ex.getClass().getName());
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Instrument request failed.");
    }
}
