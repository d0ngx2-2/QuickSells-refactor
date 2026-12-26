package com.example.quicksells.domain.payment.service;

import com.example.quicksells.common.enums.ExceptionCode;
import com.example.quicksells.common.enums.PaymentStatus;
import com.example.quicksells.common.enums.PointTransactionType;
import com.example.quicksells.common.exception.CustomException;
import com.example.quicksells.domain.payment.entity.Payment;
import com.example.quicksells.domain.payment.entity.PointWallet;
import com.example.quicksells.domain.payment.model.TransactionReference;
import com.example.quicksells.domain.payment.model.request.PaymentConfirmRequest;
import com.example.quicksells.domain.payment.model.request.PaymentOrderCreateRequest;
import com.example.quicksells.domain.payment.model.response.PaymentConfirmResponse;
import com.example.quicksells.domain.payment.model.response.PaymentOrderCreateResponse;
import com.example.quicksells.domain.payment.repository.PaymentRepository;
import com.example.quicksells.domain.payment.toss.TossConfirmRequest;
import com.example.quicksells.domain.payment.toss.TossConfirmResponse;
import com.example.quicksells.domain.payment.toss.TossCancelResponse;
import com.example.quicksells.domain.payment.toss.TossPaymentsClient;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class PaymentService {
    private final PaymentRepository paymentRepository;
    private final PointLedgerService pointLedgerService;
    private final PointWalletService pointWalletService;
    private final TossPaymentsClient tossPaymentsClient;
    private final PlatformTransactionManager transactionManager;

    private enum Action { CLAIMED, WAIT, APPROVED, RECOVER }
    private record Claim(Action action, PaymentConfirmResponse response) {}

    @Transactional
    public PaymentOrderCreateResponse createOrder(Long userId, PaymentOrderCreateRequest request) {
        if (request.getAmount() == null || request.getAmount() < 10000)
            throw new CustomException(ExceptionCode.INVALID_CHARGE_AMOUNT);
        Payment payment = new Payment(userId, UUID.randomUUID().toString(), request.getAmount());
        paymentRepository.save(payment);
        return PaymentOrderCreateResponse.from(payment);
    }

    // Claim, external approval, and local finalization are intentionally separate.
    public PaymentConfirmResponse confirm(Long userId, PaymentConfirmRequest request) {
        String key = request.getPaymentKey();
        if (key == null || key.isBlank() || key.length() > 200)
            throw new CustomException(ExceptionCode.DUPLICATE_PAYMENT_KEY);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            Claim claim;
            try {
                claim = inTransaction(() -> claim(userId, request));
            } catch (DataIntegrityViolationException e) {
                // Concurrent orders competing for a globally unique payment key.
                throw new CustomException(ExceptionCode.DUPLICATE_PAYMENT_KEY);
            }
            switch (claim.action()) {
                case APPROVED: return claim.response();
                case CLAIMED: return executeApproval(userId, request);
                case RECOVER:
                    if (reconcilePending(userId, request.getOrderId()) == PaymentStatus.APPROVED) continue;
                    throw new CustomException(ExceptionCode.PAYMENT_RECONCILIATION_REQUIRED);
                case WAIT:
                    if (System.nanoTime() >= deadline)
                        throw new CustomException(ExceptionCode.LOCK_ACQUISITION_FAILED);
                    try { Thread.sleep(50); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new CustomException(ExceptionCode.LOCK_INTERRUPTED_ERROR);
                    }
            }
        }
    }

    private Claim claim(Long userId, PaymentConfirmRequest request) {
        Payment payment = lock(userId, request.getOrderId());
        if (!Objects.equals(payment.getAmount(), request.getAmount()))
            throw new CustomException(ExceptionCode.INVALID_PAYMENT_AMOUNT);
        if (payment.getPaymentStatus() != PaymentStatus.READY) {
            requireKey(payment, request.getPaymentKey());
            return switch (payment.getPaymentStatus()) {
                case APPROVED -> new Claim(Action.APPROVED, existingResponse(payment));
                case PROCESSING -> new Claim(stale(payment) ? Action.RECOVER : Action.WAIT, null);
                case RECONCILIATION_REQUIRED, CANCELLATION_REQUIRED -> new Claim(Action.RECOVER, null);
                default -> throw new CustomException(ExceptionCode.DUPLICATE_PAYMENT_KEY);
            };
        }
        if (paymentRepository.existsByPaymentKey(request.getPaymentKey()))
            throw new CustomException(ExceptionCode.DUPLICATE_PAYMENT_KEY);
        payment.markProcessing(request.getPaymentKey());
        paymentRepository.saveAndFlush(payment);
        return new Claim(Action.CLAIMED, null);
    }

    private PaymentConfirmResponse executeApproval(Long userId, PaymentConfirmRequest request) {
        TossConfirmResponse result;
        try {
            result = tossPaymentsClient.confirm(new TossConfirmRequest(
                    request.getPaymentKey(), request.getOrderId(), request.getAmount()));
        } catch (TossPaymentsClient.DefiniteRejectionException e) {
            inTransaction(() -> {
                Payment p = lock(userId, request.getOrderId());
                requireKey(p, request.getPaymentKey());
                if (p.getPaymentStatus() == PaymentStatus.PROCESSING)
                    p.markReadyForRetry("결제사 승인 거절 확인");
                return null;
            });
            throw new CustomException(ExceptionCode.TOSS_CONFIRM_FAILED);
        } catch (RuntimeException e) {
            markUncertain(userId, request, "승인 응답 확인 불가");
            throw new CustomException(ExceptionCode.PAYMENT_RECONCILIATION_REQUIRED);
        }
        if (!matches(result, request.getPaymentKey(), request.getOrderId(), request.getAmount())
                || !"DONE".equals(result.getStatus())) {
            markUncertain(userId, request, "승인 응답 정보 또는 상태 불일치");
            throw new CustomException(ExceptionCode.PAYMENT_RECONCILIATION_REQUIRED);
        }
        try {
            // execute() returns only after commit; even a commit-time failure reaches compensation.
            return inTransaction(() -> {
                Payment p = lock(userId, request.getOrderId());
                requireKey(p, request.getPaymentKey());
                if (p.getPaymentStatus() == PaymentStatus.APPROVED) return existingResponse(p);
                if (p.getPaymentStatus() != PaymentStatus.PROCESSING
                        && p.getPaymentStatus() != PaymentStatus.RECONCILIATION_REQUIRED)
                    throw new CustomException(ExceptionCode.PAYMENT_RECONCILIATION_REQUIRED);
                return finish(p);
            });
        } catch (RuntimeException e) {
            return compensateAfterInternalFailure(userId, request.getOrderId(), request.getPaymentKey(), e);
        }
    }

    private void markUncertain(Long userId, PaymentConfirmRequest request, String reason) {
        inTransaction(() -> {
            Payment p = lock(userId, request.getOrderId());
            requireKey(p, request.getPaymentKey());
            if (p.getPaymentStatus() == PaymentStatus.PROCESSING)
                p.markReconciliationRequired(reason);
            return null;
        });
    }

    private PaymentConfirmResponse finish(Payment p) {
        PointWallet wallet = pointLedgerService.creditWithWalletLock(p.getUserId(), p.getAmount().longValue(),
                PointTransactionType.CHARGE, TransactionReference.ofPayment(p.getId()));
        p.markAsApproved(p.getPaymentKey());
        paymentRepository.flush();
        return PaymentConfirmResponse.from(p, wallet);
    }

    private PaymentConfirmResponse compensateAfterInternalFailure(Long userId, String orderId, String key, RuntimeException error) {
        // If commit actually succeeded but acknowledgement was lost, never cancel that payment.
        PaymentConfirmResponse committed = inTransaction(() -> {
            Payment p = lock(userId, orderId);
            requireKey(p, key);
            if (p.getPaymentStatus() == PaymentStatus.APPROVED) return existingResponse(p);
            p.markCancellationRequired("승인 후 내부 저장 실패: " + error.getClass().getSimpleName());
            return null;
        });
        if (committed != null) return committed;
        PaymentStatus status = inTransaction(() -> {
            Payment p = lock(userId, orderId);
            if (p.getPaymentStatus() == PaymentStatus.READY) return PaymentStatus.READY;
            requireKey(p, key);
            if (p.getPaymentStatus() == PaymentStatus.CANCELLATION_REQUIRED) cancelAndRecord(p);
            return p.getPaymentStatus();
        });
        if (status != PaymentStatus.READY) throw new CustomException(ExceptionCode.TOSS_CANCEL_FAILED);
        throw error;
    }

    // Repeated attempts share the same external cancellation idempotency key.
    private void cancelAndRecord(Payment p) {
        try {
            TossCancelResponse r = tossPaymentsClient.cancel(p.getPaymentKey(), "내부 포인트 반영 실패로 인한 자동 취소");
            if (r != null && Objects.equals(p.getPaymentKey(), r.getPaymentKey()) && "CANCELED".equals(r.getStatus()))
                p.markReadyForRetry("결제사 전체 취소 확인");
            else p.markCancellationRequired("전체 취소 응답 확인 불가");
        } catch (RuntimeException e) {
            p.markCancellationRequired("결제 취소 응답 확인 불가");
        }
    }

    /**
     * Safe explicit recovery entry point, used by a repeat confirmation.
     * A scheduler/operations caller can use this later; this test branch does not deploy one.
     */
    public PaymentStatus reconcilePending(Long userId, String orderId) {
        AtomicReference<String> finishingKey = new AtomicReference<>();
        try {
            return inTransaction(() -> {
                Payment p = lock(userId, orderId);
                if (p.getPaymentStatus() == PaymentStatus.PROCESSING) {
                    if (!stale(p)) return PaymentStatus.PROCESSING;
                    p.markReconciliationRequired("처리 기한 초과: 승인 여부 확인 필요");
                }
                if (p.getPaymentStatus() != PaymentStatus.RECONCILIATION_REQUIRED
                        && p.getPaymentStatus() != PaymentStatus.CANCELLATION_REQUIRED) return p.getPaymentStatus();
                TossConfirmResponse r;
                try { r = tossPaymentsClient.getPayment(p.getPaymentKey()); }
                catch (RuntimeException e) { return p.getPaymentStatus(); }
                if (!matches(r, p.getPaymentKey(), p.getOrderId(), p.getAmount())) return p.getPaymentStatus();
                String status = r.getStatus();
                if ("CANCELED".equals(status) || "ABORTED".equals(status) || "EXPIRED".equals(status)) {
                    p.markReadyForRetry("결제사 미승인 또는 전체 취소 확인");
                } else if ("DONE".equals(status)) {
                    if (p.getPaymentStatus() == PaymentStatus.CANCELLATION_REQUIRED) cancelAndRecord(p);
                    else {
                        finishingKey.set(p.getPaymentKey());
                        finish(p);
                    }
                }
                return p.getPaymentStatus();
            });
        } catch (RuntimeException e) {
            if (finishingKey.get() != null) {
                compensateAfterInternalFailure(userId, orderId, finishingKey.get(), e);
                return PaymentStatus.APPROVED;
            }
            throw e;
        }
    }

    private boolean stale(Payment p) {
        return p.getProcessingStartedAt() == null
                || p.getProcessingStartedAt().isBefore(LocalDateTime.now().minusMinutes(2));
    }

    private boolean matches(TossConfirmResponse r, String key, String orderId, Integer amount) {
        return r != null && Objects.equals(key, r.getPaymentKey())
                && Objects.equals(orderId, r.getOrderId()) && Objects.equals(amount, r.getTotalAmount());
    }

    private Payment lock(Long userId, String orderId) {
        return paymentRepository.findForUpdateByOrderIdAndUserId(orderId, userId)
                .orElseThrow(() -> new CustomException(ExceptionCode.NOT_FOUND_PAYMENT));
    }

    private void requireKey(Payment p, String key) {
        if (!Objects.equals(p.getPaymentKey(), key))
            throw new CustomException(ExceptionCode.DUPLICATE_PAYMENT_KEY);
    }

    private PaymentConfirmResponse existingResponse(Payment p) {
        return PaymentConfirmResponse.from(p, pointWalletService.getOrCreate(p.getUserId()));
    }

    private <T> T inTransaction(Supplier<T> work) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx.execute(status -> work.get());
    }
}
