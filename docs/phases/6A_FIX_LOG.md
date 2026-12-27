# Phase 6A-FIX Log — Testcontainers Lifecycle, Context Cache & Clean Shutdown

## 1. Goal & Date
- **Date:** 2026-12-27
- **Goal:** Fix CI test failures on `ubuntu-latest` where shared Testcontainers (`postgres:18` and `apache/kafka:3.8.0`) became unreachable mid-run, prevent Surefire 30s JVM kills, and verify the full suite across default, `reversealphabetical`, and `random` run orders.

## 2. Reproduction Findings (Before Fix)
Running `.\mvnw.cmd test "-Dsurefire.runOrder=reversealphabetical"` reproduced mid-run failures:
- `com.ledgercore.auth.PoolStarvationTest` was the first context to fail to initialize (line 5125 of `task-5452.log`):
  ```text
  org.springframework.beans.factory.BeanCreationException: Error creating bean with name 'entityManagerFactory' ...: Unable to obtain connection from database: FATAL: sorry, too many clients already
  ```
- Cause 1: Spring TestContext's default `ContextCache` (`maxSize=32`) kept 10+ distinct `ApplicationContext`s open simultaneously, each holding a 10-connection HikariCP pool, exhausting PostgreSQL 18's default `max_connections = 100`.
- Cause 2: `TestcontainersConfiguration` exposed the static `POSTGRES` and `KAFKA` singletons as `@ServiceConnection` Spring beans, so Spring Boot Testcontainers' lifecycle could stop them when a context closed/failed, breaking subsequent contexts.
- Cause 3: In `reversealphabetical` order, `TransferConcurrencyIntegrationTest` ran before `TransactionalOutboxKafkaIntegrationTest` and left 700+ events in `ledgercore.transfers.v1`; `TransactionalOutboxKafkaIntegrationTest.pollRecords` stopped after `expectedCount` (10/20/50) records from `earliest`, missing newly published events at the tail.

## 3. Files Modified / Created
- `src/test/java/com/ledgercore/TestcontainersConfiguration.java` (modified):
  - Removed `@Bean @ServiceConnection` container beans (`postgresContainer()`, `kafkaContainer()`) and replaced them with a `DynamicPropertyRegistrar` bean (`testcontainersProperties()`) supplying `spring.datasource.*` and `spring.kafka.bootstrap-servers`. Only Testcontainers Ryuk stops the shared containers on JVM exit.
  - Added `spring.task.scheduling.shutdown.await-termination=true`, `spring.task.scheduling.shutdown.await-termination-period=2s`, `spring.kafka.producer.properties.request.timeout.ms=1000`, `spring.kafka.producer.properties.delivery.timeout.ms=2000`, and `spring.lifecycle.timeout-per-shutdown-phase=2s`.
- `src/main/java/com/ledgercore/outbox/KafkaConfig.java` (modified):
  - Set `factory.getContainerProperties().setShutdownTimeout(2000L)` on `freezeKafkaListenerContainerFactory`.
- `pom.xml` (modified):
  - Added `-Dspring.test.context.cache.maxSize=4` to `maven-surefire-plugin` `<argLine>` so cached Spring contexts stay bounded and never exhaust PostgreSQL's `max_connections`.
- `src/test/java/com/ledgercore/outbox/TransactionalOutboxKafkaIntegrationTest.java` (modified):
  - Updated to use `TestcontainersConfiguration.getSharedKafka()` directly instead of `@Autowired KafkaContainer`.
  - Updated `pollRecords` to drain until `polled.isEmpty() && records.size() >= expectedCount` so prior test classes' events in `ledgercore.transfers.v1` do not cause early termination.
- `docs/phases/6A_FIX_LOG.md` (created): This phase log.
- `docs/AGENT_REPORT.md` (modified): Updated current status and appended Entry 27.

## 4. Verification — 3 Full Suite Runs (Clean Exit, Zero Surefire Kills)
1. **Default order** (`$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd test`):
   ```text
   [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
   [INFO] BUILD SUCCESS
   [INFO] Total time:  03:28 min
   ```
2. **Reverse alphabetical order** (`$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd test "-Dsurefire.runOrder=reversealphabetical"`):
   ```text
   [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
   [INFO] BUILD SUCCESS
   [INFO] Total time:  03:23 min
   ```
3. **Random order** (`$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd test "-Dsurefire.runOrder=random"`):
   - Seed: `-Dsurefire.runOrder.random.seed=1064137209731800`
   ```text
   [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
   [INFO] BUILD SUCCESS
   [INFO] Total time:  03:17 min
   ```

## 5. What Is Not Verified Yet
- Remote execution on GitHub Actions `ubuntu-latest` after pushing these fixes.

## 6. CI Empty-DB Fix (No Admin Bootstrap)
- **Root Cause:** In CI (where no `.env` exists and `ADMIN_EMAIL` / `ADMIN_PASSWORD` are unset), `AdminBootstrapService` skips creating an initial admin user. `AccountServiceDeadlockTest` ran first alphabetically and called `userRepository.findAll().stream().findFirst().orElseThrow()`, failing with `NoSuchElementException`. `OutboxDisabledIntegrationTest` and `OutboxHardeningIntegrationTest` had similar reliance on pre-existing `userRepository` rows.
- **Fixes Applied (test code only):**
  - `src/test/java/com/ledgercore/account/AccountServiceDeadlockTest.java`: Replaced `userRepository.findAll().stream().findFirst().orElseThrow()` with `userRepository.saveAndFlush(User.createCustomer("deadlock-test-" + run + "-" + UUID.randomUUID() + "@example.com", "hash"))`.
  - `src/test/java/com/ledgercore/outbox/OutboxDisabledIntegrationTest.java`: Replaced `userRepository.findAll().stream().findFirst().orElseThrow()` with `userRepository.saveAndFlush(User.createCustomer("outbox-disabled-" + UUID.randomUUID() + "@example.com", "hash"))`.
  - `src/test/java/com/ledgercore/outbox/OutboxHardeningIntegrationTest.java`: Replaced `userRepository.findAll().stream().filter(u -> u.getRole() == Role.ADMIN).findFirst().orElseGet(...)` with `authTestHelper.createAdmin("outbox-status-admin").user()`.
- **Verification (with `"-DADMIN_EMAIL=" "-DADMIN_PASSWORD="`, `$env:JAVA_TOOL_OPTIONS = ""`):**
  1. **Single test (`AccountServiceDeadlockTest`):**
     ```text
     2026-12-27T04:16:23.553Z  INFO 9320 --- [ledgercore] [           main] c.ledgercore.auth.AdminBootstrapService  : No admin credentials configured; skipping admin bootstrap
     [INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 51.90 s -- in com.ledgercore.account.AccountServiceDeadlockTest
     [INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
     [INFO] BUILD SUCCESS
     [INFO] Total time:  01:07 min
     ```
  2. **Full suite — default order** (`.\mvnw.cmd test "-DADMIN_EMAIL=" "-DADMIN_PASSWORD="`):
     ```text
     [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
     [INFO] BUILD SUCCESS
     [INFO] Total time:  03:48 min
     ```
  3. **Full suite — reverse alphabetical order** (`.\mvnw.cmd test "-Dsurefire.runOrder=reversealphabetical" "-DADMIN_EMAIL=" "-DADMIN_PASSWORD="`):
     ```text
     [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
     [INFO] BUILD SUCCESS
     [INFO] Total time:  03:35 min
     ```
