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
    approved                BOOLEAN                     NOT NULL DEFAULT FALSE,
    status                  VARCHAR(255)                NOT NULL,
    bank_step_started       BOOLEAN                     NOT NULL DEFAULT FALSE,
    external_transaction_id VARCHAR(255),
    failure_reason          VARCHAR(255),
    error_message           VARCHAR(255),
    review_reason           VARCHAR(255),
    risk_cleared            BOOLEAN                     NOT NULL DEFAULT FALSE,
    reserve_requested       BOOLEAN                     NOT NULL DEFAULT FALSE,
    recovery_attempts       INTEGER                     NOT NULL DEFAULT 0,
    next_recovery_at        TIMESTAMP WITHOUT TIME ZONE,
    handed_back_at          TIMESTAMP WITHOUT TIME ZONE,
    created_at              TIMESTAMP WITHOUT TIME ZONE NOT NULL,
    updated_at              TIMESTAMP WITHOUT TIME ZONE,
    version                 BIGINT,
    CONSTRAINT ck_payments_review_reason CHECK ((status = 'MANUAL_REVIEW') = (review_reason IS NOT NULL))
);

CREATE TABLE payment_reviews
(
    id             UUID                     PRIMARY KEY,
    payment_id     UUID                     NOT NULL REFERENCES payments (id),
    operator       VARCHAR(255)             NOT NULL,
    action         VARCHAR(255)             NOT NULL,
    reason         VARCHAR(255)             NOT NULL,
    note           TEXT                     NOT NULL,
    bank_reference VARCHAR(255),
    status_before  VARCHAR(255)             NOT NULL,
    status_after   VARCHAR(255)             NOT NULL,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL
);

-- What the user signed for each payment, kept as evidence
CREATE TABLE payment_signatures
(
    id              UUID                     PRIMARY KEY,
    payment_id      UUID                     NOT NULL UNIQUE REFERENCES payments (id),
    target_uri      TEXT                     NOT NULL,
    body            BYTEA                    NOT NULL,
    signature_input TEXT                     NOT NULL,
    signature       TEXT                     NOT NULL,
    public_key      TEXT                     NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL
);

-- Against mistakes, not against an attacker: whoever owns the table can also drop the trigger
CREATE FUNCTION refuse_change() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'Rows of % must not be changed or deleted', TG_TABLE_NAME;
END;
$$;

CREATE TRIGGER payment_signatures_insert_only
    BEFORE UPDATE OR DELETE ON payment_signatures
    FOR EACH ROW EXECUTE FUNCTION refuse_change();

CREATE INDEX idx_payment_reviews_payment_id ON payment_reviews (payment_id);

ALTER TABLE payments ADD CONSTRAINT uc_payments_user_id_idempotency_key UNIQUE (user_id, idempotency_key);

CREATE INDEX idx_payments_user_id_created_at ON payments (user_id, created_at);
-- Few payments are unfinished, and recovery looks for them every minute
CREATE INDEX idx_payments_unfinished ON payments (created_at)
    WHERE status IN ('PENDING', 'RECOVERING', 'AUTHORIZED', 'MANUAL_REVIEW');
CREATE INDEX idx_outbox_events_aggregate_id ON outbox_events (aggregate_id);