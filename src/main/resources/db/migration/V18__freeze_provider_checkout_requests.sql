ALTER TABLE payment_attempts ADD COLUMN provider_request text CHECK (length(provider_request) <= 8192);
ALTER TABLE payment_attempts ADD COLUMN first_sent_at timestamptz;
ALTER TABLE payment_attempts ADD COLUMN last_error varchar(80);
ALTER TABLE payment_attempts ADD CONSTRAINT payment_request_prepared CHECK
    ((provider_request IS NULL) = (first_sent_at IS NULL));
CREATE FUNCTION guard_prepared_checkout() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.provider_request IS NOT NULL AND (NEW.provider_request, NEW.first_sent_at)
        IS DISTINCT FROM (OLD.provider_request, OLD.first_sent_at) THEN
        RAISE EXCEPTION 'Provider request parameters are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.provider_session_id IS NOT NULL AND NEW.provider_session_id IS DISTINCT FROM OLD.provider_session_id THEN
        RAISE EXCEPTION 'Provider session binding is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payment_request_prepared BEFORE UPDATE ON payment_attempts
    FOR EACH ROW EXECUTE FUNCTION guard_prepared_checkout();
