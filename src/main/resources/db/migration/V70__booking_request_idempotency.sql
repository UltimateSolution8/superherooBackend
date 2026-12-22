CREATE TABLE booking_requests (
    buyer_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    request_key varchar(128) NOT NULL,
    fingerprint bytea NOT NULL,
    task_id uuid REFERENCES tasks(id) ON DELETE SET NULL DEFERRABLE INITIALLY DEFERRED,
    PRIMARY KEY (buyer_id, request_key)
);

CREATE INDEX booking_requests_task_idx ON booking_requests (task_id);
