package com.dtp.portfolioservice.controller;

import com.dtp.portfolioservice.client.AccountEligibility;
import com.dtp.portfolioservice.service.ShareReservations;
import com.dtp.portfolioservice.service.ShareReservations.*;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.UUID;

@RestController
public class ShareController {
    private static final Logger log = LoggerFactory.getLogger(ShareController.class);
    private final ShareReservations inventory;
    private final AccountEligibility accounts;

    public ShareController(ShareReservations inventory, AccountEligibility accounts) {
        this.inventory = inventory;
        this.accounts = accounts;
    }

    @PostMapping("/internal/v1/share-reservations/{reference}/{action}")
    public Receipt apply(@PathVariable UUID reference, @PathVariable Action action, @Valid @RequestBody Command command) {
        if (action != Action.RESERVE) {
            return inventory.apply(reference, action, command, null);
        }
        Receipt existing = inventory.apply(reference, Action.CHECK, command, null);
        if (existing.state() != State.UNKNOWN) {
            return existing;
        }
        // The check transaction has ended. apply rechecks under lock after the network call.
        Eligibility eligibility = accounts.verify(command.ownerId(), command.accountId());
        return inventory.apply(reference, action, command, eligibility);
    }

    @PostMapping("/internal/v1/share-reservations/{reference}/CANCEL")
    public ReleaseProof cancel(@PathVariable UUID reference, @Valid @RequestBody Cancellation cancellation) {
        return inventory.cancel(reference, cancellation);
    }

    @ExceptionHandler({ReferenceConflict.class, DuplicateKeyException.class})
    ProblemDetail conflict() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Reservation reference mismatch.");
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class})
    ProblemDetail invalid() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid share reservation.");
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail unavailable(Exception ex) {
        log.warn("Share reservation unconfirmed ({})", ex.getClass().getName());
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Share reservation unconfirmed.");
    }
}
