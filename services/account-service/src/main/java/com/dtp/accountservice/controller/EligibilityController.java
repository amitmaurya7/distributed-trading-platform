package com.dtp.accountservice.controller;

import com.dtp.accountservice.enums.AccountStatus;
import com.dtp.accountservice.enums.AccountType;
import com.dtp.accountservice.repository.AccountRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EligibilityController {
    public record Lookup(@Positive long ownerId, @Positive long accountId) {}
    public record Decision(long ownerId, long accountId, String eligibility) {}

    private final AccountRepository accounts;

    public EligibilityController(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @PostMapping("/internal/v1/account-eligibility")
    public Decision check(@Valid @RequestBody Lookup lookup) {
        String result = accounts.findByIdAndUserId(lookup.accountId(), lookup.ownerId())
                .map(account -> account.getStatus() == AccountStatus.ACTIVE && account.getAccountType() == AccountType.CASH
                        ? "ELIGIBLE" : "REJECTED")
                .orElse("NOT_FOUND");
        return new Decision(lookup.ownerId(), lookup.accountId(), result);
    }
}
