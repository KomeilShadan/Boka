CREATE TABLE request_limits (
    scope varchar(20) NOT NULL,
    identity_hash varchar(64) NOT NULL,
    window_start timestamptz NOT NULL,
    hits integer NOT NULL CHECK (hits > 0),
    PRIMARY KEY (scope, identity_hash)
);
CREATE INDEX request_limits_age_idx ON request_limits(window_start);

CREATE TABLE security_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    resource_type text NOT NULL,
    resource_id uuid NOT NULL,
    event text NOT NULL,
    details jsonb NOT NULL
);
CREATE FUNCTION reject_audit_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Security audit is append-only' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER security_audit_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON security_audit
    FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();

CREATE FUNCTION audit_reservation_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM NEW.status THEN
        INSERT INTO security_audit(resource_type, resource_id, event, details)
        VALUES ('reservation', NEW.id, TG_OP,
            jsonb_build_object('status', NEW.status, 'customerId', NEW.customer_id, 'slotId', NEW.slot_id));
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER reservation_audit AFTER INSERT OR UPDATE ON reservations
    FOR EACH ROW EXECUTE FUNCTION audit_reservation_change();

CREATE FUNCTION audit_account_permissions() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.role IS DISTINCT FROM NEW.role OR OLD.enabled IS DISTINCT FROM NEW.enabled THEN
        INSERT INTO security_audit(resource_type, resource_id, event, details)
        VALUES ('account', NEW.id, 'PERMISSIONS_CHANGED',
            jsonb_build_object('previousRole', OLD.role, 'role', NEW.role,
                'previousEnabled', OLD.enabled, 'enabled', NEW.enabled));
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_permission_audit AFTER UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION audit_account_permissions();
