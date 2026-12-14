-- One row per harvester config and pending record. A batch deletes the row when it creates the
-- record's job, unless the record was queued again while the batch ran.
CREATE TABLE harvest_record (
    config_id     BIGINT      NOT NULL,
    bib_id        TEXT        NOT NULL,
    agency_id     INTEGER     NOT NULL,
    priority      SMALLINT    NOT NULL,
    first_queued  TIMESTAMPTZ NOT NULL,
    seq           BIGINT      NOT NULL,
    PRIMARY KEY (config_id, bib_id, agency_id)
);

COMMENT ON COLUMN harvest_record.priority IS
    'Priority of the record, 1 for high, 2 for medium and 3 for low. Queue rows of the record '
    'raise it but never lower it.';
COMMENT ON COLUMN harvest_record.first_queued IS
    'Time the record was first ingested since it became pending. Batches take records in this '
    'order within a priority.';
COMMENT ON COLUMN harvest_record.seq IS
    'Number of ingests that changed the row. A batch deletes the record only if seq is unchanged '
    'since the batch locked it, so a record queued again during the batch stays pending.';

CREATE INDEX harvest_record_pending ON harvest_record (config_id, priority, first_queued);

-- One row per row in harvest_record. A batch locks these rows for its whole length, so ingest can
-- keep updating harvest_record while records are in a batch.
CREATE TABLE harvest_lock (
    config_id     BIGINT      NOT NULL,
    bib_id        TEXT        NOT NULL,
    agency_id     INTEGER     NOT NULL,
    PRIMARY KEY (config_id, bib_id, agency_id)
);
