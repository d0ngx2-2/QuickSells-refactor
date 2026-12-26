package com.example.quicksells.domain.payment.validation;

import com.example.quicksells.common.enums.PaymentStatus;
import com.example.quicksells.domain.payment.entity.Payment;
import com.example.quicksells.domain.payment.entity.PointWallet;
import com.example.quicksells.domain.payment.repository.PaymentRepository;
import com.example.quicksells.domain.payment.repository.PointTransactionRepository;
import com.example.quicksells.domain.payment.repository.PointWalletRepository;
import com.example.quicksells.domain.payment.model.request.PaymentConfirmRequest;
import com.example.quicksells.domain.payment.service.PaymentService;
import com.example.quicksells.domain.payment.service.PointLedgerService;
import com.example.quicksells.domain.payment.service.PointWalletService;
import com.example.quicksells.domain.payment.toss.TossConfirmResponse;
import com.example.quicksells.domain.payment.toss.TossPaymentsClient;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Isolated integration tests: real MySQL transactions and JPA repositories,
 * local fake payment gateway. Never call a live payment provider or production DB.
 * Separate-user concurrency is a service-layer test, not HTTP or a real-user count.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = PaymentConcurrencyValidationTest.TestConfig.class)
class PaymentConcurrencyValidationTest {
    private static final int AMOUNT = 10_000;

    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = PaymentRepository.class)
    @Import({PaymentService.class, PointLedgerService.class, PointWalletService.class})
    static class TestConfig {
        @Bean(destroyMethod = "close")
        HikariDataSource dataSource() {
            // Fixed loopback and dedicated disposable database only.
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl("jdbc:mysql://127.0.0.1:33067/quicksells_resume?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
            config.setUsername("resume_test");
            config.setPassword(System.getenv("QUICKSELLS_RESUME_DB_PASSWORD"));
            config.setMaximumPoolSize(16);
            config.setMinimumIdle(2);
            config.setConnectionTimeout(60_000);
            return new HikariDataSource(config);
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setPackagesToScan("com.example.quicksells.domain.payment.entity");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of(
                "hibernate.hbm2ddl.auto", "create-drop",
                "hibernate.jdbc.time_zone", "UTC",
                "hibernate.show_sql", "false"
            ));
            return factory;
        }

        @Bean
        PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }

        @Bean
        TossPaymentsClient tossPaymentsClient() {
            return mock(TossPaymentsClient.class);
        }
    }

    @Autowired PaymentService service;
    @Autowired PaymentRepository payments;
    @Autowired PointWalletRepository wallets;
    @Autowired PointTransactionRepository ledger;
    @Autowired TossPaymentsClient gateway;
    @Autowired DataSource dataSource;

    record Order(long userId, long paymentId, PaymentConfirmRequest request) {}
    record Outcome(boolean ok, long elapsedNanos, String error) {}

    @BeforeEach
    void resetDatabase() {
        reset(gateway);
        ledger.deleteAllInBatch();
        payments.deleteAllInBatch();
        wallets.deleteAllInBatch();
    }

    private Order prepare(long user, int amount) {
        wallets.saveAndFlush(new PointWallet(user));
        var payment = payments.saveAndFlush(new Payment(user, UUID.randomUUID().toString(), amount));
        return new Order(user, payment.getId(), new PaymentConfirmRequest("fake-" + payment.getOrderId(), payment.getOrderId(), amount));
    }

    private void assertSingleCredit(Order order, int amount) {
        assertEquals(PaymentStatus.APPROVED, payments.findById(order.paymentId()).orElseThrow().getPaymentStatus());
        assertEquals((long) amount, wallets.findById(order.userId()).orElseThrow().getAvailableBalance());
        var rows = ledger.findAll().stream().filter(r -> Objects.equals(r.getPaymentId(), order.paymentId())).toList();
        assertEquals(1, rows.size(), "one ledger row for the payment");
        assertEquals((long) amount, rows.get(0).getAmount());
        assertEquals(order.userId(), rows.get(0).getUserId());
    }

    private long approvals() {
        return mockingDetails(gateway).getInvocations().stream().filter(i -> i.getMethod().getName().equals("confirm")).count();
    }

    private long cancels() {
        return mockingDetails(gateway).getInvocations().stream().filter(i -> i.getMethod().getName().equals("cancel")).count();
    }

    private TossConfirmResponse fakeResponse() {
        return new TossConfirmResponse("fake", "fake", AMOUNT, "DONE");
    }

    @Test
    void sequentialRetryCreditsOnlyOnce() {
        var order = prepare(1, AMOUNT);
        when(gateway.confirm(any())).thenReturn(fakeResponse());
        service.confirm(order.userId(), order.request());
        service.confirm(order.userId(), order.request());
        System.out.printf("VALIDATION sequential requests=2 gatewayApprovals=%d ledgerRows=%d balance=%d%n",
            approvals(), ledger.count(), wallets.findById(1L).orElseThrow().getAvailableBalance());
        assertSingleCredit(order, AMOUNT);
        verify(gateway, times(1)).confirm(any());
        verify(gateway, never()).cancel(anyString(), anyString());
    }

    @Test
    void wrongUserAndWrongAmountNeverContactGateway() {
        var order = prepare(1, AMOUNT);
        assertThrows(RuntimeException.class, () -> service.confirm(2L, order.request()));
        var altered = new PaymentConfirmRequest(order.request().getPaymentKey(), order.request().getOrderId(), AMOUNT + 1);
        assertThrows(RuntimeException.class, () -> service.confirm(order.userId(), altered));
        assertEquals(0, approvals());
        assertEquals(0, ledger.count());
        assertEquals(0L, wallets.findById(1L).orElseThrow().getAvailableBalance());
        System.out.println("VALIDATION invalid-user-and-amount requests=2 gatewayApprovals=0 ledgerRows=0 balance=0");
    }

    @Test
    void gatewayFailureLeavesNoCredit() {
        var order = prepare(1, AMOUNT);
        when(gateway.confirm(any())).thenThrow(new IllegalStateException("simulated approval failure"));
        assertThrows(RuntimeException.class, () -> service.confirm(order.userId(), order.request()));
        assertEquals(PaymentStatus.READY, payments.findById(order.paymentId()).orElseThrow().getPaymentStatus());
        assertEquals(0L, wallets.findById(1L).orElseThrow().getAvailableBalance());
        assertEquals(0, ledger.count());
        assertEquals(1, approvals());
        assertEquals(0, cancels());
        System.out.println("VALIDATION gateway-failure approvals=1 ledgerRows=0 balance=0");
    }

    @Test
    void databaseWriteFailureAfterApprovalCancelsAndRollsBack() {
        var order = prepare(1, 12_000);
        when(gateway.confirm(any())).thenReturn(fakeResponse());
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // Force an actual MySQL insert failure only in this isolated database.
        jdbc.execute("ALTER TABLE point_transactions ADD CONSTRAINT resume_reject_12000 CHECK (amount <> 12000)");
        try {
            assertThrows(RuntimeException.class, () -> service.confirm(order.userId(), order.request()));
            assertEquals(1, approvals());
            assertEquals(1, cancels());
            assertEquals(0, ledger.count());
            assertEquals(0L, wallets.findById(1L).orElseThrow().getAvailableBalance());
            assertEquals(PaymentStatus.READY, payments.findById(order.paymentId()).orElseThrow().getPaymentStatus());
            System.out.println("VALIDATION forced-db-write-failure approvals=1 cancels=1 ledgerRows=0 balance=0 status=READY");
        } finally {
            jdbc.execute("ALTER TABLE point_transactions DROP CHECK resume_reject_12000");
        }
    }

    @Test
    void sameOrderSimultaneousRequestsMustNotApproveTwice() throws Exception {
        var order = prepare(1, AMOUNT);
        // Force two requests to race after reading READY; bounded wait avoids a deadlock
        // if future code serializes access before calling the gateway.
        CountDownLatch bothEntered = new CountDownLatch(2);
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            bothEntered.countDown();
            bothEntered.await(2, TimeUnit.SECONDS);
            return fakeResponse();
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Callable<Outcome> task = () -> {
                start.await();
                return confirmOnce(order);
            };
            Future<Outcome> a = pool.submit(task);
            Future<Outcome> b = pool.submit(task);
            start.countDown();
            var outcomes = List.of(a.get(90, TimeUnit.SECONDS), b.get(90, TimeUnit.SECONDS));
            long successful = outcomes.stream().filter(Outcome::ok).count();
            long balance = wallets.findById(1L).orElseThrow().getAvailableBalance();
            System.out.printf("VALIDATION same-order-race requests=2 successful=%d gatewayApprovals=%d cancels=%d ledgerRows=%d balance=%d errors=%s%n",
                successful, approvals(), cancels(), ledger.count(), balance,
                outcomes.stream().filter(o -> !o.ok()).map(Outcome::error).collect(Collectors.joining(",")));
            assertAll(
                () -> assertEquals(1, approvals(), "duplicate external approval calls must be prevented"),
                () -> assertSingleCredit(order, AMOUNT),
                () -> assertEquals(2, successful, "both the first request and its duplicate must successfully return the existing approval"),
                () -> assertEquals(0, cancels(), "a duplicate must not cancel a successful original charge")
            );
        } finally {
            pool.shutdownNow();
        }
    }

    private Outcome confirmOnce(Order order) {
        long start = System.nanoTime();
        try {
            service.confirm(order.userId(), order.request());
            return new Outcome(true, System.nanoTime() - start, "");
        } catch (RuntimeException error) {
            return new Outcome(false, System.nanoTime() - start, error.getClass().getSimpleName());
        }
    }

    @ParameterizedTest(name = "{0} concurrent simulated users, two requests each")
    @ValueSource(ints = {100, 200})
    void separateUsersConcurrentLoadWithRetry(int users) throws Exception {
        List<Order> orders = new ArrayList<>();
        for (long user = 1; user <= users; user++) {
            orders.add(prepare(user, AMOUNT));
        }
        // Simulate a small fixed gateway wait; not real network response time.
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            Thread.sleep(20);
            return fakeResponse();
        });
        ExecutorService pool = Executors.newFixedThreadPool(users);
        CountDownLatch ready = new CountDownLatch(users);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Outcome>>> futures = new ArrayList<>();
        try {
            for (Order order : orders) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return List.of(confirmOnce(order), confirmOnce(order));
                }));
            }
            assertTrue(ready.await(60, TimeUnit.SECONDS), "all workers ready");
            long begin = System.nanoTime();
            start.countDown();
            List<Outcome> outcomes = new ArrayList<>();
            for (var future : futures) outcomes.addAll(future.get(180, TimeUnit.SECONDS));
            double elapsed = (System.nanoTime() - begin) / 1_000_000_000.0;
            long succeeded = outcomes.stream().filter(Outcome::ok).count();
            double mean = outcomes.stream().mapToLong(Outcome::elapsedNanos).average().orElse(0) / 1_000_000_000.0;
            double max = outcomes.stream().mapToLong(Outcome::elapsedNanos).max().orElse(0) / 1_000_000_000.0;
            var byUser = ledger.findAll().stream().collect(Collectors.groupingBy(row -> row.getUserId()));
            var walletsByUser = wallets.findAll().stream().collect(Collectors.toMap(PointWallet::getUserId, PointWallet::getAvailableBalance));
            var approved = payments.findAll().stream().filter(p -> p.getPaymentStatus() == PaymentStatus.APPROVED).count();
            long mismatch = orders.stream().filter(o -> {
                var rows = byUser.getOrDefault(o.userId(), List.of());
                return !Objects.equals(walletsByUser.get(o.userId()), (long) AMOUNT)
                    || rows.size() != 1 || !Objects.equals(rows.get(0).getPaymentId(), o.paymentId())
                    || !Objects.equals(rows.get(0).getAmount(), (long) AMOUNT);
            }).count();
            System.out.printf(Locale.ROOT,
                "VALIDATION load users=%d requests=%d successful=%d approvedOrders=%d providerApprovals=%d ledgerRows=%d balanceMismatches=%d cancels=%d elapsedSeconds=%.3f meanRequestSeconds=%.3f maxRequestSeconds=%.3f%n",
                users, outcomes.size(), succeeded, approved, approvals(), ledger.count(), mismatch, cancels(), elapsed, mean, max);
            assertAll(
                () -> assertEquals(users * 2L, succeeded, "first approval and retry results"),
                () -> assertEquals(users, approved),
                () -> assertEquals(users, approvals()),
                () -> assertEquals(users, ledger.count()),
                () -> assertEquals(0, mismatch, "each user's balance and ledger must match"),
                () -> assertEquals(0, cancels())
            );
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }
}
