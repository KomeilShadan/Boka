CREATE INDEX reservations_customer_history_idx
    ON reservations (customer_id, created_at DESC, id DESC);
