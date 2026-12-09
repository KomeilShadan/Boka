ALTER TABLE durable_work DROP CONSTRAINT durable_work_kind_check;
ALTER TABLE durable_work ADD CONSTRAINT durable_work_kind_check CHECK (kind IN ('CHECKOUT', 'REFUND', 'INBOX'));
ALTER TABLE payment_orders ADD COLUMN funding_journal_id uuid UNIQUE REFERENCES gl_journals(id);
ALTER TABLE payment_orders ADD COLUMN funding_destination varchar(40) CHECK (funding_destination IN ('PROVIDER_PAYABLE', 'REFUND_PAYABLE'));
ALTER TABLE payment_orders ADD COLUMN disposition varchar(20) NOT NULL DEFAULT 'AWAITING'
    CHECK (disposition IN ('AWAITING', 'BOOKED', 'REFUND_DUE', 'REFUNDED'));
ALTER TABLE payment_orders ADD CONSTRAINT payment_funding_shape CHECK
    ((disposition = 'AWAITING' AND funding_journal_id IS NULL AND funding_destination IS NULL)
     OR (disposition <> 'AWAITING' AND funding_journal_id IS NOT NULL AND funding_destination IS NOT NULL));
ALTER TABLE payment_attempts ADD COLUMN provider_intent_id varchar(200) UNIQUE;
ALTER TABLE payment_attempts ADD COLUMN verified_at timestamptz;

CREATE TABLE payment_inbox (
    id uuid PRIMARY KEY,
    provider_account varchar(100) NOT NULL,
    event_id varchar(200) NOT NULL,
    event_type varchar(100) NOT NULL,
    operation_id uuid REFERENCES payment_attempts(id),
    session_id varchar(200),
    payload bytea NOT NULL CHECK (octet_length(payload) <= 65536),
    payload_hash varchar(64) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    status varchar(20) NOT NULL CHECK (status IN ('RECEIVED', 'APPLIED', 'IGNORED', 'MANUAL')),
    conflicting_payload boolean NOT NULL DEFAULT false,
    error_code varchar(80),
    UNIQUE(provider_account, event_id)
);
CREATE INDEX payment_inbox_operation_idx ON payment_inbox(operation_id, status);
CREATE FUNCTION guard_inbox_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR (NEW.id, NEW.provider_account, NEW.event_id, NEW.event_type, NEW.operation_id,
        NEW.session_id, NEW.payload, NEW.payload_hash, NEW.received_at)
        IS DISTINCT FROM (OLD.id, OLD.provider_account, OLD.event_id, OLD.event_type, OLD.operation_id,
        OLD.session_id, OLD.payload, OLD.payload_hash, OLD.received_at) THEN
        RAISE EXCEPTION 'Webhook evidence is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payment_inbox_immutable BEFORE UPDATE OR DELETE ON payment_inbox
    FOR EACH ROW EXECUTE FUNCTION guard_inbox_evidence();
CREATE TRIGGER payment_inbox_no_truncate BEFORE TRUNCATE ON payment_inbox
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION guard_funding_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'payment_orders' THEN
        IF OLD.funding_journal_id IS NOT NULL AND (NEW.funding_journal_id, NEW.funding_destination)
            IS DISTINCT FROM (OLD.funding_journal_id, OLD.funding_destination) THEN
            RAISE EXCEPTION 'Funding source is immutable' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF OLD.status = 'SUCCEEDED' AND (NEW.status, NEW.provider_intent_id, NEW.verified_at)
            IS DISTINCT FROM (OLD.status, OLD.provider_intent_id, OLD.verified_at) THEN
            RAISE EXCEPTION 'Successful payment evidence is immutable' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payment_funding_identity BEFORE UPDATE ON payment_orders
    FOR EACH ROW EXECUTE FUNCTION guard_funding_identity();
CREATE TRIGGER payment_success_identity BEFORE UPDATE ON payment_attempts
    FOR EACH ROW EXECUTE FUNCTION guard_funding_identity();

CREATE FUNCTION validate_payment_funding() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid; order_row payment_orders%ROWTYPE; attempt payment_attempts%ROWTYPE;
BEGIN
    IF TG_TABLE_NAME = 'payment_orders' THEN target := NEW.id; ELSE target := NEW.order_id; END IF;
    SELECT * INTO order_row FROM payment_orders WHERE id = target;
    SELECT * INTO attempt FROM payment_attempts WHERE order_id = target;
    IF order_row.funding_journal_id IS NULL THEN
        IF attempt.status = 'SUCCEEDED' THEN RAISE EXCEPTION 'Success requires posted funding' USING ERRCODE = '23514'; END IF;
        RETURN NULL;
    END IF;
    IF attempt.status <> 'SUCCEEDED' OR attempt.provider_intent_id IS NULL OR attempt.verified_at IS NULL
       OR NOT EXISTS (SELECT 1 FROM gl_journals j WHERE j.id = order_row.funding_journal_id
           AND j.status = 'POSTED' AND j.entity = 'BOKA_SANDBOX' AND j.currency = order_row.currency
           AND j.rule_version = order_row.rule_version AND j.operation_id = attempt.id AND j.effect = 'payment.received')
       OR (SELECT count(*) FROM gl_lines WHERE journal_id = order_row.funding_journal_id) <> 2
       OR NOT EXISTS (SELECT 1 FROM gl_lines l JOIN gl_accounts a ON a.id = l.account_id
           WHERE l.journal_id = order_row.funding_journal_id AND a.code = 'PROVIDER_CLEARING'
             AND l.side = 'DEBIT' AND l.amount = order_row.amount_minor)
       OR NOT EXISTS (SELECT 1 FROM gl_lines l JOIN gl_accounts a ON a.id = l.account_id
           WHERE l.journal_id = order_row.funding_journal_id AND a.code = order_row.funding_destination
             AND l.side = 'CREDIT' AND l.amount = order_row.amount_minor)
       OR (order_row.disposition = 'BOOKED' AND NOT EXISTS (
           SELECT 1 FROM reservations r WHERE r.id = order_row.reservation_id AND r.status = 'CONFIRMED')) THEN
        RAISE EXCEPTION 'Payment funding must match its journal and booking' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER payment_order_funded AFTER INSERT OR UPDATE ON payment_orders
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_payment_funding();
CREATE CONSTRAINT TRIGGER payment_attempt_funded AFTER INSERT OR UPDATE ON payment_attempts
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_payment_funding();

CREATE FUNCTION validate_priced_confirmation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status <> 'CONFIRMED' THEN RETURN NULL; END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'CONFIRMED' THEN RETURN NULL; END IF;
    IF EXISTS (SELECT 1 FROM slot_prices p WHERE p.slot_id = NEW.slot_id) AND
       (clock_timestamp() >= NEW.expires_at OR NOT EXISTS (
        SELECT 1 FROM payment_orders o JOIN appointment_slots s ON s.id = NEW.slot_id JOIN providers p ON p.id = s.provider_id AND p.active
        WHERE o.reservation_id = NEW.id AND o.funding_journal_id IS NOT NULL
          AND o.funding_destination = 'PROVIDER_PAYABLE' AND o.disposition = 'BOOKED'
          AND clock_timestamp() < s.starts_at
    )) THEN
        RAISE EXCEPTION 'Priced confirmation requires timely posted funding' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER reservation_funding_gate AFTER INSERT OR UPDATE ON reservations
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_priced_confirmation();

CREATE FUNCTION guard_period_pending_payments() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status = 'CLOSED' AND EXISTS (
        SELECT 1 FROM payment_orders o JOIN payment_attempts a ON a.order_id = o.id
        WHERE NEW.entity = 'BOKA_SANDBOX' AND o.currency = NEW.currency
          AND o.effective_on >= NEW.starts_on AND o.effective_on < NEW.ends_on
          AND o.funding_journal_id IS NULL AND a.status <> 'CANCELLED'
    ) THEN
        RAISE EXCEPTION 'Unresolved provider outcomes prevent period close' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_period_pending_payments BEFORE UPDATE ON gl_periods
    FOR EACH ROW EXECUTE FUNCTION guard_period_pending_payments();
