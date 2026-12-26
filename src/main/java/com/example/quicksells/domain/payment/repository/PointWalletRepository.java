package com.example.quicksells.domain.payment.repository;

import com.example.quicksells.domain.payment.entity.PointWallet;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface PointWalletRepository extends JpaRepository<PointWallet, Long> {
    @Modifying
    @Query(value = "INSERT INTO point_wallets (user_id, available_balance, version) VALUES (:userId, 0, 0) ON DUPLICATE KEY UPDATE user_id = user_id", nativeQuery = true)
    int ensureExists(@Param("userId") Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from PointWallet w where w.userId = :userId")
    Optional<PointWallet> findForUpdateByUserId(@Param("userId") Long userId);
}
