package com.ledgercore.freeze;

/**
 * Thrown for malformed, unsupported, or permanently invalid decision messages
 * that must be routed directly to the dead-letter topic without retries.
 */
public class NonRetryableDecisionException extends RuntimeException {
    public NonRetryableDecisionException(String message) {
        super(message);
    }

    public NonRetryableDecisionException(String message, Throwable cause) {
        super(message, cause);
    }
}
