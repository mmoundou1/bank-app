package com.moundou.bank.notification;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Repository;

import java.util.UUID;

/**
 * Writes outbox rows to the {@code notification} table (Technical Design D5). State,
 * attempts and timestamps take their defaults: pending, 0, due now.
 *
 * Then rings the worker's bell (AlertQueued, MB-6, ADR-016), after the transaction that
 * wrote the row has committed, never before: rung earlier, the worker would look before
 * the row is visible to it, find nothing, and the alert would wait. If the transaction
 * rolls back, the row is gone and the bell never rings. Outside any transaction it rings
 * at once. Specified in OutboxSchedulerIT (scenarios 3 and 4).
 */
@Repository
class JdbcOutboxWriter implements OutboxWriter {

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    JdbcOutboxWriter(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Override
    public void enqueue(UUID transactionId, UUID recipientId, AlertKind kind) {
        jdbc.sql("""
                INSERT INTO notification (notification_id, transaction_id, recipient_id, kind)
                VALUES (:id, :transactionId, :recipientId, :kind)""")
                .param("id", UUID.randomUUID())
                .param("transactionId", transactionId)
                .param("recipientId", recipientId)
                .param("kind", kind.name().toLowerCase())
                .update();
        ringAfterCommit();
    }

    private void ringAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    events.publishEvent(new AlertQueued());
                }
            });
        } else {
            events.publishEvent(new AlertQueued());
        }
    }
}
