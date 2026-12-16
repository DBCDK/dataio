FROM docker-dbc.artifacts.dbccloud.dk/payara7-micro:${docker.payara.version}
LABEL org.opencontainers.image.authors="${team}"

ENV APP_NAME=${app-name} \
    TZ=Europe/Copenhagen

# Let the EJB container's thread pool grow with the harvest runs.
#
# ScheduledHarvestBean starts three kinds of run per config: the harvest queue ingest, the
# harvest queue processing and the next harvest task. Each is an @Asynchronous EJB method.
# Payara runs those on __ejb-thread-pool, a java.util.concurrent.ThreadPoolExecutor built from
# ejb-container properties, by default thread-core-pool-size 16, thread-max-pool-size 32 and
# thread-queue-capacity Integer.MAX_VALUE (EjbContainerUtilImpl.createThreadPoolExecutor).
#
# A ThreadPoolExecutor starts a thread above its core size only when its queue is full, and an
# unbounded queue never is. The default pool therefore runs at most 16 runs at once and never
# uses its maximum of 32. A process run lasts as long as its config has pending records, which
# can be hours, so 16 configs with a backlog, common after a mass update in rawrepo, would keep
# every other config and every harvest task waiting until one of them ends.
#
# With thread-queue-capacity 0 the pool uses a SynchronousQueue instead: every run beyond the
# core size gets a thread of its own, up to thread-max-pool-size, and threads above the core
# size end after 60 seconds idle (thread-keep-alive-seconds, unchanged).
#
# The maximum does not decide how many threads run, the configs do. ScheduledHarvestBean starts
# at most one run of each of the three kinds per config at a time (ConfigRuns), so the runs take
# at most three threads per enabled config. The maximum only has to stay well above that, also
# when configs are added, and it stops a bug that would start runs without limit at a fixed
# number of threads. Room under it costs nothing, as threads are started only for runs. 200 is a
# round number with that room, not a derived one.
#
# A run started while 200 are going is rejected. ScheduledHarvestBean logs that it could not
# start the run. It holds the config back for 30 seconds for a queue run and tries a harvest task
# again on the next tick.
#
# To check that the settings are in effect: a thread dump taken while more than 16 runs are
# going shows more than 16 __ejb-thread-pool threads.
RUN printf '%s\n' \
  'set configs.config.server-config.ejb-container.property.thread-queue-capacity=0' \
  'set configs.config.server-config.ejb-container.property.thread-max-pool-size=200' \
  >> scripts/prebootcommandfile.txt

ADD target/*.war target/docker/*.json deployments/
