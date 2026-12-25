package com.ledgercore.account;

/**
 * Thrown when attempting to unfreeze an account that is not currently FROZEN (HTTP 409).
 */
public class AccountNotFrozenException extends RuntimeException {
    public AccountNotFrozenException(String message) {
        super(message);
    }
}
