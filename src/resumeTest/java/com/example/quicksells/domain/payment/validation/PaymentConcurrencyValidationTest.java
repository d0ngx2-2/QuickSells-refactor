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
import com.example.quicksells.domain.payment.toss.TossConfirmRequest;
import com.example.quicksells.domain.payment.toss.TossCancelResponse;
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
            String password = System.getenv("QUICKSELLS_RESUME_DB_PASSWORD");
            if (password == null || password.isBlank()) {
                throw new IllegalStateException("QUICKSELLS_RESUME_DB_PASSWORD must be supplied for the disposable MySQL test");
            }
            config.setPassword(password);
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

    private TossConfirmResponse successfulGatewayResponse(TossConfirmRequest request) {
        return new TossConfirmResponse(request.getPaymentKey(), request.getOrderId(), request.getAmount(), "DONE");
    }

    @Test
    void sequentialRetryCreditsOnlyOnce() {
        var order = prepare(1, AMOUNT);
        when(gateway.confirm(any())).thenAnswer(invocation -> successfulGatewayResponse(invocation.getArgument(0)));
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
        when(gateway.confirm(any())).thenThrow(new TossPaymentsClient.DefiniteRejectionException("REJECT_CARD_COMPANY"));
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
        when(gateway.confirm(any())).thenAnswer(invocation -> successfulGatewayResponse(invocation.getArgument(0)));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        when(gateway.cancel(anyString(), anyString())).thenAnswer(invocation -> new TossCancelResponse(invocation.getArgument(0), "CANCELED"));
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
            return successfulGatewayResponse(invocation.getArgument(0));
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
            return successfulGatewayResponse(invocation.getArgument(0));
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

    // Additional stress and failure-injection tests. No real payments or credentials.
    private Order prepareAnotherOrder(long user, int amount) {
        var payment = payments.saveAndFlush(new Payment(user, UUID.randomUUID().toString(), amount));
        return new Order(user, payment.getId(),
            new PaymentConfirmRequest("fake-" + payment.getOrderId(), payment.getOrderId(), amount));
    }

    private List<Outcome> releaseTogether(List<Order> requests, int workers) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(Math.min(workers, requests.size()));
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Outcome>> futures = new ArrayList<>();
            for (Order request : requests) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return confirmOnce(request);
                }));
            }
            assertTrue(ready.await(60, TimeUnit.SECONDS), "workers ready");
            start.countDown();
            List<Outcome> outcomes = new ArrayList<>();
            for (var future : futures) outcomes.add(future.get(180, TimeUnit.SECONDS));
            return outcomes;
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    private void simulateNormalGateway() {
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            Thread.sleep(20);
            return successfulGatewayResponse(invocation.getArgument(0));
        });
    }

    @ParameterizedTest(name = "one order, {0} simultaneous identical requests")
    @ValueSource(ints = {10, 50, 100, 200})
    void manyConcurrentDuplicatesOfOneOrder(int requests) throws Exception {
        Order order = prepare(1, AMOUNT);
        simulateNormalGateway();
        long start = System.nanoTime();
        var outcomes = releaseTogether(Collections.nCopies(requests, order), requests);
        long ok = outcomes.stream().filter(Outcome::ok).count();
        var errors = outcomes.stream().filter(o -> !o.ok()).map(Outcome::error)
            .collect(Collectors.groupingBy(s -> s, Collectors.counting()));
        long balance = wallets.findById(1L).orElseThrow().getAvailableBalance();
        double elapsed = (System.nanoTime() - start) / 1_000_000_000.0;
        System.out.printf(Locale.ROOT,
            "EXTENDED single-order duplicates=%d successful=%d providerApprovals=%d ledgerRows=%d balance=%d cancels=%d elapsedSeconds=%.3f errors=%s%n",
            requests, ok, approvals(), ledger.count(), balance, cancels(), elapsed, errors);
        assertAll(
            () -> assertEquals(requests, ok),
            () -> assertEquals(1L, approvals()),
            () -> assertEquals(0L, cancels()),
            () -> assertSingleCredit(order, AMOUNT)
        );
    }

    @ParameterizedTest(name = "{0} virtual users, five requests per order, bounded concurrency")
    @ValueSource(ints = {100, 200})
    void multipleDuplicateRequestsPerUserUnderLoad(int users) throws Exception {
        List<Order> orders = new ArrayList<>();
        List<Order> requests = new ArrayList<>();
        for (long user = 1; user <= users; user++) {
            Order order = prepare(user, AMOUNT);
            orders.add(order);
            requests.addAll(Collections.nCopies(5, order));
        }
        // Interleave all five copies per user. At most 'users' worker calls are in flight.
        Collections.shuffle(requests, new Random(20261226L));
        simulateNormalGateway();
        long start = System.nanoTime();
        List<Outcome> outcomes = releaseTogether(requests, users);
        long ok = outcomes.stream().filter(Outcome::ok).count();
        var errors = outcomes.stream().filter(o -> !o.ok()).map(Outcome::error)
            .collect(Collectors.groupingBy(s -> s, Collectors.counting()));
        var byUser = ledger.findAll().stream().collect(Collectors.groupingBy(row -> row.getUserId()));
        var balances = wallets.findAll().stream().collect(Collectors.toMap(PointWallet::getUserId, PointWallet::getAvailableBalance));
        long mismatches = orders.stream().filter(order -> {
            var rows = byUser.getOrDefault(order.userId(), List.of());
            return !Objects.equals(balances.get(order.userId()), (long) AMOUNT)
                || rows.size() != 1
                || !Objects.equals(rows.get(0).getPaymentId(), order.paymentId())
                || !Objects.equals(rows.get(0).getAmount(), (long) AMOUNT);
        }).count();
        long approved = payments.findAll().stream().filter(p -> p.getPaymentStatus() == PaymentStatus.APPROVED).count();
        double elapsed = (System.nanoTime() - start) / 1_000_000_000.0;
        double average = outcomes.stream().mapToLong(Outcome::elapsedNanos).average().orElse(0) / 1_000_000_000.0;
        System.out.printf(Locale.ROOT,
            "EXTENDED multi-user users=%d requests=%d workerLimit=%d successful=%d approvedOrders=%d providerApprovals=%d ledgerRows=%d balanceMismatches=%d cancels=%d elapsedSeconds=%.3f meanRequestSeconds=%.3f errors=%s%n",
            users, requests.size(), users, ok, approved, approvals(), ledger.count(), mismatches, cancels(), elapsed, average, errors);
        assertAll(
            () -> assertEquals((long) requests.size(), ok),
            () -> assertEquals(users, approved),
            () -> assertEquals(users, approvals()),
            () -> assertEquals(users, ledger.count()),
            () -> assertEquals(0L, mismatches),
            () -> assertEquals(0L, cancels())
        );
    }

    @Test
    void retryAfterDefiniteGatewayRejectionCanSucceedExactlyOnce() {
        Order order = prepare(1, AMOUNT);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            if (attempts.incrementAndGet() == 1) throw new TossPaymentsClient.DefiniteRejectionException("REJECT_CARD_COMPANY");
            return successfulGatewayResponse(invocation.getArgument(0));
        });
        Outcome first = confirmOnce(order);
        Outcome second = confirmOnce(order);
        Outcome third = confirmOnce(order);
        System.out.printf("EXTENDED definite-rejection-retry results=%s,%s,%s providerCalls=%d successfulProviderApprovals=%d ledgerRows=%d balance=%d%n",
            first.ok(), second.ok(), third.ok(), approvals(), attempts.get() - 1, ledger.count(),
            wallets.findById(1L).orElseThrow().getAvailableBalance());
        assertAll(
            () -> assertFalse(first.ok()),
            () -> assertTrue(second.ok()),
            () -> assertTrue(third.ok()),
            () -> assertEquals(2L, approvals()),
            () -> assertEquals(0L, cancels()),
            () -> assertSingleCredit(order, AMOUNT)
        );
    }

    @Test
    void tenDifferentOrdersOnSameWalletMustKeepProviderAndDatabaseConsistent() throws Exception {
        int count = 10;
        wallets.saveAndFlush(new PointWallet(1L));
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < count; i++) orders.add(prepareAnotherOrder(1, AMOUNT));
        Set<String> activeProviderKeys = ConcurrentHashMap.newKeySet();
        CountDownLatch allAtGateway = new CountDownLatch(count);
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            TossConfirmRequest request = invocation.getArgument(0);
            activeProviderKeys.add(request.getPaymentKey());
            allAtGateway.countDown();
            if (!allAtGateway.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test barrier incomplete");
            return successfulGatewayResponse(request);
        });
        when(gateway.cancel(anyString(), anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            activeProviderKeys.remove(key);
            return new TossCancelResponse(key, "CANCELED");
        });
        List<Outcome> outcomes = releaseTogether(orders, count);
        long success = outcomes.stream().filter(Outcome::ok).count();
        var approvedPayments = payments.findAll().stream()
            .filter(p -> p.getPaymentStatus() == PaymentStatus.APPROVED).toList();
        Set<String> internalKeys = approvedPayments.stream().map(Payment::getPaymentKey).collect(Collectors.toSet());
        long ledgerAmount = ledger.findAll().stream().mapToLong(row -> row.getAmount()).sum();
        long balance = wallets.findById(1L).orElseThrow().getAvailableBalance();
        var unmatched = new HashSet<>(activeProviderKeys);
        unmatched.removeAll(internalKeys);
        var missing = new HashSet<>(internalKeys);
        missing.removeAll(activeProviderKeys);
        var errors = outcomes.stream().filter(o -> !o.ok()).map(Outcome::error)
            .collect(Collectors.groupingBy(s -> s, Collectors.counting()));
        System.out.printf("EXTENDED same-wallet differentOrders=%d successful=%d providerCalls=%d cancelCalls=%d activeProviderApprovals=%d approvedOrders=%d ledgerRows=%d balance=%d ledgerSum=%d externalOnly=%d internalOnly=%d errors=%s%n",
            count, success, approvals(), cancels(), activeProviderKeys.size(), internalKeys.size(), ledger.count(),
            balance, ledgerAmount, unmatched.size(), missing.size(), errors);
        assertAll(
            () -> assertEquals(0L, allAtGateway.getCount(), "all 10 approvals reached the simulated provider"),
            () -> assertEquals(count, success, "all valid orders must succeed"),
            () -> assertEquals(count, approvedPayments.size()),
            () -> assertEquals((long) count * AMOUNT, balance),
            () -> assertEquals(0L, cancels()),
            () -> assertEquals(ledgerAmount, balance, "internal wallet/ledger consistency"),
            () -> assertEquals(approvedPayments.size(), ledger.count(), "one credit for each internal approval"),
            () -> assertEquals(internalKeys, activeProviderKeys, "every active provider approval must match an internal approved payment")
        );
    }

    @Test
    void approvedOrderWithDifferentPaymentKeyMustNotBeAcceptedAsIdenticalRetry() {
        Order order = prepare(1, AMOUNT);
        simulateNormalGateway();
        assertTrue(confirmOnce(order).ok());
        Order altered = new Order(order.userId(), order.paymentId(),
            new PaymentConfirmRequest("different-key", order.request().getOrderId(), AMOUNT));
        Outcome reply = confirmOnce(altered);
        System.out.printf("EXTENDED changed-key accepted=%s providerCalls=%d ledgerRows=%d balance=%d%n",
            reply.ok(), approvals(), ledger.count(), wallets.findById(1L).orElseThrow().getAvailableBalance());
        assertAll(
            () -> assertFalse(reply.ok(), "same order and amount with a different payment key is not an identical retry"),
            () -> assertEquals(1L, approvals()),
            () -> assertSingleCredit(order, AMOUNT)
        );
    }

    @Test
    void knownPaymentKeyFromAnotherOrderMustNotReachGatewayAgain() {
        Order original = prepare(1, AMOUNT);
        Order other = prepare(2, AMOUNT);
        // A permissive mock returns the original approval if the same key is reused.
        Set<String> activeProviderKeys = ConcurrentHashMap.newKeySet();
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            TossConfirmRequest request = invocation.getArgument(0);
            activeProviderKeys.add(request.getPaymentKey());
            return new TossConfirmResponse(original.request().getPaymentKey(), original.request().getOrderId(), AMOUNT, "DONE");
        });
        when(gateway.cancel(anyString(), anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            activeProviderKeys.remove(key);
            return new TossCancelResponse(key, "CANCELED");
        });
        assertTrue(confirmOnce(original).ok());
        Order reused = new Order(other.userId(), other.paymentId(),
            new PaymentConfirmRequest(original.request().getPaymentKey(), other.request().getOrderId(), AMOUNT));
        Outcome outcome = confirmOnce(reused);
        long otherBalance = wallets.findById(2L).orElseThrow().getAvailableBalance();
        long originalBalance = wallets.findById(1L).orElseThrow().getAvailableBalance();
        System.out.printf("EXTENDED reused-key accepted=%s providerCalls=%d cancelCalls=%d originalApprovalActive=%s ledgerRows=%d originalBalance=%d otherBalance=%d error=%s%n",
            outcome.ok(), approvals(), cancels(), activeProviderKeys.contains(original.request().getPaymentKey()),
            ledger.count(), originalBalance, otherBalance, outcome.error());
        assertAll(
            () -> assertFalse(outcome.ok()),
            () -> assertEquals(1L, approvals(), "a known key owned by another order must be rejected before contacting provider"),
            () -> assertEquals(0L, cancels(), "must not cancel original approval when another order reuses its key"),
            () -> assertTrue(activeProviderKeys.contains(original.request().getPaymentKey())),
            () -> assertEquals(0L, otherBalance),
            () -> assertSingleCredit(original, AMOUNT)
        );
    }

    @ParameterizedTest(name = "mismatched provider {0}")
    @ValueSource(strings = {"amount", "order", "key", "status"})
    void invalidGatewayResponseMustNotCreditPoints(String mismatch) {
        Order order = prepare(1, AMOUNT);
        String returnedKey = mismatch.equals("key") ? "wrong-key" : order.request().getPaymentKey();
        String returnedOrder = mismatch.equals("order") ? "wrong-order" : order.request().getOrderId();
        int returnedAmount = mismatch.equals("amount") ? AMOUNT + 1 : AMOUNT;
        String status = mismatch.equals("status") ? "CANCELED" : "DONE";
        when(gateway.confirm(any())).thenReturn(new TossConfirmResponse(returnedKey, returnedOrder, returnedAmount, status));
        Outcome result = confirmOnce(order);
        long balance = wallets.findById(1L).orElseThrow().getAvailableBalance();
        PaymentStatus internalStatus = payments.findById(order.paymentId()).orElseThrow().getPaymentStatus();
        System.out.printf("EXTENDED provider-response mismatch=%s accepted=%s ledgerRows=%d balance=%d internalStatus=%s%n",
            mismatch, result.ok(), ledger.count(), balance, internalStatus);
        assertAll(
            () -> assertFalse(result.ok(), "inconsistent provider response must not be accepted"),
            () -> assertEquals(0L, ledger.count()),
            () -> assertEquals(0L, balance),
            () -> assertNotEquals(PaymentStatus.APPROVED, internalStatus)
        );
    }

    @Test
    void lostGatewayApprovalResponseMustLeaveRecoverableState() {
        Order order = prepare(1, AMOUNT);
        Set<String> externalActive = ConcurrentHashMap.newKeySet();
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            TossConfirmRequest req = invocation.getArgument(0);
            if (externalActive.add(req.getPaymentKey())) {
                throw new IllegalStateException("simulated provider approved but response was lost");
            }
            throw new IllegalStateException("simulated provider reports already approved");
        });
        when(gateway.cancel(anyString(), anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            externalActive.remove(key);
            return new TossCancelResponse(key, "CANCELED");
        });
        Outcome first = confirmOnce(order);
        Outcome second = confirmOnce(order);
        Payment persisted = payments.findById(order.paymentId()).orElseThrow();
        long balance = wallets.findById(1L).orElseThrow().getAvailableBalance();
        boolean unresolved = externalActive.contains(order.request().getPaymentKey())
            && persisted.getPaymentStatus() == PaymentStatus.READY && persisted.getFailReason() == null;
        System.out.printf("EXTENDED lost-response firstSuccess=%s retrySuccess=%s providerCalls=%d activeProviderApprovals=%d cancelCalls=%d internalStatus=%s ledgerRows=%d balance=%d recoverableRecord=%s%n",
            first.ok(), second.ok(), approvals(), externalActive.size(), cancels(), persisted.getPaymentStatus(),
            ledger.count(), balance, !unresolved);
        assertAll(
            () -> assertFalse(unresolved, "unmatched external approval must be reconciled, canceled or durably flagged for recovery"),
            () -> assertEquals(PaymentStatus.RECONCILIATION_REQUIRED, persisted.getPaymentStatus()),
            () -> assertEquals(order.request().getPaymentKey(), persisted.getPaymentKey()),
            () -> assertEquals(1L, approvals(), "no blind second approval"),
            () -> assertTrue(balance == 0L || balance == AMOUNT, "must not double credit")
        );
    }

    @Test
    void failedCancellationMustNotLeaveExternalApprovalWithoutRecoveryRecord() {
        Order order = prepare(1, 12_000);
        Set<String> externalActive = ConcurrentHashMap.newKeySet();
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            TossConfirmRequest request = invocation.getArgument(0);
            externalActive.add(request.getPaymentKey());
            return successfulGatewayResponse(request);
        });
        when(gateway.cancel(anyString(), anyString())).thenThrow(new IllegalStateException("simulated cancellation failure"));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE point_transactions ADD CONSTRAINT resume_reject_12000 CHECK (amount <> 12000)");
        try {
            Outcome outcome = confirmOnce(order);
            Payment persisted = payments.findById(order.paymentId()).orElseThrow();
            long balance = wallets.findById(1L).orElseThrow().getAvailableBalance();
            boolean unresolved = externalActive.contains(order.request().getPaymentKey())
                && persisted.getPaymentStatus() == PaymentStatus.READY && persisted.getFailReason() == null;
            System.out.printf("EXTENDED cancellation-failure successful=%s providerCalls=%d cancelCalls=%d activeProviderApprovals=%d internalStatus=%s ledgerRows=%d balance=%d recoverableRecord=%s%n",
                outcome.ok(), approvals(), cancels(), externalActive.size(), persisted.getPaymentStatus(),
                ledger.count(), balance, !unresolved);
            assertAll(
                () -> assertFalse(outcome.ok()),
                () -> assertEquals(1L, approvals()),
                () -> assertEquals(1L, cancels()),
                () -> assertEquals(0L, ledger.count()),
                () -> assertEquals(0L, balance),
                () -> assertFalse(unresolved, "failed compensation must leave a durable recovery record"),
                () -> assertEquals(PaymentStatus.CANCELLATION_REQUIRED, persisted.getPaymentStatus()),
                () -> assertEquals(order.request().getPaymentKey(), persisted.getPaymentKey())
            );
        } finally {
            jdbc.execute("ALTER TABLE point_transactions DROP CHECK resume_reject_12000");
        }
    }


    @Test
    void lostApprovedResponseCanBeReconciledWithoutSecondApproval() {
        Order order = prepare(1, AMOUNT);
        when(gateway.confirm(any())).thenThrow(new IllegalStateException("provider approved but response lost"));
        when(gateway.getPayment(order.request().getPaymentKey())).thenReturn(new TossConfirmResponse(
                order.request().getPaymentKey(), order.request().getOrderId(), AMOUNT, "DONE"));
        assertFalse(confirmOnce(order).ok());
        Payment pending = payments.findById(order.paymentId()).orElseThrow();
        assertEquals(PaymentStatus.RECONCILIATION_REQUIRED, pending.getPaymentStatus());
        assertEquals(order.request().getPaymentKey(), pending.getPaymentKey());
        assertEquals(0L, ledger.count());
        assertTrue(confirmOnce(order).ok());
        assertTrue(confirmOnce(order).ok());
        assertSingleCredit(order, AMOUNT);
        assertEquals(1L, approvals());
        assertEquals(0L, cancels());
        verify(gateway, times(1)).getPayment(order.request().getPaymentKey());
        System.out.printf("RECOVERY lost-response-reconciled requests=3 approvals=%d lookups=1 ledgerRows=%d balance=%d status=APPROVED%n",
                approvals(), ledger.count(), wallets.findById(1L).orElseThrow().getAvailableBalance());
    }

    @Test
    void failedCancellationCanBeRetriedUsingProviderLookup() {
        Order order = prepare(1, 12_000);
        Set<String> externalActive = ConcurrentHashMap.newKeySet();
        when(gateway.confirm(any())).thenAnswer(invocation -> {
            TossConfirmRequest req = invocation.getArgument(0);
            externalActive.add(req.getPaymentKey());
            return successfulGatewayResponse(req);
        });
        when(gateway.cancel(anyString(), anyString()))
                .thenThrow(new IllegalStateException("first cancel failed"))
                .thenAnswer(invocation -> {
                    String key = invocation.getArgument(0);
                    externalActive.remove(key);
                    return new TossCancelResponse(key, "CANCELED");
                });
        when(gateway.getPayment(order.request().getPaymentKey())).thenReturn(new TossConfirmResponse(
                order.request().getPaymentKey(), order.request().getOrderId(), 12_000, "DONE"));
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("ALTER TABLE point_transactions ADD CONSTRAINT resume_reject_12000 CHECK (amount <> 12000)");
        try {
            assertFalse(confirmOnce(order).ok());
            assertEquals(PaymentStatus.CANCELLATION_REQUIRED, payments.findById(order.paymentId()).orElseThrow().getPaymentStatus());
            assertEquals(1, externalActive.size());
            assertEquals(PaymentStatus.READY, service.reconcilePending(order.userId(), order.request().getOrderId()));
            assertTrue(externalActive.isEmpty());
            assertEquals(1L, approvals());
            assertEquals(2L, cancels());
            assertEquals(0L, ledger.count());
            assertEquals(0L, wallets.findById(1L).orElseThrow().getAvailableBalance());
            verify(gateway, times(1)).getPayment(order.request().getPaymentKey());
            System.out.printf("RECOVERY retry-cancel approvals=%d cancelCalls=%d activeProviderApprovals=%d ledgerRows=%d balance=0 status=READY%n",
                    approvals(), cancels(), externalActive.size(), ledger.count());
        } finally {
            jdbc.execute("ALTER TABLE point_transactions DROP CHECK resume_reject_12000");
        }
    }

    @Test
    void staleProcessingCanRecoverAfterInterruptedProcess() {
        Order order = prepare(1, AMOUNT);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("UPDATE payments SET payment_status='PROCESSING', payment_key=?, processing_started_at=DATE_SUB(NOW(), INTERVAL 3 MINUTE) WHERE id=?",
                order.request().getPaymentKey(), order.paymentId());
        when(gateway.getPayment(order.request().getPaymentKey())).thenReturn(new TossConfirmResponse(
                order.request().getPaymentKey(), order.request().getOrderId(), AMOUNT, "DONE"));
        assertTrue(confirmOnce(order).ok());
        assertSingleCredit(order, AMOUNT);
        assertEquals(0L, approvals());
        verify(gateway, times(1)).getPayment(order.request().getPaymentKey());
        System.out.printf("RECOVERY stale-processing approvals=%d lookups=1 ledgerRows=%d balance=%d status=APPROVED%n",
                approvals(), ledger.count(), wallets.findById(1L).orElseThrow().getAvailableBalance());
    }

    @Test
    void concurrentFirstWalletCreationKeepsEveryOrder() throws Exception {
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 10; i++) orders.add(prepareAnotherOrder(1, AMOUNT));
        simulateNormalGateway();
        List<Outcome> outcomes = releaseTogether(orders, 10);
        assertEquals(10L, outcomes.stream().filter(Outcome::ok).count());
        assertEquals(10L, approvals());
        assertEquals(10L, ledger.count());
        assertEquals(100_000L, wallets.findById(1L).orElseThrow().getAvailableBalance());
        assertEquals(0L, cancels());
        System.out.printf("RECOVERY first-wallet-creation requests=10 approvals=%d ledgerRows=%d walletCount=%d balance=%d%n",
                approvals(), ledger.count(), wallets.count(), wallets.findById(1L).orElseThrow().getAvailableBalance());
    }
}
