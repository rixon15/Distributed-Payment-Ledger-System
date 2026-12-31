CREATE TABLE outbox_events
(
    id           UUID                     PRIMARY KEY,
    aggregate_id VARCHAR(255)             NOT NULL,
    event_type   VARCHAR(255)             NOT NULL,
    payload      JSONB                    NOT NULL,
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE payments
(
    id                      UUID                        PRIMARY KEY,
    user_id                 UUID                        NOT NULL,
    receiver_id             UUID,
    type                    VARCHAR(255)                NOT NULL,
    idempotency_key         VARCHAR(255)                NOT NULL,
    request_fingerprint     VARCHAR(64)                 NOT NULL,
    amount                  DECIMAL(19, 4)              NOT NULL,
    currency                VARCHAR(3)                  NOT NULL,
    status                  VARCHAR(255)                NOT NULL,
    bank_step_started       BOOLEAN                     NOT NULL DEFAULT FALSE,
    external_transaction_id VARCHAR(255),
    failure_reason          VARCHAR(255),
    error_message           VARCHAR(255),
    created_at              TIMESTAMP WITHOUT TIME ZONE NOT NULL,
    updated_at              TIMESTAMP WITHOUT TIME ZONE,
    version                 BIGINT
);

ALTER TABLE payments ADD CONSTRAINT uc_payments_user_id_idempotency_key UNIQUE (user_id, idempotency_key);

CREATE INDEX idx_payments_user_id_created_at ON payments (user_id, created_at);
CREATE INDEX idx_outbox_events_aggregate_id ON outbox_events (aggregate_id);