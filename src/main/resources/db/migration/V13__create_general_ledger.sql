CREATE TABLE gl_periods (
    id uuid PRIMARY KEY,
    entity text NOT NULL,
    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR')),
    starts_on date NOT NULL,
    ends_on date NOT NULL CHECK (ends_on > starts_on),
    status varchar(6) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    EXCLUDE USING gist (entity WITH =, currency WITH =, daterange(starts_on, ends_on, '[)') WITH &&)
);

INSERT INTO gl_periods(id, entity, currency, starts_on, ends_on)
SELECT gen_random_uuid(), 'BOKA_SANDBOX', c.currency,
       date_trunc('year', clock_timestamp() AT TIME ZONE 'UTC')::date,
       (date_trunc('year', clock_timestamp() AT TIME ZONE 'UTC') + interval '1 year')::date
FROM (VALUES ('USD'), ('EUR')) AS c(currency);

CREATE TABLE gl_journals (
    id uuid PRIMARY KEY,
    entity text NOT NULL,
    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR')),
    operation_id uuid NOT NULL,
    effect varchar(80) NOT NULL CHECK (effect <> ''),
    request_hash varchar(64) NOT NULL,
    rule_version varchar(80) NOT NULL,
    effective_on date NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    period_id uuid NOT NULL REFERENCES gl_periods(id),
    status varchar(6) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'POSTED')),
    reversal_of uuid UNIQUE REFERENCES gl_journals(id),
    UNIQUE(entity, operation_id, effect)
);
CREATE TABLE gl_lines (
    id uuid PRIMARY KEY,
    journal_id uuid NOT NULL REFERENCES gl_journals(id),
    account_id uuid NOT NULL REFERENCES gl_accounts(id),
    side varchar(6) NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    amount bigint NOT NULL CHECK (amount BETWEEN 1 AND 999999999999999)
);
CREATE INDEX gl_lines_journal_idx ON gl_lines(journal_id);
CREATE INDEX gl_lines_account_idx ON gl_lines(account_id, journal_id);

CREATE FUNCTION guard_posted_journal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'POSTED' THEN
        RAISE EXCEPTION 'Posted journal is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END;
$$;
CREATE TRIGGER gl_journal_immutable BEFORE UPDATE OR DELETE ON gl_journals
    FOR EACH ROW EXECUTE FUNCTION guard_posted_journal();

CREATE FUNCTION guard_posted_line() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE old_parent uuid; new_parent uuid;
BEGIN
    IF TG_OP <> 'INSERT' THEN old_parent := OLD.journal_id; END IF;
    IF TG_OP <> 'DELETE' THEN new_parent := NEW.journal_id; END IF;
    PERFORM id FROM gl_journals WHERE id IN (old_parent, new_parent) ORDER BY id FOR UPDATE;
    IF TG_OP <> 'INSERT' AND EXISTS (SELECT 1 FROM gl_journals WHERE id = OLD.journal_id AND status = 'POSTED') THEN
        RAISE EXCEPTION 'Posted journal line is immutable' USING ERRCODE = '23514';
    END IF;
    IF TG_OP <> 'DELETE' AND EXISTS (SELECT 1 FROM gl_journals WHERE id = NEW.journal_id AND status = 'POSTED') THEN
        RAISE EXCEPTION 'Posted journal line is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END;
$$;
CREATE TRIGGER gl_line_immutable BEFORE INSERT OR UPDATE OR DELETE ON gl_lines
    FOR EACH ROW EXECUTE FUNCTION guard_posted_line();

CREATE FUNCTION validate_posted_journal() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    journal gl_journals%ROWTYPE;
    period gl_periods%ROWTYPE;
    target uuid;
    line_count bigint;
    net numeric;
BEGIN
    IF TG_TABLE_NAME = 'gl_journals' THEN target := NEW.id;
    ELSIF TG_OP = 'DELETE' THEN target := OLD.journal_id;
    ELSE target := NEW.journal_id;
    END IF;
    SELECT * INTO journal FROM gl_journals WHERE id = target;
    IF NOT FOUND OR journal.status <> 'POSTED' THEN RETURN NULL; END IF;
    SELECT * INTO period FROM gl_periods WHERE id = journal.period_id FOR SHARE;
    IF period.status <> 'OPEN' OR period.entity <> journal.entity OR period.currency <> journal.currency
       OR journal.effective_on < period.starts_on OR journal.effective_on >= period.ends_on THEN
        RAISE EXCEPTION 'Posting period is invalid or closed' USING ERRCODE = '23514';
    END IF;
    PERFORM a.id FROM gl_accounts a JOIN gl_lines l ON l.account_id = a.id
        WHERE l.journal_id = target ORDER BY a.id FOR SHARE OF a;
    IF EXISTS (
        SELECT 1 FROM gl_lines l JOIN gl_accounts a ON a.id = l.account_id
        WHERE l.journal_id = target AND
          (a.entity <> journal.entity OR a.currency <> journal.currency OR NOT a.active
            OR a.valid_from > journal.effective_on
            OR (a.valid_until IS NOT NULL AND journal.effective_on >= a.valid_until))
    ) THEN
        RAISE EXCEPTION 'Journal account is invalid' USING ERRCODE = '23514';
    END IF;
    SELECT count(*), coalesce(sum(CASE WHEN side = 'DEBIT' THEN amount::numeric ELSE -amount::numeric END), 0)
        INTO line_count, net FROM gl_lines WHERE journal_id = target;
    IF line_count < 2 OR net <> 0 THEN
        RAISE EXCEPTION 'Journal must have balanced debit and credit lines' USING ERRCODE = '23514';
    END IF;
    IF journal.reversal_of IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM gl_journals original WHERE original.id = journal.reversal_of
          AND original.status = 'POSTED' AND original.entity = journal.entity
          AND original.currency = journal.currency
    ) THEN
        RAISE EXCEPTION 'Reversal must reference a posted journal in the same entity and currency' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER gl_journal_balanced AFTER INSERT OR UPDATE ON gl_journals
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_posted_journal();
CREATE CONSTRAINT TRIGGER gl_lines_balanced AFTER INSERT OR UPDATE OR DELETE ON gl_lines
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_posted_journal();

CREATE FUNCTION forbid_ledger_truncate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Ledger history cannot be truncated' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER gl_journal_no_truncate BEFORE TRUNCATE ON gl_journals
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();
CREATE TRIGGER gl_line_no_truncate BEFORE TRUNCATE ON gl_lines
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION guard_account_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.entity, NEW.currency, NEW.code, NEW.type, NEW.normal_side)
       IS DISTINCT FROM (OLD.entity, OLD.currency, OLD.code, OLD.type, OLD.normal_side) THEN
        RAISE EXCEPTION 'Account identity is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_account_identity BEFORE UPDATE ON gl_accounts
    FOR EACH ROW EXECUTE FUNCTION guard_account_identity();
