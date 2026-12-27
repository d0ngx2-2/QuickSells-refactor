package com.example.quicksells.domain.payment.validation;

import com.example.quicksells.common.enums.PaymentStatus;
import com.example.quicksells.common.scheduler.PaymentCleanupScheduler;
import com.example.quicksells.domain.payment.entity.Payment;
import com.example.quicksells.domain.payment.entity.PointWallet;
import com.example.quicksells.domain.payment.repository.*;
import com.example.quicksells.domain.payment.model.request.PaymentConfirmRequest;
import com.example.quicksells.domain.payment.service.PaymentService;
import com.example.quicksells.domain.payment.toss.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.LongStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = PaymentCleanupValidationTest.Config.class)
class PaymentCleanupValidationTest {
    @Configuration
    @Import({PaymentConcurrencyValidationTest.TestConfig.class, PaymentCleanupScheduler.class})
    static class Config {}
    @Autowired PaymentCleanupScheduler scheduler;
    @Autowired PaymentRepository payments;
    @Autowired PointWalletRepository wallets;
    @Autowired PointTransactionRepository ledger;
    @Autowired PaymentService service;
    @Autowired TossPaymentsClient gateway;
    @Autowired PlatformTransactionManager tm;
    @Autowired DataSource dataSource;
    JdbcTemplate jdbc;
    static final int AMOUNT=10000;
    record Order(Long user, Long id, String order, String key) {
        PaymentConfirmRequest request() { return new PaymentConfirmRequest(key,order,AMOUNT); }
    }

    @BeforeEach void resetDb() {
        jdbc=new JdbcTemplate(dataSource);
        reset(gateway);
        ledger.deleteAllInBatch(); payments.deleteAllInBatch(); wallets.deleteAllInBatch();
    }
    Order prepare(long user, LocalDateTime created, PaymentStatus status) {
        String order="cleanup-"+UUID.randomUUID();
        var p=payments.saveAndFlush(new Payment(user,order,AMOUNT));
        jdbc.update("UPDATE payments SET created_at=?, payment_status=? WHERE id=?",Timestamp.valueOf(created),status.name(),p.getId());
        return new Order(user,p.getId(),order,"fake-"+order);
    }
    Order withWallet(long user) {
        wallets.saveAndFlush(new PointWallet(user));
        return prepare(user,LocalDateTime.now().minusMinutes(45),PaymentStatus.READY);
    }
    Payment row(Order o) { return payments.findById(o.id()).orElseThrow(); }
    long count(PaymentStatus status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM payments WHERE payment_status=?",Long.class,status.name());
    }
    void gatewaySucceeds() {
        when(gateway.confirm(any())).thenAnswer(i -> {
            TossConfirmRequest r=i.getArgument(0);
            return new TossConfirmResponse(r.getPaymentKey(),r.getOrderId(),r.getAmount(),"DONE");
        });
    }

    @Test void eligibleOnlyAndPreserveStatuses() {
        var now=LocalDateTime.now();
        var old=prepare(1,now.minusMinutes(31),PaymentStatus.READY);
        var young=prepare(2,now.minusMinutes(29),PaymentStatus.READY);
        var kept=new LinkedHashMap<Order,PaymentStatus>();
        for(var status: PaymentStatus.values()){
            if(status!=PaymentStatus.READY) kept.put(prepare(10+status.ordinal(),now.minusHours(2),status),status);
        }
        scheduler.cleanupOldReadyPayments();
        assertEquals(PaymentStatus.FAILED,row(old).getPaymentStatus());
        assertNotNull(row(old).getFailReason());
        assertEquals(PaymentStatus.READY,row(young).getPaymentStatus());
        kept.forEach((o,s)->assertEquals(s,row(o).getPaymentStatus()));
        assertEquals(7L,payments.count());
        assertEquals(0L,ledger.count()); verifyNoInteractions(gateway);
        System.out.println("CLEANUP_ELIGIBILITY expiredReady=1 changed=1 youngerReady=1 preserved=1 nonReady=5 preservedNonReady=5 rowsBefore=7 rowsAfter=7");
    }
    @Test void orderedLimitAndRepeatedBatches() {
        var base=LocalDateTime.now().minusHours(3);
        var orders=new ArrayList<Order>();
        for(int i=0;i<450;i++) orders.add(prepare(i+1,base.plusSeconds(i),PaymentStatus.READY));
        scheduler.cleanupOldReadyPayments();
        assertEquals(200L,count(PaymentStatus.FAILED)); assertEquals(250L,count(PaymentStatus.READY));
        for(int i=0;i<450;i++) assertEquals(i<200?PaymentStatus.FAILED:PaymentStatus.READY,row(orders.get(i)).getPaymentStatus(),"oldest-first index "+i);
        scheduler.cleanupOldReadyPayments(); assertEquals(400L,count(PaymentStatus.FAILED)); assertEquals(50L,count(PaymentStatus.READY));
        scheduler.cleanupOldReadyPayments(); assertEquals(450L,count(PaymentStatus.FAILED)); assertEquals(0L,count(PaymentStatus.READY));
        scheduler.cleanupOldReadyPayments(); assertEquals(450L,count(PaymentStatus.FAILED));
        assertEquals(450L,payments.count()); assertEquals(0L,ledger.count()); verifyNoInteractions(gateway);
        System.out.println("CLEANUP_BATCH expiredReady=450 run1=200 run2=200 run3=50 run4=0 oldestFirst=true rowsBefore=450 rowsAfter=450");
    }
    @Test void approvedPaymentAndLedgerRemainIntact() {
        var o=withWallet(1);
        gatewaySucceeds();
        service.confirm(o.user(),o.request());
        var approvedAt=row(o).getApprovedAt();
        scheduler.cleanupOldReadyPayments();
        var p=row(o);
        assertEquals(PaymentStatus.APPROVED,p.getPaymentStatus());
        assertEquals(o.key(),p.getPaymentKey()); assertEquals(approvedAt,p.getApprovedAt());
        assertEquals(1L,ledger.count()); assertEquals(10000L,wallets.findById(o.user()).orElseThrow().getAvailableBalance());
        assertEquals(1L,payments.count());
        verify(gateway,times(1)).confirm(any()); verify(gateway,never()).cancel(anyString(),anyString());
        System.out.println("CLEANUP_APPROVED approvals=1 ledgerRows=1 balance=10000 status=APPROVED rowsAfter=1");
    }
    @Test void approvalInFlightIsNotExpired() throws Exception {
        var o=withWallet(1);
        var abandoned=prepare(2,LocalDateTime.now().minusHours(1),PaymentStatus.READY);
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        when(gateway.confirm(any())).thenAnswer(i -> {
            entered.countDown();
            assertTrue(release.await(10,TimeUnit.SECONDS),"release gateway");
            TossConfirmRequest r=i.getArgument(0);
            return new TossConfirmResponse(r.getPaymentKey(),r.getOrderId(),r.getAmount(),"DONE");
        });
        var pool=Executors.newSingleThreadExecutor();
        try {
            var f=pool.submit(()->service.confirm(o.user(),o.request()));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            assertEquals(PaymentStatus.PROCESSING,row(o).getPaymentStatus());
            scheduler.cleanupOldReadyPayments();
            assertEquals(PaymentStatus.PROCESSING,row(o).getPaymentStatus());
            assertEquals(PaymentStatus.FAILED,row(abandoned).getPaymentStatus());
            release.countDown(); f.get(15,TimeUnit.SECONDS);
            assertEquals(PaymentStatus.APPROVED,row(o).getPaymentStatus());
            assertEquals(1L,ledger.count()); assertEquals(10000L,wallets.findById(o.user()).orElseThrow().getAvailableBalance());
            verify(gateway,times(1)).confirm(any()); verify(gateway,never()).cancel(anyString(),anyString());
            System.out.println("CLEANUP_IN_FLIGHT expiredReady=1 cleaned=1 processingPreserved=1 approvals=1 ledgerRows=1 balance=10000");
        } finally {release.countDown();pool.shutdownNow();}
    }
    @Test void cleanupFirstRejectsLateConfirmation() {
        var o=withWallet(1);
        scheduler.cleanupOldReadyPayments();
        assertThrows(RuntimeException.class,()->service.confirm(o.user(),o.request()));
        assertEquals(PaymentStatus.FAILED,row(o).getPaymentStatus());
        assertEquals(0L,ledger.count()); assertEquals(0L,wallets.findById(o.user()).orElseThrow().getAvailableBalance());
        verifyNoInteractions(gateway);
        System.out.println("CLEANUP_FIRST expiredReady=1 status=FAILED lateApprovalCalls=0 ledgerRows=0 balance=0");
    }
    @Test void staleReadMustNotOverwriteClaim() throws Exception {
        var o=withWallet(1);
        var pool=Executors.newSingleThreadExecutor();
        var future=new java.util.concurrent.atomic.AtomicReference<Future<?>>();
        try {
            new TransactionTemplate(tm).executeWithoutResult(tx->{
                var locked=payments.findForUpdateByOrderIdAndUserId(o.order(),o.user()).orElseThrow();
                future.set(pool.submit(()->scheduler.cleanupOldReadyPayments()));
                // Same-DB MySQL process list demonstrates that the cleaner reached an UPDATE
                // and is blocked by this transaction's row lock before state changes.
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
                boolean waiting=false;
                while(System.nanoTime()<deadline){
                    Number active=jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE DB=DATABASE() AND ID<>CONNECTION_ID() AND LOWER(COALESCE(INFO,'')) LIKE '%update payments%'",Long.class);
                    if(active!=null && active.longValue()>0){waiting=true;break;}
                    try {Thread.sleep(50);} catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
                }
                assertTrue(waiting,"cleanup UPDATE did not reach locked row");
                locked.markProcessing(o.key());
                payments.saveAndFlush(locked);
            });
            future.get().get(20,TimeUnit.SECONDS);
            var p=row(o);
            System.out.printf("CLEANUP_LOCK_RACE finalStatus=%s claimedKeyPreserved=%s expected=PROCESSING%n",p.getPaymentStatus(),Objects.equals(o.key(),p.getPaymentKey()));
            assertEquals(PaymentStatus.PROCESSING,p.getPaymentStatus());
            assertEquals(o.key(),p.getPaymentKey());
            assertEquals(1L,payments.count()); assertEquals(0L,ledger.count()); verifyNoInteractions(gateway);
        } finally {pool.shutdownNow();}
    }
}
