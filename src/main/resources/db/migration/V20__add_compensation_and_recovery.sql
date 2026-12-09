ALTER TABLE durable_work DROP CONSTRAINT durable_work_kind_check;
ALTER TABLE durable_work ADD CONSTRAINT durable_work_kind_check
    CHECK (kind IN ('CHECKOUT', 'REFUND', 'INBOX', 'EXPIRE', 'RECONCILE'));
CREATE TABLE payment_refunds (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL UNIQUE REFERENCES payment_orders(id),
    operation_id uuid NOT NULL REFERENCES payment_attempts(id),
    provider_account varchar(100) NOT NULL,
    provider_intent_id varchar(200) NOT NULL,
    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR')),
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 50 AND 99999999),
    provider_key varchar(100) NOT NULL UNIQUE CHECK (provider_key = 'boka.refund.' || id::text),
    status varchar(20) NOT NULL DEFAULT 'REQUESTED' CHECK (status IN ('REQUESTED', 'UNKNOWN', 'PENDING', 'SUCCEEDED', 'MANUAL')),
    provider_refund_id varchar(200) UNIQUE,
    settlement_journal_id uuid UNIQUE REFERENCES gl_journals(id),
    effective_on date NOT NULL DEFAULT (clock_timestamp() AT TIME ZONE 'UTC')::date,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_error varchar(80),
    CHECK ((status = 'SUCCEEDED') = (settlement_journal_id IS NOT NULL))
);
CREATE FUNCTION guard_refund_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR (NEW.id, NEW.order_id, NEW.operation_id, NEW.provider_account, NEW.provider_intent_id,
        NEW.currency, NEW.amount_minor, NEW.provider_key, NEW.effective_on, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.order_id, OLD.operation_id, OLD.provider_account, OLD.provider_intent_id,
        OLD.currency, OLD.amount_minor, OLD.provider_key, OLD.effective_on, OLD.created_at)
       OR (OLD.provider_refund_id IS NOT NULL AND NEW.provider_refund_id IS DISTINCT FROM OLD.provider_refund_id)
       OR (OLD.status = 'SUCCEEDED' AND (NEW.status, NEW.settlement_journal_id)
           IS DISTINCT FROM (OLD.status, OLD.settlement_journal_id)) THEN
        RAISE EXCEPTION 'Refund identity and success are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payment_refund_immutable BEFORE UPDATE OR DELETE ON payment_refunds
    FOR EACH ROW EXECUTE FUNCTION guard_refund_evidence();
CREATE TRIGGER payment_refund_no_truncate BEFORE TRUNCATE ON payment_refunds
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION validate_compensation() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid; refund payment_refunds%ROWTYPE; order_row payment_orders%ROWTYPE;
BEGIN
    IF TG_TABLE_NAME = 'payment_orders' THEN
        SELECT * INTO refund FROM payment_refunds WHERE order_id = NEW.id;
        IF NOT FOUND THEN
            IF NEW.disposition IN ('REFUND_DUE', 'REFUNDED') THEN
                RAISE EXCEPTION 'Refund disposition requires a durable obligation' USING ERRCODE = '23514';
            END IF;
            RETURN NULL;
        END IF;
    ELSE SELECT * INTO refund FROM payment_refunds WHERE id = NEW.id;
    END IF;
    SELECT * INTO order_row FROM payment_orders WHERE id = refund.order_id;
    IF order_row.disposition NOT IN ('REFUND_DUE', 'REFUNDED') OR order_row.amount_minor <> refund.amount_minor
       OR order_row.currency <> refund.currency OR NOT EXISTS (
        SELECT 1 FROM payment_attempts a WHERE a.id = refund.operation_id AND a.order_id = refund.order_id
          AND a.status = 'SUCCEEDED' AND a.provider_intent_id = refund.provider_intent_id
          AND a.provider_account = refund.provider_account
    ) THEN RAISE EXCEPTION 'Refund must match its full captured payment' USING ERRCODE = '23514'; END IF;
    IF (order_row.disposition = 'REFUNDED') <> (refund.status = 'SUCCEEDED') THEN
        RAISE EXCEPTION 'Refund disposition must match verified settlement' USING ERRCODE = '23514';
    END IF;
    IF refund.status = 'SUCCEEDED' AND (
        refund.provider_refund_id IS NULL OR NOT EXISTS (
            SELECT 1 FROM gl_journals j WHERE j.id = refund.settlement_journal_id AND j.status = 'POSTED'
              AND j.operation_id = refund.id AND j.effect = 'payment.refunded' AND j.currency = refund.currency
              AND j.entity = 'BOKA_SANDBOX')
        OR (SELECT count(*) FROM gl_lines WHERE journal_id = refund.settlement_journal_id) <> 2
        OR NOT EXISTS (SELECT 1 FROM gl_lines l JOIN gl_accounts a ON a.id = l.account_id
            WHERE l.journal_id = refund.settlement_journal_id AND a.code = 'REFUND_PAYABLE' AND l.side = 'DEBIT' AND l.amount = refund.amount_minor)
        OR NOT EXISTS (SELECT 1 FROM gl_lines l JOIN gl_accounts a ON a.id = l.account_id
            WHERE l.journal_id = refund.settlement_journal_id AND a.code = 'PROVIDER_CLEARING' AND l.side = 'CREDIT' AND l.amount = refund.amount_minor)
    ) THEN RAISE EXCEPTION 'Refund settlement requires its exact posted journal' USING ERRCODE = '23514'; END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER payment_refund_valid AFTER INSERT OR UPDATE ON payment_refunds
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_compensation();
CREATE CONSTRAINT TRIGGER payment_compensation_valid AFTER INSERT OR UPDATE ON payment_orders
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_compensation();

CREATE TABLE payment_cases (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    source_work_id uuid NOT NULL UNIQUE REFERENCES durable_work(id),
    operation_id uuid REFERENCES payment_attempts(id),
    reason varchar(80) NOT NULL,
    opened_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX payment_cases_operation_idx ON payment_cases(operation_id);
CREATE TRIGGER payment_case_immutable BEFORE UPDATE OR DELETE ON payment_cases
    FOR EACH ROW EXECUTE FUNCTION guard_checkout_request();
CREATE TRIGGER payment_case_no_truncate BEFORE TRUNCATE ON payment_cases
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();
CREATE FUNCTION guard_period_pending_refunds() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = 'CLOSED' AND EXISTS (SELECT 1 FROM payment_refunds r
        WHERE NEW.entity = 'BOKA_SANDBOX' AND r.currency = NEW.currency
          AND r.effective_on >= NEW.starts_on AND r.effective_on < NEW.ends_on AND r.status <> 'SUCCEEDED') THEN
        RAISE EXCEPTION 'Unresolved refunds prevent period close' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_period_pending_refunds BEFORE UPDATE ON gl_periods
    FOR EACH ROW EXECUTE FUNCTION guard_period_pending_refunds();
