package com.dtp.accountservice.controller;

import com.dtp.accountservice.dto.request.WalletAmountRequest;
import com.dtp.accountservice.dto.response.WalletTransactionResponse;
import com.dtp.accountservice.enums.TransactionType;
import com.dtp.accountservice.service.WalletService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/accounts/{accountId}")
public class WalletController {
    private static final String KEY = "[A-Za-z0-9._:-]{1,100}";
    private final WalletService wallet;

    public WalletController(WalletService wallet) {
        this.wallet = wallet;
    }

    @PostMapping("/deposit")
    public ResponseEntity<WalletTransactionResponse> deposit(
            @AuthenticationPrincipal Long ownerId, @PathVariable long accountId,
            @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
            @Valid @RequestBody WalletAmountRequest request) {
        return response(wallet.apply(ownerId, accountId, TransactionType.DEPOSIT, key, request.amount()));
    }

    @PostMapping("/withdraw")
    public ResponseEntity<WalletTransactionResponse> withdraw(
            @AuthenticationPrincipal Long ownerId, @PathVariable long accountId,
            @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
            @Valid @RequestBody WalletAmountRequest request) {
        return response(wallet.apply(ownerId, accountId, TransactionType.WITHDRAWAL, key, request.amount()));
    }

    @GetMapping("/transactions")
    public List<WalletTransactionResponse> history(
            @AuthenticationPrincipal Long ownerId, @PathVariable long accountId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return wallet.history(ownerId, accountId, page, size);
    }

    private ResponseEntity<WalletTransactionResponse> response(WalletService.Outcome outcome) {
        return ResponseEntity.status(outcome.replay() ? 200 : 201).body(outcome.transaction());
    }
}
