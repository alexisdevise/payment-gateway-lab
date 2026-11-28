package com.alexis.payment.adapter.out.persistence;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface PaymentTransactionJpaRepository extends JpaRepository<PaymentTransactionEntity, UUID> {

    Optional<PaymentTransactionEntity> findByMerchantIdAndIdempotencyKey(String merchantId, String idempotencyKey);

    Optional<PaymentTransactionEntity> findByIdAndMerchantId(UUID id, String merchantId);

    /** Same predicate as the partial index ix_payment_unresolved (V2), so PostgreSQL can scan it by updated_at. */
    @Query("""
            select p from PaymentTransactionEntity p
            where (p.status = 'INITIATED' or p.pendingOpType is not null)
              and p.updatedAt > :updatedFrom and p.updatedAt <= :updatedBefore
            order by p.updatedAt asc, p.id asc
            """)
    List<PaymentTransactionEntity> findUnresolved(@Param("updatedFrom") Instant updatedFrom,
                                                  @Param("updatedBefore") Instant updatedBefore, Limit limit);
}
