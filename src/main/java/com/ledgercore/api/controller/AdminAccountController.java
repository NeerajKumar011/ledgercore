package com.ledgercore.api.controller;

import com.ledgercore.account.Account;
import com.ledgercore.account.AccountService;
import com.ledgercore.api.dto.AccountResponse;
import com.ledgercore.security.AuthenticatedUser;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Admin controller for account lifecycle operations (unfreeze).
 */
@RestController
@RequestMapping(path = "/api/v1/admin/accounts", produces = MediaType.APPLICATION_JSON_VALUE)
public class AdminAccountController {

    private final AccountService accountService;

    public AdminAccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping("/{id}/unfreeze")
    public ResponseEntity<AccountResponse> unfreezeAccount(@PathVariable UUID id, Authentication authentication) {
        AuthenticatedUser caller = AuthenticatedUser.from(authentication);
        Account account = accountService.unfreezeAccount(id, caller);
        AccountResponse response = new AccountResponse(
                account.getId(),
                account.getAccountNumber(),
                account.getOwnerRef(),
                account.getCurrency(),
                account.getStatus(),
                account.getBalanceMinor(),
                account.getCreatedAt(),
                account.getUpdatedAt()
        );
        return ResponseEntity.ok(response);
    }
}
