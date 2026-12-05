package com.moundou.bank.notification;

/**
 * "A new alert is in the tray": published by JdbcOutboxWriter once the transaction that
 * wrote the alert has committed, never before (MB-6, ADR-016). OutboxScheduler hears it and
 * rings its Doorbell, so the worker visits now instead of polling the database.
 */
record AlertQueued() {
}
