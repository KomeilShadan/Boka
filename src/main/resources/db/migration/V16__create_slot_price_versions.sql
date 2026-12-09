CREATE TABLE slot_prices (
    id uuid PRIMARY KEY,
    slot_id uuid NOT NULL REFERENCES appointment_slots(id),
    version integer NOT NULL CHECK (version > 0),
    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR')),
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 50 AND 99999999),
    rule_version varchar(80) NOT NULL CHECK (rule_version = 'sandbox.agent.v1'),
    tax_minor bigint NOT NULL DEFAULT 0 CHECK (tax_minor = 0),
    commission_minor bigint NOT NULL DEFAULT 0 CHECK (commission_minor = 0),
    created_by uuid NOT NULL REFERENCES users(id),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(slot_id, version)
);
CREATE FUNCTION guard_price_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Accepted price versions are immutable' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER slot_price_immutable BEFORE UPDATE OR DELETE ON slot_prices
    FOR EACH ROW EXECUTE FUNCTION guard_price_version();
CREATE TRIGGER slot_price_no_truncate BEFORE TRUNCATE ON slot_prices
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();
