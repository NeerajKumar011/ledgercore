package com.ledgercore.api.dto;

public record OutboxStatusResponse(
        long unpublished,
        long quarantined,
        Long oldestUnpublishedAgeSeconds
) {}
