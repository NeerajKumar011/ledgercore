package com.ledgercore.account;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.audit.AuditService;
import com.ledgercore.reconciliation.ReconciliationReport;
import com.ledgercore.reconciliation.ReconciliationService;
import com.ledgercore.user.User;
import com.ledgercore.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=20",
        "ledgercore.transfer.lock-timeout=3s"
})
public class AccountServiceDeadlockTest {

    @Autowired
    private AccountService accountService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuditService auditService;

    @Autowired
    private ReconciliationService reconciliationService;

    @Test
    @DisplayName("Task 1: 30 concurrent openAccount-with-deposit mixed with 30 concurrent deposit() on same currency repeated 3 times")
    public void testConcurrentOpenAccountAndDepositNoDeadlock() throws Exception {
        for (int run = 1; run <= 3; run++) {
            runConcurrentMix(run);
        }

        // Verify audit chain integrity
        var auditStatus = auditService.verifyChain();
        assertThat(auditStatus.valid())
                .withFailMessage("Audit chain must remain valid after concurrent operations: broken seq %s", auditStatus.firstBrokenSeq())
                .isTrue();

        // Verify reconciliation consistency
        ReconciliationReport report = reconciliationService.reconcile();
        assertThat(report.consistent())
                .withFailMessage("Reconciliation must be consistent after concurrent operations: %s", report.problems())
                .isTrue();
    }

    private void runConcurrentMix(int run) throws Exception {
        int count = 30;
        ExecutorService executor = Executors.newFixedThreadPool(count * 2);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(count * 2);

        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AtomicInteger deadlocks = new AtomicInteger(0);

        // Pre-create 30 accounts for deposit
        List<UUID> existingAccounts = new ArrayList<>();
        User testUser = userRepository.saveAndFlush(User.createCustomer(
                "deadlock-test-" + run + "-" + UUID.randomUUID() + "@example.com", "hash"));
        for (int i = 0; i < count; i++) {
            Account acc = accountService.openAccount(
                    "PRE-DEP-" + run + "-" + i + "-" + UUID.randomUUID().toString().substring(0, 8),
                    "OWNER-PRE-" + i,
                    "USD",
                    1000L,
                    testUser.getId()
            );
            existingAccounts.add(acc.getId());
        }

        // Submit 30 openAccount-with-deposit tasks
        for (int i = 0; i < count; i++) {
            final int idx = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    accountService.openAccount(
                            "CONC-OPEN-" + run + "-" + idx + "-" + UUID.randomUUID().toString().substring(0, 8),
                            "OWNER-CONC-" + idx,
                            "USD",
                            500L,
                            testUser.getId()
                    );
                } catch (Throwable t) {
                    errors.add(t);
                    if (t.getMessage() != null && t.getMessage().toLowerCase().contains("deadlock")) {
                        deadlocks.incrementAndGet();
                    }
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // Submit 30 plain deposit tasks on the pre-created accounts
        for (int i = 0; i < count; i++) {
            final int idx = i;
            final UUID targetAccountId = existingAccounts.get(idx);
            executor.submit(() -> {
                try {
                    startLatch.await();
                    accountService.deposit(
                            targetAccountId,
                            250L,
                            "CONC-DEP-" + run + "-" + idx + "-" + UUID.randomUUID().toString().substring(0, 8)
                    );
                } catch (Throwable t) {
                    errors.add(t);
                    if (t.getMessage() != null && t.getMessage().toLowerCase().contains("deadlock")) {
                        deadlocks.incrementAndGet();
                    }
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        boolean finished = doneLatch.await(60, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(finished).withFailMessage("Tasks did not complete within timeout").isTrue();
        assertThat(errors).withFailMessage("Errors occurred during run %d (deadlocks=%d): %s", run, deadlocks.get(), errors).isEmpty();
    }
}
