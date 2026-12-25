CREATE TABLE deployment_outbox (
    deployment_id uuid PRIMARY KEY REFERENCES deployments (id),
    sequence_number bigint GENERATED ALWAYS AS IDENTITY,
    published_at timestamptz
);

CREATE INDEX deployment_outbox_pending ON deployment_outbox (sequence_number)
    WHERE published_at IS NULL;
