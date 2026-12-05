CREATE TABLE IF NOT EXISTS tenant (
    id VARCHAR(32) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS payment (
    tenant_id VARCHAR(32) NOT NULL REFERENCES tenant(id),
    payment_id VARCHAR(96) NOT NULL,
    amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    currency CHAR(3) NOT NULL,
    state VARCHAR(8) NOT NULL CHECK (state IN ('PENDING', 'PAID')),
    PRIMARY KEY (tenant_id, payment_id)
);

CREATE TABLE IF NOT EXISTS receipt (
    tenant_id VARCHAR(32) NOT NULL,
    event_id VARCHAR(96) NOT NULL,
    payment_id VARCHAR(96) NOT NULL,
    PRIMARY KEY (tenant_id, event_id),
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payment(tenant_id, payment_id)
);

CREATE TABLE IF NOT EXISTS benefit_access (
    tenant_id VARCHAR(32) NOT NULL,
    payment_id VARCHAR(96) NOT NULL,
    PRIMARY KEY (tenant_id, payment_id),
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payment(tenant_id, payment_id)
);
