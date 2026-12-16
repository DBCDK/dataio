# rr-v3 harvester

Harvests records from rawrepo v3 and creates dataIO jobs from them. Every enabled harvester
config of type `RRV3HarvesterConfig` in flow-store gets three kinds of run, started by
`ScheduledHarvestBean` every 5 seconds:

- **Harvest queue ingest** moves rows from the config's rawrepo queues into the local harvest
  queue, the `harvest_record` and `harvest_lock` tables in the harvester tasks database.
- **Harvest queue processing** takes batches of pending records from the local harvest queue,
  fetches them from the record service and creates their jobs.
- **Harvest tasks** run the tasks in the task repository, for example reruns of a job. A task
  starts only while its config has no pending high priority records, so its jobs cannot hold
  theirs back in job-store.

Why the harvester has a local queue, and how it keeps the record versions in order, is in
[ADR 0024](../../docs/adr/0024-harvest-rawrepo-records-through-a-local-queue.md).

## Settings

| Setting | Default | What it does |
|---|---|---|
| `INGEST_BATCH_SIZE` | 10000 | Rows taken from a rawrepo queue per ingest batch. |
| `INGEST_PENDING_LIMIT` | 2000000 | Pending records per config and priority at which ingest of that priority pauses. The rows wait in rawrepo until there is room. |
| `INGEST_RECHECK_INTERVAL` | `PT10S` | Shortest time between two counts of the pending records of a priority. |
| `PROCESS_MAX_BATCH_SIZE` | 10000 | Cap on the records in one process batch. A batch locks at most the config's `batchSize` of records, and at most this many. A warning is logged when a config's batch size goes above the cap or changes to another value above it. |
| `thread-queue-capacity` | 0 | EJB container thread pool, set in the Dockerfile. With 0 the pool starts a thread per run beyond its 16 core threads. |
| `thread-max-pool-size` | 200 | EJB container thread pool, set in the Dockerfile. Most threads the runs can take. |

The first four are environment variables. The Dockerfile explains the two thread pool settings
and why they are needed: with Payara's defaults at most 16 runs go at once, and every other run
waits, possibly for hours.

## Requirements outside the harvester

- The harvester tasks database is shared with `harvester/rr`. Its `max_connections` must cover
  the non-XA pool `jdbc/dataio/harvester/local-queue`, up to 50 connections per pod (the base
  image's default, `harvester-rr.json` sets no `maxSize`), the XA pool
  `jdbc/dataio/harvester/tasks` and the pools of `harvester/rr`.
- No connection pooler in statement mode in front of the tasks database. A batch holds row locks
  in one transaction for its whole length.

## Shutdown

The ingest and process runs stop before their next batch. A harvest task run is not stopped and
ends with the pod. A batch still running when the pod stops is rolled back when its connection
closes. Its records stay pending and are fetched again, also those whose jobs it had created.
That never puts record versions out of order. See `ScheduledHarvestBean`.

## Metrics

In the application registry, `/metrics?scope=application`. The `config` tag is the name of the
harvester config, so renaming a config starts new series.

| Metric | Type | Tags | What it tells |
|---|---|---|---|
| `dataio_harvester_rr_v3_queue_pending` | gauge | config, priority | Pending records, counted up to `INGEST_PENDING_LIMIT`. At the limit it means at least that many. |
| `dataio_harvester_rr_v3_queue_oldest_age_seconds` | gauge | config, priority | Time since the oldest pending record was ingested. |
| `dataio_harvester_rr_v3_queue_merged_total` | counter | config, priority | Rows taken from rawrepo that made no record pending, because the record was already pending or the row repeated another in the same batch. |
| `dataio_harvester_rr_v3_queue_rows_in_flight` | gauge | config, priority | Records the batches of this pod hold locked. |
| `dataio_harvester_rr_v3_queue_lock_duration_seconds` | timer | config | Duration of the statement that locks a batch's records. |
| `dataio_harvester_rr_v3_queue_locks_lost_total` | counter | config, after_job | Batches that found their database session gone. `after_job="true"` when a job of the batch was created first. |

Pending and the oldest age come from the database, so every pod shows the same value: take
`max` over the pods, not `sum`. The other metrics count each pod's own work and are summed.

Pending and the oldest age are read with the count ingest makes for its pending limit, at most
every `INGEST_RECHECK_INTERVAL`. They are not refreshed while a higher priority keeps ingest busy,
or while ingest of the config is held back after a failure.

Signs to watch:

- `oldest_age` of priority high above a few minutes: high priority records are waiting.
- `rows_in_flight` summed over the pods rising together with `lock_duration`: every lock
  statement steps over the records other batches hold, about 5 µs each, so the rows in flight per
  config may need a cap.
- Any increase of `locks_lost{after_job="true"}`: a batch lost its database session after
  creating a job. That is how often the precondition occurs for a job reaching job-store with an
  older version of a record after a newer one, see `Fence`. A session lost after the batch's last
  check is not seen here: the batch's completion fails instead, and its records are fetched again.
