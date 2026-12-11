# 24. Harvest rawrepo records through a local queue with locked batches

Date: 2026-12-11

## Status

Proposed

To be implemented under DI-3277. The statements, their lock order and the meaning of each column
are documented in `harvester/rr-v3`, in `HarvestQueueRepository` and `V1__create_harvest_queue.sql`.

## Context

The rr-v3 harvester takes rows from the rawrepo queue, fetches each record from the record service
and creates jobs in job-store. Each config reads one queue per priority, high, medium and low.

Three properties are missing:

- **Order.** Two queue rows of the same record can be taken by two batches at once, on two
  instances or from two priority queues. The batch that fetched the older version can create its
  job last, and job-store then delivers the older version after the newer one.
- **Duplicates.** A record queued many times is fetched once per queue row, also when the rows are
  days apart or in different priority queues. Bulk enqueues to low routinely hold millions of rows
  for records that have since been harvested from high.
- **Short rawrepo transactions.** A batch holds its rawrepo transaction while it fetches and
  creates jobs, up to 140 s measured, on queues of tens of millions of rows.

The harvester also has to support several instances and several configs at once, rolling deploys,
and strict priority: medium and low records must not become part of jobs while high records are
waiting. rawrepo, pg-queue and update-service are owned by other projects and should not change.

## Decision

### A local queue in the harvester tasks database

The harvester works in two stages that run independently on every instance.

**Ingest** takes rows from the rawrepo queue in short transactions and upserts them into
`harvest_record`, one row per config and record, in the harvester's own tasks database. The upsert
merges every queue row of a record, from any priority queue, into that one row: the highest
priority, the oldest and newest `queued` timestamps, and a `seq` counter. Ingest makes no record
service calls.

**Process** runs batches. A batch locks a set of pending records, fetches them, creates the jobs,
marks the records done and commits. The commit releases the locks.

### Row locks held for the length of a batch

A batch takes its records with `SELECT ... FOR UPDATE OF l SKIP LOCKED` on `harvest_lock`, a table
with one row per `harvest_record` row and no data, and holds the locks in one transaction until its
jobs exist. A record is therefore in at most one batch at a time, and the next fetch of a record
starts only after the job holding the previous fetch has a job id. That is the order guarantee, for
any number of instances, batches and fetch threads.

The locks live in their own table so that ingest never waits for a batch. Ingest updates
`harvest_record` and only inserts into `harvest_lock` with `ON CONFLICT DO NOTHING`, which does not
wait for a row lock. A record queued again while it is in a batch gets a higher `seq`, and the
batch leaves it pending when it completes.

Liveness comes from Postgres itself. When a pod dies, Postgres rolls back its transactions and the
locks are gone. TCP keepalive settings on the batch connections bound the time this takes on a lost
node to about two minutes. Before every `addFile` and `createJob`, a batch runs `SELECT 1` on its
own connection, so a batch whose session the database has ended stops before creating more jobs.

### Dropping queue rows already covered by a fetch

`harvest_record` keeps `fetched_at`, the start of the latest fetch whose job was created, for a
retention period after the record is done. Ingest drops a queue row whose `queued` timestamp is
more than a margin earlier than `fetched_at`. The margin is the longest an update-service
transaction can run, because `queued` is set while that transaction runs and not at its commit. A
row older than that belongs to a change committed before the fetch started, so the fetch already
got it.

### No XA

Ingest commits the tasks database transaction before the rawrepo transaction. If the rawrepo commit
fails, the rows are taken again and upserted again. The upsert is idempotent and commutative, so
ingest is at-least-once and independent of the order in which instances ingest.

Batches run on a separate non-XA data source, outside JTA, with autocommit off, because their
transactions last minutes and must be committed or rolled back by the batch itself. The repository
rejects a connection with autocommit on. Of the harvest queue code, only the migrator uses the
existing `jdbc/dataio/harvester/tasks` data source, which is XA, and it runs with bean-managed
transactions because Flyway commits on its connection itself.

### Strict priority in the harvester, job priority unchanged

A batch holds records of one priority only. It takes high if it can lock any, then medium, then
low. Ingest starts again from high after every ingest batch. Job-store priority stays as it is,
from the flow binder or the submitter. The harvester decides only the order in which jobs are
created.

### Tables in the public schema with their own Flyway history

`harvest_record` and `harvest_lock` live in the `public` schema of the tasks database, next to the
task repository tables, as is usual in our databases. `HarvestQueueDatabaseMigrator` keeps its own
history table, `harvest_queue_version`, so `harvester/rr`, which shares the database, neither runs
nor validates these migrations. It baselines with version 0, because Flyway only migrates a
non-empty schema without its history table when baselining is on, and the default baseline
version 1 would skip V1. It runs after `TaskRepoDatabaseMigrator`, which baselines a non-empty
schema with version 1 and would otherwise skip its own V1 on a fresh database.

### One code path and a one-time cutover

Every version from the first one with the local queue has only that path. There is no per config
switch between the local queue and dequeuing straight from rawrepo. The release that introduces it
must be deployed with existing harvester scaled to zero instances, so no old pod dequeues from
rawrepo while new pods run.

## Alternatives

**Remove duplicates in the rawrepo queue at dequeue time.** A set-based delete of every queue row
of the records in a batch removes duplicates present at that moment, 12% fewer records on a 50M row
copy of the queue. It needs an index on `(bibliographicrecordid, agencyid)` in rawrepo, owned by
another project, which made update-service's enqueue about 50% slower per row in measurements. It
does not merge rows queued days apart, does not order records across instances or priority queues
by itself, and keeps the rawrepo transaction open for the whole batch.

**Partition locks for order across instances.** Advisory locks over a fixed number of partitions
of the record key would keep two instances from working on the same record. The partition count
caps the parallelism per config and is fixed across instances, and the locks must be held in the
rawrepo database for the length of a batch.

**Claim columns with a heartbeat.** A batch could mark its records with an owner and an expiry and
renew the expiry while it works, with a reaper releasing expired claims. Rolling deploys then
depend on the heartbeat interval and the reaper, and a pod that stalls past its expiry while still
running creates jobs for records another batch has already taken. Row locks give the same
exclusion with nothing to renew, and Postgres releases them when the session ends.

**Locks on `harvest_record` itself.** Locking the record rows would make every ingest of a record
in a batch wait for that batch, which can take minutes. With the separate `harvest_lock` table,
ingest runs at full speed while records are in batches.

**XA between rawrepo and the tasks database.** Two-phase commit would make ingest exactly-once, at
the cost of an XA transaction manager on both databases and in-doubt transactions after a crash.
An idempotent upsert makes at-least-once sufficient. For batches, XA would also tie a transaction
of minutes to the JTA timeout, and Payara's connection sharing could merge two batches in the same
JTA transaction onto one physical connection.

**Carry the batch priority into the job.** An optional priority on `JobSpecification` would let a
high batch overtake medium and low jobs already in job-store. It also needs job-store's scheduling
overrides raised above `HIGH`, and is safe only on sinks that use the delivery watermark. It is
deferred.

**Mix priorities in a batch to fill it.** Filling a batch of 40 high records with medium and low
records would raise throughput, and would let medium and low records into jobs while high records
wait, which strict priority rules out.

**A schema of their own for the new tables.** A `harvest_queue` schema would isolate the tables
and their history table without a baseline setting. It departs from the convention of keeping
application tables in `public`, and the baseline version 0 achieves the same separation of the
two Flyway histories.

**Per config modes.** A switch per config between the local queue and the direct rawrepo path
would allow a gradual rollout. It keeps two code paths and their tests alive, and a config switched
back with pending local rows loses them unless they are drained. A one-time cutover gives the same
safety with one path.

## Consequences

Every record version reaches job-store in order. Duplicate queue rows cost one fetch, also across
priority queues and across days within the retention period. Rawrepo transactions last
milliseconds. Throughput grows with instances and with batches in flight, bound by the record
service.

The harvester tasks database carries a table of up to tens of millions of rows and holds long
transactions. An open batch transaction holds back the vacuum horizon of the whole database,
including the `task` table of `harvester/rr`. Each batch in flight keeps one connection, so
`max_connections` on the shared database must cover them. The batch data source needs connection
leak reclaim off, and the batch connections need TCP keepalive set per session, since the Payara
base image drops JDBC URL parameters.

The lock statement steps over every record in flight at about 4.6 µs each, so the rows in flight
per config are capped. Done rows are kept for a retention period and deleted by a cleanup timer.

The margin is a trade. Too small, and a change from an update-service transaction that runs longer
than the margin can be dropped. Too large, and more queue rows count as new work and are fetched
again. Clock skew between the rawrepo database and the harvester shrinks the effective margin.

`SELECT 1` fencing leaves a gap: a session that ends between the check and the job-store request
can still let a newer job overtake an older one. Closing it would need job-store to take part.

A pooler in front of the tasks database must use session or transaction mode. Statement mode would
release the batch locks after the lock statement.

The cutover stops harvesting for the length of one deploy. A rollback has to drain or requeue the
local table, because its pending rows are already deleted from rawrepo.
