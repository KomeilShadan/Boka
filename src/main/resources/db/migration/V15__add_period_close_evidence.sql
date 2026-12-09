CREATE TABLE gl_close_requests (
    id uuid PRIMARY KEY,
    period_id uuid NOT NULL UNIQUE REFERENCES gl_periods(id),
    reason varchar(500) NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 500),
    evidence varchar(2000) NOT NULL CHECK (length(trim(evidence)) BETWEEN 1 AND 2000),
    prepared_by uuid NOT NULL REFERENCES users(id),
    prepared_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by uuid REFERENCES users(id),
    approved_at timestamptz,
    trial_balance_hash varchar(64),
    debits numeric NOT NULL DEFAULT 0,
    credits numeric NOT NULL DEFAULT 0,
    CHECK (approved_by IS NULL OR approved_by <> prepared_by),
    CHECK (debits >= 0 AND debits = credits),
    CHECK ((approved_by IS NULL AND approved_at IS NULL AND trial_balance_hash IS NULL)
        OR (approved_by IS NOT NULL AND approved_at IS NOT NULL AND trial_balance_hash IS NOT NULL))
);
CREATE INDEX gl_journals_report_idx ON gl_journals(entity, currency, effective_on, id) WHERE status = 'POSTED';

CREATE FUNCTION guard_period() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'OPEN' THEN
            RAISE EXCEPTION 'A new period must be open' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' OR OLD.status = 'CLOSED'
       OR (NEW.id, NEW.entity, NEW.currency, NEW.starts_on, NEW.ends_on)
         IS DISTINCT FROM (OLD.id, OLD.entity, OLD.currency, OLD.starts_on, OLD.ends_on) THEN
        RAISE EXCEPTION 'Period identity and closed history are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'CLOSED' AND (NOT EXISTS (
        SELECT 1 FROM gl_close_requests r WHERE r.period_id = NEW.id AND r.approved_by IS NOT NULL
    ) OR EXISTS (SELECT 1 FROM gl_journals j WHERE j.period_id = NEW.id AND j.status <> 'POSTED')) THEN
        RAISE EXCEPTION 'Period close requires approval and no pending drafts' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_period_guard BEFORE INSERT OR UPDATE OR DELETE ON gl_periods
    FOR EACH ROW EXECUTE FUNCTION guard_period();
CREATE TRIGGER gl_period_no_truncate BEFORE TRUNCATE ON gl_periods
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION guard_close_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.approved_by IS NOT NULL
       OR (NEW.id, NEW.period_id, NEW.reason, NEW.evidence, NEW.prepared_by, NEW.prepared_at)
         IS DISTINCT FROM (OLD.id, OLD.period_id, OLD.reason, OLD.evidence, OLD.prepared_by, OLD.prepared_at) THEN
        RAISE EXCEPTION 'Period close evidence is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_close_evidence BEFORE UPDATE OR DELETE ON gl_close_requests
    FOR EACH ROW EXECUTE FUNCTION guard_close_evidence();
CREATE TRIGGER gl_close_no_truncate BEFORE TRUNCATE ON gl_close_requests
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION gl_trial_balance_fingerprint(target uuid) RETURNS text LANGUAGE sql STABLE AS $$
    WITH movements AS (
        SELECT l.account_id,
            sum(CASE WHEN l.side = 'DEBIT' THEN l.amount::numeric ELSE 0 END) AS debits,
            sum(CASE WHEN l.side = 'CREDIT' THEN l.amount::numeric ELSE 0 END) AS credits
        FROM gl_journals j JOIN gl_lines l ON l.journal_id = j.id
        WHERE j.period_id = target AND j.status = 'POSTED' GROUP BY l.account_id
    )
    SELECT encode(sha256(convert_to(coalesce(string_agg(a.code || ':' || m.debits::text || ':' ||
        m.credits::text, '|' ORDER BY a.code), ''), 'UTF8')), 'hex')
    FROM movements m JOIN gl_accounts a ON a.id = m.account_id;
$$;

CREATE FUNCTION validate_close_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE request gl_close_requests%ROWTYPE; actual_debits numeric; actual_credits numeric;
BEGIN
    SELECT * INTO request FROM gl_close_requests WHERE id = NEW.id;
    IF request.approved_by IS NULL THEN RETURN NULL; END IF;
    IF NOT EXISTS (SELECT 1 FROM gl_periods p WHERE p.id = request.period_id AND p.status = 'CLOSED') THEN
        RAISE EXCEPTION 'Approved close must reference a closed period' USING ERRCODE = '23514';
    END IF;
    SELECT coalesce(sum(CASE WHEN l.side = 'DEBIT' THEN l.amount::numeric ELSE 0 END), 0),
        coalesce(sum(CASE WHEN l.side = 'CREDIT' THEN l.amount::numeric ELSE 0 END), 0)
        INTO actual_debits, actual_credits
        FROM gl_journals j JOIN gl_lines l ON l.journal_id = j.id
        WHERE j.period_id = request.period_id AND j.status = 'POSTED';
    IF request.debits <> actual_debits OR request.credits <> actual_credits
       OR request.trial_balance_hash IS DISTINCT FROM gl_trial_balance_fingerprint(request.period_id) THEN
        RAISE EXCEPTION 'Close evidence must match the final trial balance' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER gl_close_evidence_valid AFTER INSERT OR UPDATE ON gl_close_requests
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_close_evidence();

CREATE FUNCTION guard_journal_period() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE period gl_periods%ROWTYPE;
BEGIN
    SELECT * INTO period FROM gl_periods WHERE id = NEW.period_id FOR SHARE;
    IF NOT FOUND OR period.status <> 'OPEN' OR period.entity <> NEW.entity OR period.currency <> NEW.currency
       OR NEW.effective_on < period.starts_on OR NEW.effective_on >= period.ends_on THEN
        RAISE EXCEPTION 'Journal requires an open matching period' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_journal_period BEFORE INSERT OR UPDATE ON gl_journals
    FOR EACH ROW EXECUTE FUNCTION guard_journal_period();
