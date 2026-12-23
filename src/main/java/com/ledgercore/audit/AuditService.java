package com.ledgercore.audit;

import com.ledgercore.api.filter.RequestIdFilter;
import jakarta.persistence.EntityManager;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Service managing the append-only, hash-chained tamper-evident audit log.
 * Serializes writes using PostgreSQL transaction-level advisory locks to ensure strictly contiguous seq order.
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    public static final long AUDIT_ADVISORY_LOCK_ID = 8492049102941029384L;
    public static final String DUMMY_AUDIT_HMAC_KEY = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final int VERIFY_BATCH_SIZE = 1000;

    private final AuditRepository auditRepository;
    private final EntityManager entityManager;
    private final Clock clock;
    private final TransactionTemplate requiresNewTxTemplate;
    private final String auditHmacKey;

    @org.springframework.beans.factory.annotation.Autowired
    public AuditService(AuditRepository auditRepository,
                        EntityManager entityManager,
                        Clock clock,
                        PlatformTransactionManager transactionManager,
                        @org.springframework.beans.factory.annotation.Value("${ledgercore.audit.hmac-key:${AUDIT_HMAC_KEY:}}") String auditHmacKey,
                        org.springframework.core.env.Environment environment) {
        this(auditRepository, entityManager, clock, transactionManager, auditHmacKey,
                environment != null && environment.acceptsProfiles(org.springframework.core.env.Profiles.of("test")));
    }

    public AuditService(AuditRepository auditRepository,
                        EntityManager entityManager,
                        Clock clock,
                        PlatformTransactionManager transactionManager,
                        String auditHmacKey,
                        boolean isTestProfile) {
        this.auditRepository = Objects.requireNonNull(auditRepository, "auditRepository must not be null");
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.requiresNewTxTemplate = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.requiresNewTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        if (auditHmacKey == null || auditHmacKey.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("AUDIT_HMAC_KEY configuration is missing or shorter than 32 bytes (must be at least 32 bytes)");
        }
        String trimmedKey = auditHmacKey.trim();
        if (!isTestProfile && DUMMY_AUDIT_HMAC_KEY.equals(trimmedKey)) {
            throw new IllegalStateException("AUDIT_HMAC_KEY must not use the dummy example value outside the test profile");
        }
        this.auditHmacKey = trimmedKey;
    }

    public AuditService(AuditRepository auditRepository,
                        EntityManager entityManager,
                        Clock clock) {
        this(auditRepository, entityManager, clock, new TransactionTemplate().getTransactionManager(), DUMMY_AUDIT_HMAC_KEY, true);
    }

    public String pseudonymizeEmail(String email) {
        return AuditCanonicalizer.computeHmacPseudonym(email, auditHmacKey);
    }

    /**
     * Records an administrative or mutation event within the caller's active database transaction.
     * Fails CLOSED: any failure to record the audit event causes the enclosing business transaction to roll back.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public AuditEvent recordAdmin(
            String action,
            String outcome,
            UUID actorUserId,
            String actorRole,
            String targetType,
            String targetId,
            String detailsJson) {
        return recordInternal(action, outcome, actorUserId, actorRole, targetType, targetId, detailsJson);
    }

    /**
     * Records an authentication event in an independent transaction (REQUIRES_NEW).
     * Fails OPEN: failures are logged at ERROR without leaking secrets, but do not block authentication flows.
     */
    public AuditEvent recordAuth(
            String action,
            String outcome,
            UUID actorUserId,
            String actorRole,
            String targetType,
            String targetId,
            String detailsJson) {
        try {
            return requiresNewTxTemplate.execute(status ->
                    recordInternal(action, outcome, actorUserId, actorRole, targetType, targetId, detailsJson)
            );
        } catch (Exception e) {
            log.error("Failed to record auth audit event for action {} on target {}: {}", action, targetId, e.getMessage());
            return null;
        }
    }

    private AuditEvent recordInternal(
            String action,
            String outcome,
            UUID actorUserId,
            String actorRole,
            String targetType,
            String targetId,
            String detailsJson) {

        // 1. Acquire transaction-level advisory lock to serialize seq assignment and prev_hash binding
        entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(?1)")
                .setParameter(1, AUDIT_ADVISORY_LOCK_ID)
                .getSingleResult();

        // 2. Read current chain head
        Optional<AuditEvent> topOpt = auditRepository.findTopByOrderBySeqDesc();
        long nextSeq = topOpt.map(t -> t.getSeq() + 1).orElse(1L);
        String prevHash = topOpt.map(AuditEvent::getRowHash).orElse(AuditCanonicalizer.GENESIS_PREV_HASH);

        // 3. Current timestamp truncated to microseconds
        Instant occurredAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UUID eventId = UUID.randomUUID();

        // 4. Capture request context if running in HTTP request thread
        String clientIp = null;
        String requestId = null;
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes != null) {
            HttpServletRequest request = attributes.getRequest();
            clientIp = request.getRemoteAddr();
            requestId = (String) request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
        }

        // 5. Compute SHA-256 row hash over canonical v2 representation
        String canonicalDetails = AuditCanonicalizer.canonicalizeJson(detailsJson);
        String rowHash = AuditCanonicalizer.computeRowHashV2(
                nextSeq, eventId, occurredAt, actorUserId, actorRole, action, outcome,
                targetType, targetId, requestId, clientIp, canonicalDetails, prevHash
        );

        AuditEvent event = new AuditEvent(
                nextSeq, eventId, occurredAt, actorUserId, actorRole, action, outcome,
                targetType, targetId, requestId, clientIp,
                canonicalDetails.isEmpty() ? null : canonicalDetails,
                prevHash, rowHash,
                (short) 2
        );

        return auditRepository.saveAndFlush(event);
    }

    /**
     * Verifies the entire audit chain in streaming batches under REPEATABLE_READ isolation.
     * Computes expected hashes and checks prev_hash links row by row.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AuditVerificationResponse verifyChain() {
        long lastSeq = 0L;
        long eventsChecked = 0L;
        String expectedPrevHash = AuditCanonicalizer.GENESIS_PREV_HASH;
        Long lastValidSeq = null;
        String lastValidHash = null;

        while (true) {
            List<AuditEvent> batch = auditRepository.findNextBatch(lastSeq, VERIFY_BATCH_SIZE);
            if (batch.isEmpty()) {
                break;
            }

            for (AuditEvent event : batch) {
                // Check prev_hash link
                if (!expectedPrevHash.equals(event.getPrevHash())) {
                    log.error("VERIFY PREV_HASH MISMATCH at seq {}: expected '{}', actual in row '{}'",
                            event.getSeq(), expectedPrevHash, event.getPrevHash());
                    return new AuditVerificationResponse(false, eventsChecked, event.getSeq(), lastValidSeq, lastValidHash);
                }

                // Recompute row_hash over canonical representation based on row hash_version
                short version = event.getHashVersion();
                String expectedRowHash;
                if (version == 2) {
                    expectedRowHash = AuditCanonicalizer.computeRowHashV2(
                            event.getSeq(),
                            event.getId(),
                            event.getOccurredAt(),
                            event.getActorUserId(),
                            event.getActorRole(),
                            event.getAction(),
                            event.getOutcome(),
                            event.getTargetType(),
                            event.getTargetId(),
                            event.getRequestId(),
                            event.getClientIp(),
                            event.getDetails(),
                            event.getPrevHash()
                    );
                } else {
                    expectedRowHash = AuditCanonicalizer.computeRowHash(
                            event.getSeq(),
                            event.getId(),
                            event.getOccurredAt(),
                            event.getActorUserId(),
                            event.getActorRole(),
                            event.getAction(),
                            event.getOutcome(),
                            event.getTargetType(),
                            event.getTargetId(),
                            event.getRequestId(),
                            event.getClientIp(),
                            event.getDetails(),
                            event.getPrevHash()
                    );
                }

                if (!expectedRowHash.equals(event.getRowHash())) {
                    log.error("VERIFY ROW_HASH MISMATCH at seq {}: expected '{}', actual in row '{}'",
                            event.getSeq(), expectedRowHash, event.getRowHash());
                    return new AuditVerificationResponse(false, eventsChecked, event.getSeq(), lastValidSeq, lastValidHash);
                }

                expectedPrevHash = event.getRowHash();
                lastValidSeq = event.getSeq();
                lastValidHash = event.getRowHash();
                lastSeq = event.getSeq();
                eventsChecked++;
            }
            // Clear Hibernate persistence context after each batch to prevent unbounded heap memory growth
            checkAndClearSession();
        }

        return new AuditVerificationResponse(true, eventsChecked, null, lastValidSeq, lastValidHash);
    }

    private volatile int peakSessionEntityCount = 0;

    public int getPeakSessionEntityCount() {
        return peakSessionEntityCount;
    }

    private void checkAndClearSession() {
        try {
            org.hibernate.Session session = entityManager.unwrap(org.hibernate.Session.class);
            if (session instanceof org.hibernate.engine.spi.SharedSessionContractImplementor impl) {
                int managed = impl.getPersistenceContext().getNumberOfManagedEntities();
                if (managed > peakSessionEntityCount) {
                    peakSessionEntityCount = managed;
                }
            }
        } catch (Exception ignored) {
        }
        entityManager.clear();
    }

    /**
     * Returns the current head of the audit chain.
     */
    @Transactional(readOnly = true)
    public AuditHeadResponse getHead() {
        return auditRepository.findTopByOrderBySeqDesc()
                .map(e -> new AuditHeadResponse(e.getSeq(), e.getRowHash(), e.getOccurredAt()))
                .orElse(new AuditHeadResponse(null, null, null));
    }

    /**
     * Queries audit events with optional filtering, newest first.
     */
    @Transactional(readOnly = true)
    public Slice<AuditEventResponse> findEvents(
            String action,
            UUID actorUserId,
            Instant from,
            Instant to,
            Pageable pageable) {
        return auditRepository.findFiltered(action, actorUserId, from, to, pageable)
                .map(AuditEventResponse::fromEntity);
    }
}
