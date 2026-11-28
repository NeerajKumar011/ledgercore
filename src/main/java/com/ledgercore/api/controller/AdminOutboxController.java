package com.ledgercore.api.controller;

import com.ledgercore.api.dto.OutboxStatusResponse;
import com.ledgercore.outbox.OutboxEventRepository;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Administrative controller for monitoring outbox status and health.
 * Access is restricted to authenticated users with the ADMIN role.
 */
@RestController
@RequestMapping(path = "/api/v1/admin/outbox", produces = MediaType.APPLICATION_JSON_VALUE)
public class AdminOutboxController {

    private final OutboxEventRepository outboxEventRepository;
    private final Clock clock;

    public AdminOutboxController(OutboxEventRepository outboxEventRepository, Clock clock) {
        this.outboxEventRepository = Objects.requireNonNull(outboxEventRepository, "outboxEventRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @GetMapping("/status")
    public ResponseEntity<OutboxStatusResponse> getStatus() {
        long unpublished = outboxEventRepository.countUnpublished();
        long quarantined = outboxEventRepository.countQuarantined();
        Instant oldest = outboxEventRepository.findOldestUnpublishedCreatedAt();
        Long oldestAgeSeconds = null;
        if (oldest != null) {
            oldestAgeSeconds = Math.max(0, Duration.between(oldest, clock.instant()).toSeconds());
        }
        return ResponseEntity.ok(new OutboxStatusResponse(unpublished, quarantined, oldestAgeSeconds));
    }
}
