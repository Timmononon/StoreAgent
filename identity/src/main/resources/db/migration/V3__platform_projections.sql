-- Rebuildable views of terminal facts. The source of truth remains in PostgreSQL.
CREATE TABLE account_notifications (
    delivery_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id INT NOT NULL,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        CHECK (event_type IN ('document.published', 'document.failed')),
    document_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    read_at DATETIME(6),
    FOREIGN KEY (account_id) REFERENCES accounts(id),
    UNIQUE KEY uq_notification_event (account_id, tenant_id, event_id),
    INDEX ix_notification_inbox (account_id, tenant_id, delivery_id),
    INDEX ix_notification_unread (account_id, tenant_id, read_at)
) ENGINE=InnoDB;

CREATE TABLE account_run_usage (
    tenant_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    account_id INT NOT NULL,
    run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
        CHECK (status IN ('completed', 'failed', 'cancelled')),
    usage_day DATE NOT NULL,
    recorded_at DATETIME(6) NOT NULL,
    PRIMARY KEY (account_id, tenant_id, run_id),
    FOREIGN KEY (account_id) REFERENCES accounts(id),
    INDEX ix_usage_by_day (account_id, tenant_id, usage_day, status),
    INDEX ix_usage_latest (account_id, tenant_id, recorded_at)
) ENGINE=InnoDB;
