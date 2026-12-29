package com.dtp.portfolioservice.controller;

import com.dtp.portfolioservice.client.PortfolioClient.Scope;
import com.dtp.portfolioservice.repository.PortfolioSnapshot;
import com.dtp.portfolioservice.service.PortfolioValuation;
import com.dtp.portfolioservice.service.PortfolioValuation.Position;
import com.dtp.portfolioservice.service.PortfolioValuation.Summary;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequestMapping("/api/v1/portfolio")
public class PortfolioController {
    public record Page(int page, int size, boolean hasNext, List<Position> content) {}

    private static final int SUMMARY_LIMIT = 1000;
    private final PortfolioSnapshot snapshot;
    private final PortfolioValuation valuation;
    private final MeterRegistry meters;

    public PortfolioController(PortfolioSnapshot snapshot, PortfolioValuation valuation, MeterRegistry meters) {
        this.snapshot = snapshot;
        this.valuation = valuation;
        this.meters = meters;
    }

    @GetMapping({"/me", "/accounts/{accountId}"})
    public Page list(@AuthenticationPrincipal Scope scope, @Positive @PathVariable(required = false) Long accountId,
                     @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
                     @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        meters.counter("portfolio.read", "route", "list").increment();
        var rows = snapshot.read(scope, accountId, null, size + 1, (long) page * size);
        return new Page(page, size, rows.size() > size, valuation.value(rows.stream().limit(size).toList()));
    }

    @GetMapping({"/me/summary", "/accounts/{accountId}/summary"})
    public Summary summary(@AuthenticationPrincipal Scope scope,
                           @Positive @PathVariable(required = false) Long accountId) {
        meters.counter("portfolio.read", "route", "summary").increment();
        var rows = snapshot.read(scope, accountId, null, SUMMARY_LIMIT + 1, 0);
        if (rows.size() > SUMMARY_LIMIT) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT);
        }
        return PortfolioValuation.summarize(accountId, valuation.value(rows));
    }

    @GetMapping("/accounts/{accountId}/holdings/{instrumentId}")
    public Position holding(@AuthenticationPrincipal Scope scope, @Positive @PathVariable long accountId,
                            @Positive @PathVariable long instrumentId) {
        meters.counter("portfolio.read", "route", "holding").increment();
        var rows = snapshot.read(scope, accountId, instrumentId, 1, 0);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return valuation.value(rows).getFirst();
    }

    @ExceptionHandler({HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
    ProblemDetail invalid() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid portfolio request.");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail denied(ResponseStatusException failure) {
        return ProblemDetail.forStatus(failure.getStatusCode());
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail unavailable() {
        meters.counter("portfolio.read.failure").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Portfolio temporarily unavailable.");
    }
}
