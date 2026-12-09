CREATE TABLE durable_work (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL,
    kind varchar(40) NOT NULL CHECK (kind IN ('CHECKOUT', 'REFUND')),
    status varchar(20) NOT NULL DEFAULT 'READY' CHECK (status IN ('READY', 'RUNNING', 'DONE', 'MANUAL')),
    due_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    retry_until timestamptz NOT NULL DEFAULT (clock_timestamp() + interval '24 hours'),
    lease_until timestamptz,
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 10),
    UNIQUE (operation_id, kind),
    CHECK ((status = 'RUNNING') = (lease_until IS NOT NULL))
);
CREATE INDEX durable_work_due_idx ON durable_work(due_at, id) WHERE status IN ('READY', 'RUNNING');
