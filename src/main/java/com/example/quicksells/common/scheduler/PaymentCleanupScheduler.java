package com.example.quicksells.common.scheduler;

import com.example.quicksells.common.enums.PaymentStatus;
import com.example.quicksells.domain.payment.entity.Payment;
import com.example.quicksells.domain.payment.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentCleanupScheduler {
    private final PaymentRepository paymentRepository;

    /**
     * Every five minutes, inspect at most 200 oldest READY payments older than
     * thirty minutes. Keep the original payment record.
     * Recheck eligibility in the database UPDATE so a concurrently claimed
     * or approved payment is never overwritten with stale entity values.
     */
    @Transactional
    @Scheduled(cron = "0 */5 * * * *")
    public void cleanupOldReadyPayments() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(30);
        List<Payment> targets = paymentRepository
                .findTop200ByPaymentStatusAndCreatedAtBeforeOrderByCreatedAtAsc(PaymentStatus.READY, cutoff);
        if (targets.isEmpty()) return;
        List<Long> ids = targets.stream().map(Payment::getId).toList();
        int changed = paymentRepository.expireStillReadyPayments(ids, PaymentStatus.READY,
                PaymentStatus.FAILED, cutoff, "준비 시간이 초과되었습니다.(사용자 포기 결제 흐름)");
        log.info("[PaymentCleanup] candidates={} expired={} skipped={}", ids.size(), changed, ids.size() - changed);
    }
}
