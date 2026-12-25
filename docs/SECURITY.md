# LedgerCore Security Architecture & Threat Model

This document outlines the security architecture, threat model, and protective controls implemented in LedgerCore Phase 4, Step B (Refresh Tokens, Revocation & Security Hardening).

---

## 1. Authentication & Authorization Architecture

### 1.1 Stateless JWT Authentication & Instant Revocation
- **Mechanism**: OAuth2 Resource Server with JSON Web Tokens (JWT) using asymmetric RSA-SHA256 (`RS256`).
- **Signing & Verification Keys**: Loaded from PEM files configured via `JWT_PRIVATE_KEY_PATH` (PKCS#8) and `JWT_PUBLIC_KEY_PATH` (X.509). The application enforces a strict **fail-fast startup check requiring RSA keys of at least 2048 bits** (missing, unreadable, or < 2048-bit keys abort startup without printing key material). Local dev keys can be generated with `java scripts/GenerateJwtKeys.java`.
- **JWKS Discovery**: `GET /.well-known/jwks.json` is publicly accessible and publishes ONLY the RSA public key (`kty`, `e`, `use`, `kid`, `alg`, `n`), never private key parameters. Tokens carry the matching JWK `kid` header.
- **Claims**:
  - `iss`: Hardcoded to `ledgercore` with strict validation.
  - `aud`: Contains `["ledgercore", "sentinelpay"]`. LedgerCore's decoder validates `aud` contains `ledgercore` and accepts only `RS256`.
  - `sub`: User ID (`UUID`).
  - `iat`: Issue timestamp (UTC).
  - `exp`: Expiration timestamp (at most 15 minutes / 900 seconds, configurable via `ledgercore.jwt.expiration`).
  - `jti`: Unique token identifier (`UUID`) preventing replay confusion.
  - `role`: Role of the user (`CUSTOMER`, `ANALYST`, or `ADMIN`).
  - `ver`: Monotonically increasing session generation counter (`token_version`).
- **Instant Revocation via `UserSecurityStateJwtAuthenticationConverter`**:
  - Within LedgerCore, every authenticated request performs a fast, index-assisted database check: `(enabled, role, token_version)`.
  - If the user has been disabled by an admin, or if `token_version` in the database exceeds the token claim (via `POST /auth/logout-all`, admin disable, or admin role change), the request is instantly rejected with `401 Unauthorized`.
  - The user's database role directly overrides the token claim, guaranteeing immediate effect if roles change.
  - **Cross-Service Limitation (SentinelPay)**: SentinelPay validates LedgerCore JWTs locally using `/.well-known/jwks.json` without querying LedgerCore's database on every request. Therefore, **SentinelPay cannot see token revocation (logout-all, user disable, or role change) until the short-lived access token expires (at most 15 minutes)**.
- **Transport**: Authorization must be transmitted exclusively via the HTTP standard `Authorization: Bearer <token>` header. Tokens in cookies or query parameters are explicitly ignored and rejected.
- **Cache-Control**: All authentication endpoints (`/auth/register`, `/auth/login`, `/auth/refresh`) emit `Cache-Control: no-store` to prevent intermediary caching of tokens.

---

### 1.2 Refresh Tokens, Rotation & Family Theft Detection

- **Token Format**: Opaque 32 cryptographically random bytes generated via `SecureRandom` and encoded as URL-safe base64 string.
- **Zero-Storage of Raw Tokens**: Only the 64-character lowercase hexadecimal SHA-256 hash is stored in the `refresh_tokens` database table. The raw token is returned to the client once upon login or refresh.
- **TTL**: 7 days (configurable via `ledgercore.security.refresh-token-ttl`).
- **Rotation & Family Concept**:
  - Each login creates a new `family_id` (UUID).
  - Calling `POST /api/v1/auth/refresh` atomically marks the current token as used (`used_at = now()`) using a single-row Compare-And-Swap (CAS) query (`WHERE used_at IS NULL AND revoked_at IS NULL AND expires_at > now()`).
  - If CAS succeeds, a new refresh token is issued under the same `family_id`, and `replaced_by` points to the new token ID.
- **Theft Detection & Auto-Revocation**:
  - If a refresh token is presented that exists in the database but has already been used (`used_at IS NOT NULL`) or revoked (`revoked_at IS NOT NULL`), this indicates a replay or token theft (either by an attacker or a desynchronized client).
  - The server immediately and permanently revokes ALL tokens sharing that `family_id` (`UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = :familyId`).
  - All subsequent attempts using any token in that family are rejected with `401 Unauthorized`.
- **Single Session Logout**: `POST /api/v1/auth/logout` revokes the token's entire family, invalidating future refreshes without terminating sessions on other devices.
- **All Sessions Logout**: `POST /api/v1/auth/logout-all` revokes all refresh tokens belonging to the user and increments `token_version`, immediately invalidating all active access tokens.

#### Lost Response vs. Theft Detection Trade-off
When a client submits a refresh request, the server executes CAS (mark used), new token creation, and `setReplacedBy` in one atomic transaction. If the network drops the HTTP response before reaching the client, the client only holds the old token. When the client retries `POST /api/v1/auth/refresh` with that old token, the server sees `used_at IS NOT NULL` and interprets this as a token reuse/theft event, immediately revoking the entire token family. We deliberately accept this trade-off: in the presence of an ambiguous event between an in-flight retry from a dropped connection and a concurrent replay by an adversary who stole the old token, our design strictly prioritizes zero-tolerance theft protection over seamless retry recovery. Failing closed forces the user to re-authenticate with primary credentials rather than allowing an adversary to maintain persistence.

#### Refresh Token State Lifecycle

```mermaid
stateDiagram-v2
    [*] --> Active: Login (POST /auth/login)
    Active --> Rotated: Successful Refresh (POST /auth/refresh)
    Rotated --> TheftDetected: Reuse of Old Token Attempted
    Active --> Revoked: Single Logout (POST /auth/logout)
    Active --> Expired: TTL Passed (7 Days)
    Active --> RevokedAll: Logout All (POST /auth/logout-all) / Admin Disable
    TheftDetected --> RevokedFamily: Whole Family Revoked
    Revoked --> [*]
    Expired --> [*]
    RevokedFamily --> [*]
    RevokedAll --> [*]
```

---

### 1.3 Progressive Account Lockout & Timing Parity

- **Progression**:
  - 1 to 4 failed login attempts: `401 Unauthorized` with generic message ("Invalid email or password").
  - 5 consecutive failed attempts: Account locked for 1 minute.
  - Subsequent failures: Lockout duration doubles per failure (2 min, 4 min, 8 min, etc.), capped at 60 minutes (`LEAST(INTERVAL '60 minutes', INTERVAL '1 minute' * POWER(2, LEAST(failed_login_count + 1 - 5, 6)))`).
  - Successful login: Atomically resets `failed_login_count` to 0 and clears `locked_until`.
- **Timing Parity on Locked Accounts**:
  - When an account is locked, `login()` immediately executes a dummy BCrypt comparison (`matches(password, dummyHash)`) before throwing `BadCredentialsException`.
  - The client receives an identical `401 Unauthorized` response with the same latency as an invalid password or unknown user. Lock state is never leaked to the client.
- **Lockout vs DoS Trade-Off**:
  - *Risk*: An attacker who knows a target user's email could intentionally trigger 5 bad logins to lock the legitimate user out (Account Lockout DoS).
  - *Defense-in-Depth*: LedgerCore mitigates this by placing a strict in-memory IP rate limiter (10 requests/min on `/auth/login`) in front of BCrypt. An attacker cannot rapidly brute-force or lock accounts without triggering IP rate limiting. In addition, the initial lockout is limited to 1 minute, preventing long-term denial of service while effectively paralyzing automated dictionary and credential stuffing attacks.

---

### 1.4 Early Rate Limiting & Filter Pipeline

The filter chain executes defensive filters in strict priority order before any authentication, BCrypt, or JPA resource allocation:

1. **`RequestIdFilter` (`HIGHEST_PRECEDENCE`)**: Establishes MDC correlation and tracks latency.
2. **`SecurityHeadersFilter` (`HIGHEST_PRECEDENCE + 1`)**: Injects defensive HTTP response headers:
   - `X-Content-Type-Options: nosniff`
   - `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`
   - `Referrer-Policy: no-referrer`
   - `X-Frame-Options: DENY`
   - `Cache-Control: no-store` on all `/api/**` endpoints.
3. **`RequestSizeLimitFilter` (`HIGHEST_PRECEDENCE + 2`)**:
   - Inspects `Content-Length` and enforces a streaming byte limit of 16 KB (16,384 bytes).
   - Oversized payloads are aborted early with `413 Payload Too Large` RFC 9457 ProblemDetail, preventing memory exhaustion and ReDoS attacks.
4. **`RateLimitingFilter` (`HIGHEST_PRECEDENCE + 3`)**:
   - Tracks requests per remote IP address (`request.getRemoteAddr()`).
   - Limits: 10/min for `/auth/login`, 5/min for `/auth/register`, 20/min for `/auth/refresh`.
   - Bounded memory (`MAX_TRACKED_ENTRIES = 10_000`) with automatic expiration cleanup.
   - **Path Percent-Decoding**: Normalization uses `decodePathPercent(raw)` which safely decodes `%XX` hexadecimal sequences while preserving `+` characters (not converting them to spaces), maintaining strict RFC 3986 path semantics.
   - **Batch Eviction**: When tracked entries reach capacity, `evictOldest()` selects and removes the oldest 10% of entries in a single pass, avoiding repeated high-frequency single-entry eviction thrashing under high concurrency.

---

## 1.5 Audit Log Cryptographic Hardening (V2 Canonicalization & HMAC Pseudonymization)

- **V2 Length-Prefixed Canonicalization**: To prevent delimiter collision attacks where field values containing delimiter pipes (`|`) could forge canonical strings across field boundaries, LedgerCore implements V2 canonicalization:
  - Formatted as `v2` followed by `<byte-length>:<value>` for each of the 13 canonical fields.
  - Length is computed as UTF-8 byte count, guaranteeing unambiguous parsing regardless of content or delimiters.
- **HMAC Email Pseudonymization**:
  - Rather than storing raw customer email addresses in audit records, authentication events pseudonymize emails using HMAC-SHA256:
    $$\text{pseudonym} = \text{hex}(\text{HMAC-SHA256}(\text{normalizedEmail}, \text{AUDIT\_HMAC\_KEY}))[0\dots 15]$$
  - Formatted strictly with `Locale.ROOT` to prevent Turkish `i` or regional casing variations.
  - Sourced from `AUDIT_HMAC_KEY`.
- **`AUDIT_HMAC_KEY` Startup Fail-Fast**:
  - The application strictly validates at startup that `AUDIT_HMAC_KEY` is set and contains at least 32 bytes (256 bits) of entropy.
  - If missing or weak, `AuditService` throws `IllegalStateException("AUDIT_HMAC_KEY is required and must be at least 32 bytes")` without logging or printing any key value.

---

## 1.6 Inbound Kafka Decision Security (`sentinelpay.decisions.v1`)

- **Local Unauthenticated Kafka Risk**: The local development Kafka broker (`docker-compose.yml`) runs `PLAINTEXT` without SASL/mTLS authentication or topic ACLs. **Anyone who can write to the unauthenticated local Kafka broker can publish `AlertBlocked` messages to `sentinelpay.decisions.v1` and freeze customer accounts** (though `SYSTEM` accounts cannot be frozen, and admin unfreeze is audited).
- **Production Requirement**: Production deployments MUST enable Kafka authentication (mTLS or SASL_SSL) and topic ACLs restricting `WRITE` on `sentinelpay.decisions.v1` exclusively to the SentinelPay service identity.

---

## 2. Event Payload Security & Broker Access Control

With the introduction of the Transactional Outbox and Kafka event publishing (Phase 5, Step A), domain events are broadcast outside the transactional boundary.

### 2.1 Information Exposure vs. Concealment

Event payloads published to `ledgercore.transfers.v1` are designed following the principle of minimal necessary disclosure:

- **Strictly Exposed Fields:**
  - `eventId`: UUIDv4 message identifier.
  - `schemaVersion`: Numeric protocol version.
  - `eventType`: Domain event classification name (`TransferCompleted`).
  - `occurredAt`: UTC ISO-8601 timestamp.
  - `transferId`: Business identifier of the completed transfer.
  - `kind`: `TRANSFER` or `DEPOSIT`.
  - `fromAccountId`: Source account UUID (null for deposits).
  - `toAccountId`: Destination account UUID.
  - `amountMinor`: Transaction value in minor units (integer cents).
  - `currency`: ISO-4217 code.
- **Strictly Omitted Fields (Zero PII & Credentials):**
  - **No User Identity:** No customer email addresses, full names, addresses, or phone numbers.
  - **No Authentication Material:** No password hashes, refresh token hashes, JWT strings, or API keys.
  - **No Network Metadata:** No client IP addresses, user-agent strings, or internal hostnames.
  - **No Client Keys:** Raw client idempotency keys are never leaked to Kafka.
  - **No Database Metadata:** No database sequence numbers, internal table IDs, or connection pool info.

### 2.2 Kafka Broker Access Control & ACL Recommendations

For production deployments:
1. **mTLS Authentication:** All Kafka clients (producers and consumers) should authenticate using mutual TLS with client certificates signed by an internal PKI.
2. **Strict Topic ACLs:**
   - **Producer (`ledgercore-service`):** Granted `WRITE` and `DESCRIBE` permissions on topic `ledgercore.transfers.v1` and transactional ID prefix `ledgercore-tx-*`.
   - **Downstream Consumers:** Granted `READ` and `DESCRIBE` permissions on topic `ledgercore.transfers.v1` and specific consumer group prefixes (e.g., `notifications-service-*`, `analytics-service-*`). Denied `WRITE` access.
3. **Encryption at Rest & In Transit:**
   - Broker-to-broker and client-to-broker traffic must enforce TLS 1.3 (`ssl.protocol=TLSv1.3`).
   - Broker log segments should reside on encrypted volumes (LUKS / dm-crypt or cloud provider KMS-managed storage).
4. **Log Compaction and Data Retention:**
   - `ledgercore.transfers.v1` uses standard deletion cleanup (`cleanup.policy=delete`) with a bounded retention period (e.g., 7 days) to limit historical data exposure on broker disks.
   - Throttled requests receive `429 Too Many Requests` with a standard `Retry-After` header.

---

### 1.5 Tamper-Evident Cryptographic Audit Log (Phase 4C)

- **Cryptographic Hash Chaining**:
  - Every event is recorded in `audit_events` with an incremental 64-bit sequence number (`seq`).
  - Sequence numbers are strictly serialized using a PostgreSQL transactional advisory lock (`pg_advisory_xact_lock(8492049102941029384)`), preventing gaps or race conditions under high concurrency.
  - Each row stores `prev_hash` equal to the preceding row's `row_hash`. Genesis record (`seq = 1`) uses 64 hexadecimal zeros (`0000...0000`).
  - Canonical format for hash computation:
    `seq|id|occurred_at_micros|actor_user_id|actor_role|action|outcome|target_type|target_id|request_id|client_ip|canonical_details_json|prev_hash`
  - All JSON object keys in `details` are recursively sorted lexicographically.
  - Timestamps are truncated to microsecond precision (`ChronoUnit.MICROS`) to guarantee exact bit-for-bit parity with PostgreSQL `timestamptz`.
- **Database Engine Immutability Triggers**:
  - `audit_events_prevent_update_or_delete`: Rejects any `UPDATE` or `DELETE` attempt at row level.
  - `audit_events_prevent_truncate`: Rejects `TRUNCATE` at statement level.
- **Fail-Closed vs. Fail-Open Audit Recording**:
  - Critical admin mutations (user disable/enable, reconciliation) use `AuditService.recordAdmin(...)` with `Propagation.REQUIRED` (fail-closed): if the audit log insertion fails, the administrative action rolls back.
  - Authentication and customer requests use `AuditService.recordAuth(...)` with `Propagation.REQUIRES_NEW` (fail-open): an audit logging error does not block legitimate user authentication or transactions.
- **Audit Verification Endpoint**:
  - `GET /api/v1/admin/audit/verify` streams records using keyset pagination (`WHERE seq > :cursor ORDER BY seq ASC LIMIT :batchSize`) within a single `REPEATABLE READ` read-only transaction, re-computing canonical SHA-256 hashes without loading large volumes into memory.
  - Detects modified rows, hash forgery, sequence gaps, deleted rows, and spliced entries.
- **Threat Model: What Hash Chaining Detects vs. Does NOT Detect**:
  - *Detects*: Row mutation, row deletion, row insertion, hash forgery, and internal corruption.
  - *Does NOT detect on its own*: Tail truncation (deleting the most recent $N$ records) or entire table recreation if done by a database superuser.
  - *Mitigation*: External anchoring (publishing head hash to an immutable off-site location).

---

| Threat | Threat Category | Implemented Countermeasure |
| :--- | :--- | :--- |
| **Spoofing** | Attacker impersonates a valid user | HS256 JWT signature verification with 256-bit secret. Unsigned or `alg:none` tokens rejected. Strict issuer (`ledgercore`) and zero clock skew timestamp validation. Account creation ignores client-provided `ownerRef` and strictly assigns caller userId. Fast DB lookup verifies user is enabled and matches `token_version`. |
| **Tampering** | Attacker modifies JWT payload, replay, or token theft | Cryptographic signature verification fails immediately on altered claims. Idempotency keys are SHA-256 scoped with caller userId. Refresh tokens use family-based rotation; reuse of an old token triggers theft detection and invalidates the entire family. |
| **Repudiation** | User denies initiating a transfer, deposit, or administrative action | Cryptographic tamper-evident audit log with hash-chained SHA-256 records (`audit_events`). Double-entry journal entries are immutable (enforced by DB triggers and non-updatable entities). Every request is assigned a UUID `X-Request-Id` logged in MDC and stored in audit records. |
| **Information Disclosure** | Leakage of account existence, passwords, secrets, or system internals | Passwords never returned. Refresh tokens stored only as SHA-256 hashes. Database port bound to loopback `127.0.0.1`. App secrets (`JWT_SECRET`, admin credentials) excluded from DB container environment. Non-owned and SYSTEM accounts concealed via 404; SYSTEM account IDs nulled in `TransferResponse`. Generic RFC 9457 ProblemDetails sanitize stack traces and SQL errors. Timing parity protects locked accounts and non-existent users. |
| **Denial of Service** | Resource exhaustion via huge payloads, brute force, or connection starvation | Request bodies capped at 16 KB (413). In-memory IP rate limiter throttles auth endpoints before BCrypt. Progressive lockout doubles delay up to 60m. Passwords capped at 256 chars / 72 UTF-8 bytes. BCrypt hashing/matching executed outside DB transactions to prevent connection starvation. Transfer locks use account ID ordering and strict 3-second database timeouts. |
| **Elevation of Privilege** | Customer accesses admin or peer endpoints | URL authorization enforces `ROLE_ADMIN` on `/api/v1/admin/**`. Service-layer `AccountOwnershipPolicy` enforces caller ownership on all account operations. Dynamic JWT converter queries DB role on every request, immediately reflecting role promotions or demotions. |

---

## 3. Deployment & Operational Requirements

1. **TLS Termination & Reverse Proxy**: LedgerCore binds to `127.0.0.1` by default (`server.address=127.0.0.1`). In production, a secure reverse proxy (e.g. NGINX, Envoy, AWS ALB) must terminate HTTPS (TLS 1.3) before forwarding requests.
2. **Reverse Proxy Notes for `X-Forwarded-For` (XFF)**:
   - LedgerCore's in-memory rate limiter deliberately inspects `request.getRemoteAddr()` and **ignores `X-Forwarded-For`** to prevent spoofing by untrusted clients.
   - When deploying behind a trusted reverse proxy, the proxy must be configured with `proxy_protocol` or Spring Boot's `server.forward-headers-strategy=native` (or `framework`) with a strictly configured internal proxy subnet (`server.tomcat.remoteip.internal-proxies`), ensuring `getRemoteAddr()` resolves to the verified client IP.
3. **Production Database Role Least-Privilege**:
   - The application database user (`ledger_user`) must have only `CONNECT`, `SELECT`, `INSERT`, `UPDATE`, and `DELETE` on needed tables, and execute privileges on sequences.
   - The database role must **NOT** be a `SUPERUSER`, must **NOT** have `CREATEROLE`, and must **NOT** own the `audit_events` or `ledger_entries` tables in production.
   - Without table ownership or superuser rights, the application user cannot execute `ALTER TABLE audit_events DISABLE TRIGGER ...` or bypass immutability triggers.
4. **External Anchoring Requirement**:
   - To protect against tail truncation (deleting recent audit records) or unauthorized database restores, the log head (`seq` and `row_hash` retrieved via `GET /api/v1/admin/audit/head`) must be periodically anchored to an off-site, immutable write-once-read-many (WORM) storage service (e.g. AWS S3 Object Lock in Compliance Mode, Git commit tag, or public timestamping authority).
5. **Environment Secrets**:
   - `JWT_SECRET`: Must be a cryptographically secure random string with at least 32 bytes of entropy.
   - `ADMIN_EMAIL` & `ADMIN_PASSWORD`: Used by `AdminBootstrapService` to provision the initial administrator account. Must be kept confidential and rotated.
6. **Remaining Gaps & Future Roadmap**:
   - **Distributed Rate Limiting (Redis)**: The current rate limiter is in-memory and bounded per instance. Multi-node horizontal scaling requires a distributed shared cache (e.g. Redis / Token Bucket).
   - **Automated External Log Ship**: Direct automated shipping of audit events to an external SIEM / log aggregator.
