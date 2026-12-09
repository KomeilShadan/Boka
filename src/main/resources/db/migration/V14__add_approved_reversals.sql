ALTER TABLE users DROP CONSTRAINT users_role_check;
ALTER TABLE users ADD CONSTRAINT users_role_check CHECK
    (role IN ('ADMIN', 'CUSTOMER', 'FINANCE_READER', 'FINANCE_PREPARER', 'FINANCE_APPROVER'));

CREATE TABLE gl_reversal_requests (
    id uuid PRIMARY KEY,
    original_id uuid NOT NULL REFERENCES gl_journals(id),
    effective_on date NOT NULL,
    reason varchar(500) NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 500),
    prepared_by uuid NOT NULL REFERENCES users(id),
    prepared_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by uuid REFERENCES users(id),
    approved_at timestamptz,
    journal_id uuid UNIQUE REFERENCES gl_journals(id),
    cancelled_by uuid REFERENCES users(id),
    cancelled_at timestamptz,
    cancellation_reason varchar(500),
    CHECK ((cancelled_by IS NULL AND cancelled_at IS NULL AND cancellation_reason IS NULL)
        OR (cancelled_by IS NOT NULL AND cancelled_by = prepared_by AND cancelled_at IS NOT NULL
            AND cancellation_reason IS NOT NULL AND length(trim(cancellation_reason)) BETWEEN 1 AND 500)),
    CHECK (approved_by IS NULL OR cancelled_by IS NULL),
    CHECK (approved_by IS NULL OR approved_by <> prepared_by),
    CHECK ((approved_by IS NULL AND approved_at IS NULL AND journal_id IS NULL)
        OR (approved_by IS NOT NULL AND approved_at IS NOT NULL AND journal_id IS NOT NULL))
);

CREATE UNIQUE INDEX gl_one_active_reversal_request ON gl_reversal_requests(original_id)
    WHERE cancelled_by IS NULL;

CREATE FUNCTION guard_reversal_request() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.approved_by IS NOT NULL OR OLD.cancelled_by IS NOT NULL
       OR (NEW.id, NEW.original_id, NEW.effective_on, NEW.reason, NEW.prepared_by, NEW.prepared_at)
         IS DISTINCT FROM (OLD.id, OLD.original_id, OLD.effective_on, OLD.reason, OLD.prepared_by, OLD.prepared_at) THEN
        RAISE EXCEPTION 'Reversal evidence is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gl_reversal_evidence BEFORE UPDATE OR DELETE ON gl_reversal_requests
    FOR EACH ROW EXECUTE FUNCTION guard_reversal_request();
CREATE TRIGGER gl_reversal_no_truncate BEFORE TRUNCATE ON gl_reversal_requests
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_truncate();

CREATE FUNCTION validate_approved_reversal() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE journal gl_journals%ROWTYPE;
BEGIN
    SELECT * INTO journal FROM gl_journals WHERE id = NEW.id;
    IF journal.status <> 'POSTED' OR journal.reversal_of IS NULL THEN RETURN NULL; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM gl_reversal_requests r JOIN gl_journals original ON original.id = r.original_id
        WHERE r.id = journal.operation_id AND r.original_id = journal.reversal_of
          AND r.journal_id = journal.id AND r.approved_by IS NOT NULL AND r.cancelled_by IS NULL
          AND r.approved_by <> r.prepared_by AND r.effective_on = journal.effective_on
          AND original.reversal_of IS NULL
    ) THEN
        RAISE EXCEPTION 'Reversal requires separate preparation and approval' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
        WITH expected AS (
            SELECT account_id, CASE side WHEN 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END AS side,
                   sum(amount::numeric) AS amount
            FROM gl_lines WHERE journal_id = journal.reversal_of GROUP BY account_id, side
        ), actual AS (
            SELECT account_id, side, sum(amount::numeric) AS amount
            FROM gl_lines WHERE journal_id = journal.id GROUP BY account_id, side
        )
        (SELECT * FROM expected EXCEPT SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Reversal must exactly reverse original lines' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER gl_reversal_approved AFTER INSERT OR UPDATE ON gl_journals
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_approved_reversal();

CREATE FUNCTION validate_reversal_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE request gl_reversal_requests%ROWTYPE;
BEGIN
    SELECT * INTO request FROM gl_reversal_requests WHERE id = NEW.id;
    IF request.approved_by IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM gl_journals j WHERE j.id = request.journal_id
          AND j.status = 'POSTED' AND j.reversal_of = request.original_id
          AND j.operation_id = request.id AND j.effective_on = request.effective_on
    ) THEN
        RAISE EXCEPTION 'Approval must reference its posted reversal' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER gl_reversal_evidence_valid AFTER INSERT OR UPDATE ON gl_reversal_requests
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_reversal_evidence();
