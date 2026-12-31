-- An invalidation fence only. Existing histories have implicit revision zero.
-- No usage records or identifiers of individual Runs are copied here.
CREATE TABLE account_usage_revisions (
    account_id INT NOT NULL,
    tenant_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY (account_id, tenant_id),
    FOREIGN KEY (account_id) REFERENCES accounts(id) ON DELETE CASCADE
) ENGINE=InnoDB;
