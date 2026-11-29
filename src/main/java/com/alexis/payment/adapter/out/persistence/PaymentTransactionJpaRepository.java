package com.alexis.payment.adapter.out.persistence;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface PaymentTransactionJpaRepository extends JpaRepository<PaymentTransactionEntity, UUID> {

    Optional<PaymentTransactionEntity> findByMerchantIdAndIdempotencyKey(String merchantId, String idempotencyKey);

    Optional<PaymentTransactionEntity> findByIdAndMerchantId(UUID id, String merchantId);

    /**
     * Same unresolved predicate as the partial index ix_payment_unresolved (V2). Payments the job deferred
     * ({@code next_lookup_at} in the future) are left out; the others come back by the date they became due (the
     * deferral date, or updated_at), so deferred payments queue behind the ones never looked at.
     */
    @Query("""
            select p from PaymentTransactionEntity p
            where (p.status = 'INITIATED' or p.pendingOpType is not null)
              and p.updatedAt > :updatedFrom and p.updatedAt <= :updatedBefore
              and (p.nextLookupAt is null or p.nextLookupAt <= :dueAt)
            order by coalesce(p.nextLookupAt, p.updatedAt) asc, p.id asc
            """)
    List<PaymentTransactionEntity> findUnresolved(@Param("updatedFrom") Instant updatedFrom,
                                                  @Param("updatedBefore") Instant updatedBefore,
                                                  @Param("dueAt") Instant dueAt, Limit limit);

    /** Unresolved payments whose first PSP attempt is not after {@code firstAttemptBefore}, deferred ones included. */
    @Query("""
            select count(p) from PaymentTransactionEntity p
            where (p.status = 'INITIATED' and p.createdAt <= :firstAttemptBefore)
               or (p.pendingOpType is not null and p.pendingOpStartedAt <= :firstAttemptBefore)
            """)
    long countStale(@Param("firstAttemptBefore") Instant firstAttemptBefore);

    /**
     * Native on purpose: a plain UPDATE of the job column only, no version bump, no updated_at change (an entity
     * save would bump the optimistic-lock version and make a concurrent client retry fail).
     */
    @Modifying
    @Query(value = "update payment_transaction set next_lookup_at = :nextLookupAt where id = :id", nativeQuery = true)
    int deferLookup(@Param("id") UUID id, @Param("nextLookupAt") Instant nextLookupAt);
}
