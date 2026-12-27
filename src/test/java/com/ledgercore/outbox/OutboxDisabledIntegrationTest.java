package com.ledgercore.outbox;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.account.Account;
import com.ledgercore.account.AccountService;
import com.ledgercore.transfer.TransferCommand;
import com.ledgercore.transfer.TransferResult;
import com.ledgercore.transfer.TransferService;
import com.ledgercore.transfer.TransferStatus;
import com.ledgercore.user.User;
import com.ledgercore.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "ledgercore.outbox.enabled=false"
})
public class OutboxDisabledIntegrationTest {

    @Autowired
    private TransferService transferService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private UserRepository userRepository;

    @Test
    @DisplayName("Task 5: ledgercore.outbox.enabled=false disables only the relay, never the outbox write")
    public void testOutboxDisabledStillWritesOutboxRow() {
        User user = userRepository.saveAndFlush(User.createCustomer(
                "outbox-disabled-" + UUID.randomUUID() + "@example.com", "hash"));

        Account accFrom = accountService.openAccount(
                "DIS-SRC-" + UUID.randomUUID().toString().substring(0, 8),
                "OWNER-DIS-1",
                "USD",
                5000L,
                user.getId()
        );

        Account accTo = accountService.openAccount(
                "DIS-DST-" + UUID.randomUUID().toString().substring(0, 8),
                "OWNER-DIS-2",
                "USD",
                0L,
                user.getId()
        );

        TransferCommand command = new TransferCommand(
                "DIS-TX-" + UUID.randomUUID(),
                accFrom.getId(),
                accTo.getId(),
                1500L,
                "USD"
        );

        TransferResult result = transferService.execute(command);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPLETED);

        // Verify outbox row WAS written
        Optional<OutboxEvent> outboxOpt = outboxEventRepository.findByAggregateId(result.transferId());
        assertThat(outboxOpt).isPresent();
        OutboxEvent event = outboxOpt.get();
        assertThat(event.getEventType()).isEqualTo("TransferCompleted");
        assertThat(event.getAggregateId()).isEqualTo(result.transferId());

        // Since relay is disabled, publishedAt must remain null
        assertThat(event.getPublishedAt()).isNull();
    }
}
