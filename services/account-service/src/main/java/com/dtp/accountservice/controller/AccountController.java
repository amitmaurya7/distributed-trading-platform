package com.dtp.accountservice.controller;

import com.dtp.accountservice.dto.request.AccountCreationRequest;
import com.dtp.accountservice.dto.response.AccountResponse;
import com.dtp.accountservice.service.AccountService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountService accounts;

    public AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AccountResponse create(@AuthenticationPrincipal Long ownerId,
                                  @Valid @RequestBody AccountCreationRequest request) {
        return accounts.createCashAccount(ownerId);
    }

    @GetMapping("/me")
    public List<AccountResponse> list(@AuthenticationPrincipal Long ownerId) {
        return accounts.list(ownerId);
    }

    @GetMapping("/{id}")
    public AccountResponse get(@AuthenticationPrincipal Long ownerId, @PathVariable long id) {
        return accounts.get(ownerId, id);
    }
}
