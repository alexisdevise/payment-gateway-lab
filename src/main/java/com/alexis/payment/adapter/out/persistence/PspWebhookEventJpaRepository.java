package com.alexis.payment.adapter.out.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface PspWebhookEventJpaRepository extends JpaRepository<PspWebhookEventEntity, UUID> {

    boolean existsByPspCodeAndEventId(String pspCode, String eventId);
}
