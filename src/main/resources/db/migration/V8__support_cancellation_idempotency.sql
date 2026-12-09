ALTER TABLE idempotency_records DROP CONSTRAINT idempotency_valid_operation;
ALTER TABLE idempotency_records ADD CONSTRAINT idempotency_valid_operation
    CHECK (operation IN ('reservation.create.v1', 'reservation.cancel.v1'));

ALTER TABLE idempotency_records DROP CONSTRAINT idempotency_response_complete;
ALTER TABLE idempotency_records ADD CONSTRAINT idempotency_response_complete CHECK (
    (reservation_id IS NULL AND response_status IS NULL AND response_body IS NULL)
    OR (reservation_id IS NOT NULL AND response_status IS NOT NULL AND response_body IS NOT NULL
        AND jsonb_typeof(response_body::jsonb) = 'object'
        AND ((operation = 'reservation.create.v1' AND response_status = 201)
          OR (operation = 'reservation.cancel.v1' AND response_status = 200)))
);
