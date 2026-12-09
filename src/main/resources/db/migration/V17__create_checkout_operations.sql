CREATE TABLE payment_orders (
    id uuid PRIMARY KEY,
    reservation_id uuid NOT NULL UNIQUE REFERENCES reservations(id),
    customer_id uuid NOT NULL REFERENCES users(id),
    provider_id uuid NOT NULL REFERENCES providers(id),
    price_id uuid NOT NULL REFERENCES slot_prices(id),
    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR')),
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 50 AND 99999999),
    rule_version varchar(80) NOT NULL CHECK (rule_version = 'sandbox.agent.v1'),
    tax_minor bigint NOT NULL CHECK (tax_minor = 0),
    commission_minor bigint NOT NULL CHECK (commission_minor = 0),
    effective_on date NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE payment_attempts (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL UNIQUE REFERENCES payment_orders(id),
    provider_account varchar(100) NOT NULL CHECK (provider_account ~ '^acct_[A-Za-z0-9]+$'),
    live_mode boolean NOT NULL DEFAULT false CHECK (NOT live_mode),
    api_version varchar(40) NOT NULL CHECK (api_version = '2026-11-18.endive'),
    provider_key varchar(100) NOT NULL UNIQUE CHECK (provider_key = 'boka.checkout.' || id::text),
    status varchar(20) NOT NULL DEFAULT 'CREATED'
        CHECK (status IN ('CREATED', 'UNKNOWN', 'PENDING', 'SUCCEEDED', 'CANCELLED', 'MANUAL')),
    provider_session_id varchar(200) UNIQUE,
    checkout_url text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE payment_checkout_requests (
    actor_id uuid NOT NULL REFERENCES users(id),
    request_key varchar(128) NOT NULL CHECK (request_key ~ '^[A-Za-z0-9._:-]{1,128}$'),
    reservation_id uuid NOT NULL REFERENCES reservations(id),
    price_id uuid NOT NULL REFERENCES slot_prices(id),
    operation_id uuid NOT NULL REFERENCES payment_attempts(id),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(actor_id, request_key)
);
CREATE FUNCTION guard_payment_order() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR (NEW.id, NEW.reservation_id, NEW.customer_id, NEW.provider_id,
        NEW.price_id, NEW.currency, NEW.amount_minor, NEW.rule_version, NEW.tax_minor,
        NEW.commission_minor, NEW.effective_on, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.reservation_id, OLD.customer_id, OLD.provider_id,
        OLD.price_id, OLD.currency, OLD.amount_minor, OLD.rule_version, OLD.tax_minor,
        OLD.commission_minor, OLD.effective_on, OLD.created_at) THEN
        RAISE EXCEPTION 'Payment order terms are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payment_order_immutable BEFORE UPDATE OR DELETE ON payment_orders
    FOR EACH ROW EXECUTE FUNCTION guard_payment_order();
CREATE FUNCTION guard_payment_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR (NEW.id, NEW.order_id, NEW.provider_account, NEW.live_mode,
        NEW.api_version, NEW.provider_key, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.order_id, OLD.provider_account, OLD.live_mode,
        OLD.api_version, OLD.provider_key, OLD.created_at) THEN
        RAISE EXCEPTION 'Payment attempt identity is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payment_attempt_immutable BEFORE UPDATE OR DELETE ON payment_attempts
    FOR EACH ROW EXECUTE FUNCTION guard_payment_attempt();
CREATE FUNCTION guard_checkout_request() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Checkout request history is immutable' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER payment_request_immutable BEFORE UPDATE OR DELETE ON payment_checkout_requests
    FOR EACH ROW EXECUTE FUNCTION guard_checkout_request();
CREATE TRIGGER payment_order_no_truncate BEFORE TRUNCATE ON payment_orders
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();
CREATE TRIGGER payment_attempt_no_truncate BEFORE TRUNCATE ON payment_attempts
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();
CREATE TRIGGER payment_request_no_truncate BEFORE TRUNCATE ON payment_checkout_requests
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION validate_payment_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM slot_prices p JOIN reservations r ON r.slot_id = p.slot_id
        JOIN appointment_slots s ON s.id = r.slot_id
        WHERE p.id = NEW.price_id AND r.id = NEW.reservation_id AND r.customer_id = NEW.customer_id
          AND s.provider_id = NEW.provider_id AND p.currency = NEW.currency
          AND p.amount_minor = NEW.amount_minor AND p.rule_version = NEW.rule_version
          AND p.tax_minor = NEW.tax_minor AND p.commission_minor = NEW.commission_minor
    ) THEN
        RAISE EXCEPTION 'Payment snapshot must match its accepted source' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER payment_snapshot_valid AFTER INSERT OR UPDATE ON payment_orders
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_payment_snapshot();
