package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.commons.addi.AddiRecord;
import dk.dbc.commons.jsonb.JSONBContext;
import dk.dbc.commons.jsonb.JSONBException;
import dk.dbc.commons.useragent.UserAgent;
import dk.dbc.dataio.commons.time.StopWatch;
import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.dataio.commons.types.Diagnostic;
import dk.dbc.dataio.commons.types.JobSpecification;
import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.rr.v3.queue.PartialBatchException;
import dk.dbc.dataio.harvester.task.TaskRepo;
import dk.dbc.dataio.harvester.task.entity.HarvestTask;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.HarvesterInvalidRecordException;
import dk.dbc.dataio.harvester.types.HarvesterNoContentException;
import dk.dbc.dataio.harvester.types.HarvesterRecord;
import dk.dbc.dataio.harvester.types.HarvesterSourceException;
import dk.dbc.dataio.harvester.types.MarcJSonCollection;
import dk.dbc.dataio.harvester.types.MarcXchangeCollection;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.dataio.harvester.types.SubmitterFilter;
import dk.dbc.dataio.harvester.utils.rawrepo.RawRepo3Connector;
import dk.dbc.httpclient.FailSafeHttpClient;
import dk.dbc.httpclient.HttpClient;
import dk.dbc.invariant.InvariantUtil;
import dk.dbc.log.DBCTrackedLogContext;
import dk.dbc.marc.binding.MarcBinding;
import dk.dbc.marc.binding.MarcRecord;
import dk.dbc.marc.writer.MarcXchangeV1Writer;
import dk.dbc.rawrepo.dto.RecordEntryDTO;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import dk.dbc.rawrepo.queue.ConfigurationException;
import dk.dbc.rawrepo.queue.QueueException;
import dk.dbc.rawrepo.record.RecordServiceConnector;
import dk.dbc.rawrepo.record.RecordServiceConnectorException;
import dk.dbc.rawrepo.record.RecordServiceConnectorNoContentStatusCodeException;
import dk.dbc.vipcore.libraryrules.VipCoreLibraryRulesConnector;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.core.Response;
import net.jodah.failsafe.RetryPolicy;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.MetricUnits;
import org.eclipse.microprofile.metrics.Tag;
import org.glassfish.jersey.client.ClientConfig;
import org.glassfish.jersey.jackson.JacksonFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Fetches rawrepo records for one harvester config and creates dataIO jobs from them, one job per
 * submitter.
 * <p>
 * An operation serves one call of one of two entry points, and each caller creates its own
 * operation. {@link #executeNextTask()} harvests the next harvest task of the config in the task
 * repository, in the caller's JTA transaction, with {@link Fence#NONE}. {@link #executeBatch(List)}
 * harvests the records a harvest queue batch has locked, outside JTA, with the fence of the batch,
 * and reports which records had all their jobs created, so the batch can complete them. The fence
 * is checked before every data file upload and job creation.
 * </p>
 * <p>
 * Both fetch and add records through {@code processRecordHarvestTask}, which subclasses override
 * to unfold a record into several tasks, keep track of the jobs each record goes into, and create
 * the jobs one submitter at a time, each after a check of the fence, stopping at the first failure.
 * Both entry points set the current record before each call of {@code processRecordHarvestTask}.
 * Every job the record is added to is then noted for that record. Only {@link #executeBatch(List)}
 * uses these notes, to report the completed records. {@link #executeNextTask()} ignores them, because a failed job
 * creation rolls back the removal of the whole task.
 * An operation is not safe for concurrent use.
 * </p>
 */
public class HarvestOperation implements AutoCloseable {
    static final int DBC_LIBRARY = 191919;
    static final int DBC_LIBRARY_CATCH_ALL = 999999;

    static final Set<Integer> DBC_COMMUNITY = Stream.of(
            870970, 870971, 190002, 870973, 190004, 870974, 870975, 870976, 870977, 870978, 870979).collect(Collectors.toSet());

    private static final Logger LOGGER = LoggerFactory.getLogger(HarvestOperation.class);
    private static final Map<String, Object> CONNECTOR_CACHE =  new ConcurrentHashMap<>();

    final RRV3HarvesterConfig config;
    final RRV3HarvesterConfig.Content configContent;
    final HarvesterJobBuilderFactory harvesterJobBuilderFactory;
    final VipCoreConnection vipCoreConnection;
    final RawRepo3Connector rawRepoConnector;
    final RecordServiceConnector recordServiceConnector;

    private final Map<Integer, HarvesterJobBuilder> harvesterJobBuilders = new LinkedHashMap<>();
    private final JSONBContext jsonbContext = new JSONBContext();
    private final MarcXchangeV1Writer marcXchangeWriter = getMarcXchangeWriter();
    private final TaskRepo taskRepo;
    private int basedOnJob = 0;
    private final Fence fence;
    private final Map<RecordIdDTO, Set<Integer>> jobSubmitters = new LinkedHashMap<>();
    private RecordIdDTO currentRecord;

    MetricRegistry metricRegistry;

    // TODO: 11/06/2020 If we have no use for the per-instance quantiles calculated on the client side replace with simple timer.
    //                  Note that the simple-timer type is only available from microprofile-metrics v2.3, which is currently not in our payara.
    //                  Alternatively use two counters task_count and task_duration_sum.
    static final Metadata taskDurationTimerMetadata = Metadata.builder()
            .withName("dataio_harvester_rr_dm3_task_duration_timer")
            .withDescription("Duration of harvester tasks")
            .withUnit(MetricUnits.MILLISECONDS).build();
    static final Metadata taskErrorCounterMetadata = Metadata.builder()
            .withName("dataio_harvester_rr_dm3_task_error_counter")
            .withDescription("Number of failing tasks")
            .withUnit("tasks").build();
    static final Metadata exceptionCounterMetadata = Metadata.builder()
            .withName("dataio_harvester_rr_dm3_exception_counter")
            .withDescription("Number of unhandled exceptions caught")
            .withUnit("exceptions").build();

    public HarvestOperation(String consumerId, RRV3HarvesterConfig config,
                            HarvesterJobBuilderFactory harvesterJobBuilderFactory,
                            TaskRepo taskRepo, VipCoreLibraryRulesConnector vipCoreLibraryRulesConnector, MetricRegistry metricRegistry,
                            Fence fence)
            throws QueueException, SQLException, ConfigurationException {
        this(consumerId, config, harvesterJobBuilderFactory, taskRepo,
                new VipCoreConnection(vipCoreLibraryRulesConnector), null, null, metricRegistry, fence);
    }

    HarvestOperation(String consumerId, RRV3HarvesterConfig config, HarvesterJobBuilderFactory harvesterJobBuilderFactory, TaskRepo taskRepo,
                     VipCoreConnection vipCoreConnection, RawRepo3Connector rawRepoConnector, RecordServiceConnector recordServiceConnector,
                     MetricRegistry metricRegistry, Fence fence) throws QueueException, SQLException, ConfigurationException {
        this.config = InvariantUtil.checkNotNullOrThrow(config, "config");
        configContent = config.getContent();
        this.harvesterJobBuilderFactory = InvariantUtil.checkNotNullOrThrow(harvesterJobBuilderFactory, "harvesterJobBuilderFactory");
        this.taskRepo = InvariantUtil.checkNotNullOrThrow(taskRepo, "taskRepo");
        this.vipCoreConnection = InvariantUtil.checkNotNullOrThrow(vipCoreConnection, "vipCoreConnection");
        this.rawRepoConnector = rawRepoConnector != null ? rawRepoConnector : getRawRepoConnector(config,
                InvariantUtil.checkNotNullOrThrow(consumerId, "consumerId"));
        this.recordServiceConnector = recordServiceConnector == null
                ? (RecordServiceConnector) CONNECTOR_CACHE.computeIfAbsent(this.rawRepoConnector.getRecordServiceUrl(), url -> getRawRepoRecordServiceConnector(url))
                : recordServiceConnector;
        this.metricRegistry = metricRegistry;
        this.fence = Objects.requireNonNull(fence, "fence");
    }

    /**
     * Harvests every record of the next harvest task of the config in the task repository,
     * creates dataIO jobs from them and removes the task, all in the caller's transaction. A
     * record that cannot be fetched goes into its job as failed.
     * <p>
     * The task is processed as a whole, regardless of the batch size of the config. When a job
     * cannot be created, the removal of the task rolls back with the caller's transaction. The task
     * then runs again, and any jobs of the task already created get duplicates.
     * </p>
     *
     * @return number of record tasks processed, including the tasks added for {@link #DBC_LIBRARY}
     * @throws HarvesterException on failure to create the jobs
     */
    public int executeNextTask() throws HarvesterException {
        try {
            StopWatch stopWatch = new StopWatch();
            Optional<HarvestTask> next = taskRepo.findNextHarvestTask(config.getId());
            if (next.isEmpty()) {
                return 0;
            }
            HarvestTask task = next.get();
            basedOnJob = Objects.requireNonNullElse(task.getBasedOnJob(), 0);
            List<RawRepoRecordHarvestTask> recordTasks = TaskRecords.toRecordHarvestTasks(task.getRecords());
            for (RawRepoRecordHarvestTask recordTask : recordTasks) {
                LOGGER.info("{} ready for harvesting", recordTask.getRecordId());
                // Tracked for addToJob only, this path ignores what createJobs reports
                currentRecord = recordTask.getRecordId();
                processRecordHarvestTask(recordTask);
            }
            createJobs();
            taskRepo.getEntityManager().remove(task);
            if (!recordTasks.isEmpty()) {
                LOGGER.info("Processed {} items from {} queue in {} ms", recordTasks.size(),
                        configContent.getConsumerId(), stopWatch.getElapsedTime());
            }
            return recordTasks.size();
        } catch (HarvesterException e) {
            LOGGER.error(e.getMessage());
            metricRegistry.counter(exceptionCounterMetadata, new Tag("config", configContent.getId())).inc();
            throw e;
        } finally {
            closeHarvesterJobBuilders();
        }
    }

    /**
     * Fetches the given records, adds them to the jobs of their submitters and creates the jobs.
     * <p>
     * A record can go into the jobs of several submitters, when a subclass unfolds it into several
     * tasks, or into none, when it is skipped. The jobs are created one submitter at a time, each
     * after a check of the fence of the operation, and the first failure stops the creation of
     * the rest. A record is returned when every job it went into was created, or when it went into
     * none.
     * </p>
     *
     * @param recordIds records to harvest
     * @return records whose jobs were all created
     * @throws PartialBatchException when a job could not be created, holding the records whose
     *                               jobs were all created before that
     * @throws HarvesterException    on any other failure, no job created
     */
    public List<RecordIdDTO> executeBatch(List<RecordIdDTO> recordIds) throws HarvesterException {
        StopWatch stopWatch = new StopWatch();
        jobSubmitters.clear();
        try {
            Predicate<Integer> submitterSkip = getSubmitterSkipPredicate();
            for (RecordIdDTO recordId : recordIds) {
                jobSubmitters.put(recordId, new HashSet<>());
                if (submitterSkip.test(recordId.getAgencyId())) {
                    LOGGER.debug("Skipping record {} due to filter {}", recordId, configContent.getSubmitterFilter());
                    continue;
                }
                currentRecord = recordId;
                processRecordHarvestTask(new RawRepoRecordHarvestTask()
                        .withRecordId(recordId)
                        .withAddiMetaData(new AddiMetaData()
                                .withBibliographicRecordId(recordId.getBibliographicRecordId())
                                .withSubmitterNumber(recordId.getAgencyId())));
            }
            List<RecordIdDTO> completed = createJobs();
            LOGGER.info("Processed {} records in {} ms", recordIds.size(), stopWatch.getElapsedTime());
            return completed;
        } catch (HarvesterException e) {
            metricRegistry.counter(exceptionCounterMetadata, new Tag("config", configContent.getId())).inc();
            throw e;
        } finally {
            closeHarvesterJobBuilders();
        }
    }

    @Override
    public void close() {}

    public List<RawRepoRecordHarvestTask> preprocessRecordHarvestTask(RawRepoRecordHarvestTask task) {
        return List.of();
    }

    void processRecordHarvestTask(RawRepoRecordHarvestTask recordHarvestTask) throws HarvesterException {
        RecordEntryDTO recordData = null;
        long taskStartTime = System.currentTimeMillis();
        try {
            recordData = fetchRecord(recordHarvestTask.getRecordId());
            DBCTrackedLogContext.setTrackingId(recordData.getTrackingId());
            final AddiMetaData addiMetaData = recordHarvestTask.getAddiMetaData()
                    .withTrackingId(recordData.getTrackingId())
                    .withCreationDate(getRecordCreationDate(recordData));

            RecordIdDTO recordId = recordData.getRecordId();
            if (recordIsToBeIncluded(recordData, recordHarvestTask.isForceAdd())) {
                final Map<String, RecordEntryDTO> recordCollection = getRecordCollection(recordId);
                // refresh record data and id with merged content from record collection
                recordData = getRecordEntryFromCollection(recordId, recordCollection);
                recordId = recordData.getRecordId();
                updateMetaData(recordData, addiMetaData);
                if (recordId.getAgencyId() != addiMetaData.submitterNumber()) {
                    if (getSubmitterSkipPredicate().test(addiMetaData.submitterNumber())) {
                        LOGGER.debug("Skipping record {} due to filter on enrichment trail agencyId {}: {}",
                                recordId, addiMetaData.submitterNumber(), configContent.getSubmitterFilter());
                        return;
                    }
                }
                final MarcJSonCollection marcJSonCollection = getMarcJsonCollection(recordId, recordCollection);
                final HarvesterRecord<MarcRecord> contentForRecord = toMarcXchangeCollection(marcJSonCollection);
                addToJob(addiMetaData.submitterNumber(), createAddiRecord(addiMetaData, contentForRecord.asBytes()));
            }
        } catch (HarvesterNoContentException e) {
            LOGGER.info("Skipping 'No Content' record {}", e.getMessage());
        } catch (HarvesterInvalidRecordException | HarvesterSourceException e) {
            final String errorMsg = String.format("Harvesting RawRepo %s failed: %s", recordHarvestTask.getRecordId(), e.getMessage());
            LOGGER.error(errorMsg);

            // ToDo: 2026-02-10 This is a temporary workaround that should be removed once the RR service is stable.
            final Integer submitter = recordHarvestTask.getAddiMetaData().submitterNumber();
            if (submitter == DBC_LIBRARY) {
                // Temporary special case error handling for DBC records.
                // Something broke in the RR service, which means the enrichment trail
                // cannot be deduced. To avoid creating jobs with 191919 submitter,
                // replace with the CATCH_ALL submitter.
                recordHarvestTask.getAddiMetaData().withSubmitterNumber(DBC_LIBRARY_CATCH_ALL);
            }

            addToJob(recordHarvestTask.getAddiMetaData().submitterNumber(),
                    createAddiRecord(recordHarvestTask.getAddiMetaData().withDiagnostic(
                                    new Diagnostic(Diagnostic.Level.FATAL, errorMsg)),
                            recordData == null ? null : getRecordContent(recordData.getRecordId(), recordData)));

            metricRegistry.counter(taskErrorCounterMetadata,
                    new Tag("config", config.getContent().getId())).inc();

        } finally {
            metricRegistry.timer(taskDurationTimerMetadata, new Tag("config", config.getContent().getId()))
                    .update(Duration.ofMillis(System.currentTimeMillis() - taskStartTime));

            DBCTrackedLogContext.remove();
        }
    }

    RawRepo3Connector getRawRepoConnector(RRV3HarvesterConfig config, String consumerId)
            throws NullPointerException, IllegalArgumentException, IllegalStateException {
        return new RawRepo3Connector(config.getContent().getResource(), consumerId);
    }

    RecordServiceConnector getRawRepoRecordServiceConnector(String recordServiceUrl) {
        RetryPolicy<Response> retryPolicy = new RetryPolicy<Response>()
                .handle(ProcessingException.class)
                .handleResultIf(response -> response.getStatus() == 404
                        || response.getStatus() == 502
                        || response.getStatus() == 503)
                .withDelay(Duration.ofSeconds(5))
                .withMaxRetries(3);

        Client client = HttpClient.newClient(new ClientConfig()
                .register(new JacksonFeature()));
        FailSafeHttpClient failSafeHttpClient = FailSafeHttpClient.create(client,
                UserAgent.forInternalRequests(), retryPolicy);

        return new RecordServiceConnector(failSafeHttpClient, recordServiceUrl);
    }

    JobSpecification getJobSpecificationTemplate(int agencyId) {
        final JobSpecification.Ancestry ancestry = new JobSpecification.Ancestry()
                .withHarvesterToken(config.getHarvesterToken());
        if (basedOnJob > 0) {
            ancestry.withPreviousJobId(basedOnJob);
        }

        return new JobSpecification()
                .withPackaging("addi-xml")
                .withFormat(getFormat(agencyId))
                .withCharset("utf8")
                .withDestination(configContent.getDestination())
                .withSubmitterId(agencyId)
                .withType(configContent.getType())
                .withAncestry(ancestry);
    }

    int getAgencyIdFromEnrichmentTrail(RecordEntryDTO recordData) throws HarvesterInvalidRecordException {
        final String enrichmentTrail = recordData.getEnrichmentTrail();
        if (enrichmentTrail == null || enrichmentTrail.trim().isEmpty()) {
            throw new HarvesterInvalidRecordException(String.format(
                    "Record with ID %s has no enrichment trail '%s'", recordData.getRecordId(), enrichmentTrail));
        }
        final Optional<String> agencyIdAsString = Arrays.stream(enrichmentTrail.split(","))
                .filter(agencyId -> agencyId.startsWith("870") || agencyId.startsWith("19000"))
                .findFirst();
        try {
            if (agencyIdAsString.isPresent()) {
                return Integer.parseInt(agencyIdAsString.get());
            } else {
                throw new HarvesterInvalidRecordException(String.format(
                        "Record with ID %s has no 870* or 19000* in its enrichment trail '%s'", recordData.getRecordId(), enrichmentTrail));
            }
        } catch (NumberFormatException e) {
            throw new HarvesterInvalidRecordException(String.format(
                    "Record with ID %s has invalid 870* or 19000* agency ID in its enrichment trail '%s'", recordData.getRecordId(), enrichmentTrail));
        }
    }

    MarcJSonCollection getMarcJsonCollection(RecordIdDTO recordId, Map<String, RecordEntryDTO> records) throws HarvesterException {
        MarcJSonCollection marcJSonCollection = new MarcJSonCollection();
        marcJSonCollection.addMember(getRecordContent(recordId, records));
        if (configContent.hasIncludeRelations()) {
            for (RecordEntryDTO recordData : records.values()) {
                if (recordId.equals(recordData.getRecordId())) {
                    continue;
                }
                LOGGER.debug("Adding {} member to {} marcjson collection", recordData.getRecordId(), recordId);
                marcJSonCollection.addMember(getRecordContent(recordData.getRecordId(), recordData));
            }
        }
        return marcJSonCollection;
    }

    Predicate<Integer> getSubmitterSkipPredicate() {
        final SubmitterFilter submitterFilter = configContent.getSubmitterFilter();
        if (submitterFilter == null) {
            return submitterNumber -> false;
        }
        return submitterFilter::shouldSkip;
    }

    RecordEntryDTO fetchRecord(RecordIdDTO recordId)
            throws HarvesterSourceException, HarvesterInvalidRecordException {
        try {
            RecordEntryDTO recordData = recordServiceConnector.getRecordData(recordId);
            if (recordData == null) {
                throw new HarvesterInvalidRecordException("Record for " + recordId + " was not found");
            }
            return recordData;
        } catch (RecordServiceConnectorNoContentStatusCodeException e) {
            throw new HarvesterNoContentException(recordId.toString() + " - fetchRecord");
        } catch (RecordServiceConnectorException e) {
            throw new HarvesterSourceException("Unable to fetch record for " +
                    recordId.getAgencyId() + ":" + recordId.getBibliographicRecordId() + ". " + e.getMessage(), e);
        }
    }

    Map<String, RecordEntryDTO> fetchRecordCollection(RecordIdDTO recordId)
            throws HarvesterInvalidRecordException, HarvesterSourceException {
        try {
            RecordServiceConnector.Params params = new RecordServiceConnector.Params().withExpand(configContent.expand());
            List<RecordEntryDTO> recordDataCollection = recordServiceConnector.getRecordDataCollectionDataIO(recordId, params);
            if (recordDataCollection == null || recordDataCollection.isEmpty()) {
                throw new HarvesterInvalidRecordException("Record for " + recordId + " was not found");
            }
            return recordDataCollection.stream().collect(Collectors.groupingBy(e -> e.getRecordId().getBibliographicRecordId(), Collectors.reducing(null, (e1, e2) -> e1 == null ? e2 : e1)));
        } catch (RecordServiceConnectorNoContentStatusCodeException e) {
            throw new HarvesterNoContentException(recordId.toString() + " - fetchRecordCollection");
        } catch (RecordServiceConnectorException e) {
            throw new HarvesterSourceException("Unable to fetch record for " + recordId.getAgencyId() + ":" + recordId.getBibliographicRecordId() + ". " + e.getMessage(), e);
        }
    }

    private boolean recordIsToBeIncluded(RecordEntryDTO recordData, boolean treatAsDeleted) {
        final int agencyId = recordData.getRecordId().getAgencyId();
        final boolean isDbcLibrary = agencyId == DBC_LIBRARY;
        final boolean isDbcCommunity = DBC_COMMUNITY.contains(agencyId);
        treatAsDeleted = treatAsDeleted || recordData.isDeleted();

        // Only special-case handling for DBC agencies; everything else is included.

        if (isDbcLibrary && treatAsDeleted) {
            // If the record is to be treated as deleted and agency is DBC Library, skip it.
            return false;
        }

        if (isDbcCommunity && !treatAsDeleted) {
            // If the record is not to be treated as deleted and agency is in DBC Community, skip it.
            return false;
        }

        return true;
    }

    private HarvesterJobBuilder getHarvesterJobBuilder(int agencyId) throws HarvesterException {
        return harvesterJobBuilders.computeIfAbsent(agencyId, id -> harvesterJobBuilderFactory.newHarvesterJobBuilder(getJobSpecificationTemplate(id), fence));
    }

    private void addToJob(int submitter, AddiRecord addiRecord) throws HarvesterException {
        getHarvesterJobBuilder(submitter).addRecord(addiRecord);
        jobSubmitters.computeIfAbsent(currentRecord, id -> new HashSet<>()).add(submitter);
    }

    private List<RecordIdDTO> createJobs() throws HarvesterException {
        Set<Integer> created = new HashSet<>();
        HarvesterException failure = null;
        for (Map.Entry<Integer, HarvesterJobBuilder> entry : harvesterJobBuilders.entrySet()) {
            try {
                fence.check();
                if (entry.getValue().build().isEmpty()) {
                    throw new HarvesterException("No job was created for submitter " + entry.getKey());
                }
                created.add(entry.getKey());
            } catch (HarvesterException e) {
                LOGGER.error("Failed to create the job for {}", entry.getKey(), e);
                failure = e;
                break;
            } catch (RuntimeException e) {
                LOGGER.error("Failed to create the job for {}", entry.getKey(), e);
                failure = new HarvesterException("Failed to create the job for " + entry.getKey(), e);
                break;
            }
        }
        List<RecordIdDTO> completed = jobSubmitters.entrySet().stream()
                .filter(entry -> created.containsAll(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
        if (failure != null) {
            throw new PartialBatchException(failure, completed, created.size());
        }
        return completed;
    }

    private void closeHarvesterJobBuilders() {
        for (Map.Entry<Integer, HarvesterJobBuilder> entry : harvesterJobBuilders.entrySet()) {
            try {
                entry.getValue().close();
            } catch (Exception e) {
                LOGGER.warn("Unable to close HarvesterJobBuilder for {}", entry.getKey());
            }
        }
        harvesterJobBuilders.clear();
    }

    // Fetches rawrepo record collection associated with given record ID
    private Map<String, RecordEntryDTO> getRecordCollection(RecordIdDTO recordId) throws HarvesterException {
        final Map<String, RecordEntryDTO> records;
        try {
            records = fetchRecordCollection(recordId);
        } catch (HarvesterInvalidRecordException e) {
            throw new HarvesterSourceException("Unable to fetch record collection for " + recordId + ": " + e.getMessage(), e);
        }
        if (records.isEmpty()) {
            throw new HarvesterInvalidRecordException("Empty record collection returned for " + recordId);
        }
        return records;
    }

    // Extracts record from record collection
    private RecordEntryDTO getRecordEntryFromCollection(RecordIdDTO recordId, Map<String, RecordEntryDTO> records) throws HarvesterInvalidRecordException {
        final RecordEntryDTO record = records.get(recordId.getBibliographicRecordId());
        if (record == null) {
            throw new HarvesterInvalidRecordException(String.format(
                    "Record %s was not found in collection", recordId));
        }
        return record;
    }

    // Updates metadata associated with given record
    private void updateMetaData(RecordEntryDTO recordData, AddiMetaData addiMetaData) {
        if (configContent.hasIncludeLibraryRules()) {
            addiMetaData.withLibraryRules(vipCoreConnection.getLibraryRules(
                    addiMetaData.submitterNumber(), addiMetaData.trackingId()));
        }
        if (addiMetaData.submitterNumber() == DBC_LIBRARY) {
            // extract agency ID from enrichment trail if the record has agency ID 191919.
            addiMetaData.withSubmitterNumber(getAgencyIdFromEnrichmentTrail(recordData));
        }
        addiMetaData.withEnrichmentTrail(recordData.getEnrichmentTrail());
        addiMetaData.withFormat(getFormat(addiMetaData.submitterNumber()));
    }

    // The existing dataIO flows that work on rawrepo data all currently expect to be given marcXchange.
    // In the future, we should consider having DAM change the dataIO flows to accept marcjson directly instead.
    private MarcXchangeCollection toMarcXchangeCollection(MarcJSonCollection marcJSonCollection) {
        final MarcXchangeCollection marcXchangeCollection = new MarcXchangeCollection();
        for (MarcBinding marcBinding : marcJSonCollection.getRecords()) {
            marcXchangeCollection.addMember(marcXchangeWriter.writeBinding(marcBinding, StandardCharsets.UTF_8));
        }
        return marcXchangeCollection;
    }

    private MarcXchangeV1Writer getMarcXchangeWriter() {
        final MarcXchangeV1Writer marcXchangeWriter = new MarcXchangeV1Writer();
        marcXchangeWriter.setProperty(MarcXchangeV1Writer.Property.ADD_COLLECTION_WRAPPER, false);
        marcXchangeWriter.setProperty(MarcXchangeV1Writer.Property.ADD_XML_DECLARATION, false);
        return marcXchangeWriter;
    }

    private byte[] getRecordContent(RecordIdDTO recordId, Map<String, RecordEntryDTO> records) throws HarvesterInvalidRecordException {
        return getRecordContent(recordId, records.get(recordId.getBibliographicRecordId()));
    }

    private byte[] getRecordContent(RecordIdDTO recordId, RecordEntryDTO record) throws HarvesterInvalidRecordException {
        if (record == null) {
            throw new HarvesterInvalidRecordException(String.format("Record %s has null-valued content", recordId));
        }
        if(record.getContent() == null) return null;
        return record.getContent().toString().getBytes();
    }

    private Date getRecordCreationDate(RecordEntryDTO recordData) throws HarvesterInvalidRecordException {
        if (recordData.getCreated() == null) {
            throw new HarvesterInvalidRecordException("Record creation date is null");
        }
        final Instant created = Instant.parse(recordData.getCreated());
        return Date.from(created);
    }

    private String getFormat(int agencyId) {
        final String formatOverride = configContent.getFormatOverrides().get(agencyId);
        return formatOverride != null ? formatOverride : configContent.getFormat();
    }

    private AddiRecord createAddiRecord(AddiMetaData metaData, byte[] content) throws HarvesterException {
        try {
            return new AddiRecord(jsonbContext.marshall(metaData).getBytes(StandardCharsets.UTF_8), content);
        } catch (JSONBException e) {
            throw new HarvesterException(e);
        }
    }
}
