package com.ledgercore.auth;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.user.User;
import com.ledgercore.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=2000"
})
public class PoolStarvationTest {

    @Autowired
    private AuthService authService;

    @Autowired
    private UserRepository userRepository;

    @Test
    @DisplayName("Task 2: 10 concurrent logout and logoutAll calls complete without Hikari pool starvation timeout")
    public void testConcurrentLogoutAndLogoutAllPoolStarvation() throws Exception {
        int count = 10;
        List<String> refreshTokens = new ArrayList<>();
        List<UUID> userIds = new ArrayList<>();

        for (int i = 0; i < count; i++) {
            String email = "starve_user_" + i + "_" + UUID.randomUUID() + "@example.com";
            RegisterResponse reg = authService.register(new RegisterRequest(email, "Password123!"));
            userIds.add(reg.userId());

            AuthResponse login = authService.login(new LoginRequest(email, "Password123!"));
            refreshTokens.add(login.refreshToken());
        }

        ExecutorService executor = Executors.newFixedThreadPool(count * 2);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(count * 2);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        // 10 logout calls
        for (int i = 0; i < count; i++) {
            final String token = refreshTokens.get(i);
            executor.submit(() -> {
                try {
                    startLatch.await();
                    authService.logout(new RefreshTokenRequest(token));
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // 10 logoutAll calls
        for (int i = 0; i < count; i++) {
            final UUID uid = userIds.get(i);
            executor.submit(() -> {
                try {
                    startLatch.await();
                    authService.logoutAll(uid);
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        boolean completed = doneLatch.await(30, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(completed).withFailMessage("Tasks timed out").isTrue();
        assertThat(errors).withFailMessage("Errors occurred due to pool exhaustion: %s", errors).isEmpty();
    }
}
