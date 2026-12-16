package dk.dbc.dataio.harvester.rr.v3;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dk.dbc.commons.addi.AddiRecord;
import dk.dbc.commons.jsonb.JSONBContext;
import dk.dbc.commons.jsonb.JSONBException;
import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.dataio.commons.types.JobSpecification;
import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.rr.v3.queue.PartialBatchException;
import dk.dbc.dataio.harvester.task.TaskRepo;
import dk.dbc.dataio.harvester.task.entity.HarvestTask;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.HarvesterInvalidRecordException;
import dk.dbc.dataio.harvester.types.HarvesterSourceException;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.dataio.harvester.utils.rawrepo.BatchFetcher;
import dk.dbc.dataio.harvester.utils.rawrepo.RawRepo3Connector;
import dk.dbc.dataio.jobstore.types.JobInfoSnapshot;
import dk.dbc.rawrepo.MockedQueueItem;
import dk.dbc.rawrepo.dto.RecordEntryDTO;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import dk.dbc.rawrepo.queue.ConfigurationException;
import dk.dbc.rawrepo.queue.QueueException;
import dk.dbc.rawrepo.queue.QueueItem;
import dk.dbc.rawrepo.record.RecordServiceConnector;
import dk.dbc.rawrepo.record.RecordServiceConnectorException;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.metrics.Counter;
import org.eclipse.microprofile.metrics.Metadata;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.Tag;
import org.eclipse.microprofile.metrics.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.function.Consumer;

import static dk.dbc.commons.testutil.Assert.assertThat;
import static dk.dbc.commons.testutil.Assert.isThrowing;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static dk.dbc.dataio.harvester.rr.v3.HarvesterTestUtil.harvest;

@SuppressWarnings("resource")
public class  HarvestOperationTest {
    public static final RecordIdDTO DBC_RECORD_ID = new RecordIdDTO("record", HarvestOperation.DBC_LIBRARY);
    public static final RecordEntryDTO RECORD = new RecordEntryBuilder().defaults("record", 710100).build();
    public static final int AGENCY_ID = 424242;
    public final static VipCoreConnection VIP_CORE_CONNECTION = mock(VipCoreConnection.class);
    public static final MetricRegistry metricRegistry = mock(MetricRegistry.class);
    private final Timer timer = mock(Timer.class);
    private final Counter counter = mock(Counter.class);
    final EntityManager entityManager = mock(EntityManager.class);
    final HarvesterJobBuilderFactory harvesterJobBuilderFactory = mock(HarvesterJobBuilderFactory.class);
    final HarvesterJobBuilder harvesterJobBuilder = mock(HarvesterJobBuilder.class);
    RawRepo3Connector rawRepoConnector;
    final RecordServiceConnector rawRepoRecordServiceConnector = mock(RecordServiceConnector.class);
    final JSONBContext jsonbContext = new JSONBContext();
    private final JobSpecification defaultJobSpecificationTemplate = getJobSpecification();

    @BeforeEach
    public void setupTest() throws RecordServiceConnectorException, HarvesterException {
        rawRepoConnector = rawRepo3Connector(RECORD.getRecordId());
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(any(RecordIdDTO.class)))
                .thenReturn(List.of(RECORD));
        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class))).thenReturn(RECORD);
        when(harvesterJobBuilderFactory.newHarvesterJobBuilder(any(JobSpecification.class), any(Fence.class))).thenReturn(harvesterJobBuilder);
        when(harvesterJobBuilder.build()).thenReturn(Optional.of(new JobInfoSnapshot()));
        when(metricRegistry.timer(any(Metadata.class), any(Tag.class))).thenReturn(timer);
        when(metricRegistry.counter(any(Metadata.class), any(Tag.class))).thenReturn(counter);
        doNothing().when(timer).update(Duration.ofMillis(anyLong()));
        doNothing().when(counter).inc();
    }

    @Test
    public void constructor_noOpenAgencyTargetIsConfigured_throws() {
        RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig();
        assertThat(() -> new HarvestOperation("key", config,
                        harvesterJobBuilderFactory, newTaskRepo(), null, metricRegistry, Fence.NONE),
                isThrowing(IllegalArgumentException.class));
    }

    @Test
    public void execute_rawRepoConnectorFetchRecordCollectionThrowsSqlException_recordIsFailed() throws RecordServiceConnectorException, HarvesterException {
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(any(RecordIdDTO.class)))
                .thenThrow(new RecordServiceConnectorException("Record not found"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoConnectorFetchRecordThrowsSqlException_recordIsFailed() throws Exception {
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(any(RecordIdDTO.class)))
                .thenReturn(List.of(RECORD));

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class)))
                .thenThrow(new RecordServiceConnectorException("Record not found"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoConnectorFetchRecordThrowsRawRepoException_recordIsFailed() throws Exception {
        RecordEntryDTO record = new RecordEntryBuilder()
                .id(RECORD.getRecordId())
                .createdNow()
                .deleteContent('e')
                .deleted()
                .build();

        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenReturn(List.of(record));

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class)))
                .thenThrow(new RecordServiceConnectorException("Record not found"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoConnectorFetchRecordThrowsRawRepoExceptionForDBCLibrary_recordIsFailedAsCatchAllLibrary() throws Exception {
        rawRepoConnector = rawRepo3Connector(DBC_RECORD_ID);
        RecordEntryDTO record = new RecordEntryBuilder()
                .id(DBC_RECORD_ID)
                .createdNow()
                .deleteContent('e')
                .deleted()
                .build();

        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenReturn(List.of(record));

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class)))
                .thenThrow(new RecordServiceConnectorException("getRecordData failed"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());

        AddiRecord addiRecord = addiRecordCaptor.getValue();
        assertHasDiagnostic(addiRecord);
        assertThat("AddiRecord submitter number", getAddiMetaData(addiRecord).submitterNumber(),
                is(HarvestOperation.DBC_LIBRARY_CATCH_ALL));
    }

    @Test
    public void execute_rawRepoConnectorGetRecordDataCollectionDataIOThrowsRawRepoExceptionForDBCLibrary_recordIsFailedAsCatchAllLibrary() throws Exception {
        rawRepoConnector = rawRepo3Connector(DBC_RECORD_ID);
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenThrow(new RecordServiceConnectorException("getRecordDataCollectionDataIO failed"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());

        AddiRecord addiRecord = addiRecordCaptor.getValue();
        assertHasDiagnostic(addiRecord);
        assertThat("AddiRecord submitter number", getAddiMetaData(addiRecord).submitterNumber(),
                is(HarvestOperation.DBC_LIBRARY_CATCH_ALL));
    }

    @Test
    public void execute_rawRepoConnectorFetchRecordCollectionThrowsRawRepoException_recordIsFailed() throws RecordServiceConnectorException, HarvesterException {
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenThrow(new RecordServiceConnectorException("Record not found"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoConnectorFetchRecordCollectionThrowsMarcXMergerException_recordIsFailed() throws RecordServiceConnectorException, HarvesterException {
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenThrow(new RecordServiceConnectorException("Could not merge records"));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoRecordHasInvalidXmlContent_recordIsFailed() throws HarvesterException, RecordServiceConnectorException {
        RecordEntryDTO rrRecord = new RecordEntryBuilder()
                .id(RECORD.getRecordId())
                .createdNow()
                .set(r -> r.setContent(JsonNodeFactory.instance.textNode("garbage")))
                .build();

        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenReturn(List.of(rrRecord));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoRecordHasNoCreationDate_recordIsFailed()
            throws RecordServiceConnectorException, HarvesterException {
        RecordEntryDTO rrRecord = new RecordEntryBuilder()
                .defaults(RECORD.getRecordId())
                .set(r -> r.setCreated(null))
                .build();

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class))).thenReturn(rrRecord);

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_rawRepoReturnsEmptyCollection_recordIsFailed()
            throws RecordServiceConnectorException, HarvesterException {
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenReturn(List.of());

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);

        ArgumentCaptor<AddiRecord> addiRecordCaptor = ArgumentCaptor.forClass(AddiRecord.class);
        verify(harvesterJobBuilder, times(1)).addRecord(addiRecordCaptor.capture());
        assertHasDiagnostic(addiRecordCaptor.getValue());
    }

    @Test
    public void execute_harvesterJobBuilderThrowsHarvesterException_throws() throws HarvesterException {
        when(harvesterJobBuilder.build()).thenThrow(new HarvesterException("DIED"));

        HarvestOperation harvestOperation = newHarvestOperation();
        PartialBatchException failure = assertThrows(PartialBatchException.class, () -> harvest(harvestOperation));
        assertThat("completed", failure.completed().isEmpty(), is(true));
    }

    @Test
    public void execute_rawRepoDeleteRecordHasAgencyIdContainedInExcludedSet_recordIsProcessed()
            throws SQLException, RecordServiceConnectorException, HarvesterException, QueueException {
        RecordEntryDTO record = new RecordEntryBuilder()
                .defaults("record", 870970)
                .deleteContent('e')
                .deleted()
                .build();
        QueueItem queueItem = getQueueItem(record.getRecordId());

        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(any(RecordIdDTO.class)))
                .thenReturn(List.of(record));

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class))).thenReturn(record);

        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(harvest(harvestOperation), contains(RECORD.getRecordId()));
        verify(rawRepoRecordServiceConnector, times(1))
                .getRecordData(any(RecordIdDTO.class));
        verify(rawRepoRecordServiceConnector, times(1))
                .getRecordDataCollectionDataIO(any(RecordIdDTO.class), any(RecordServiceConnector.Params.class));
    }

    @Test
    public void execute_rawRepoDeleteRecordHasDbcId_recordIsSkipped()
            throws SQLException, RecordServiceConnectorException, HarvesterException, QueueException {
        QueueItem queueItem = getQueueItem(DBC_RECORD_ID);
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().deleted().deleteContent('e').build();

//        when(rawRepoConnector.dequeue(anyString()))
//                .thenReturn(queueItem)
//                .thenReturn(null);

        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(any(RecordIdDTO.class)))
                .thenReturn(List.of(record));

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class))).thenReturn(record);

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);
        verify(rawRepoRecordServiceConnector, times(1))
                .getRecordData(any(RecordIdDTO.class));
        verify(rawRepoRecordServiceConnector, times(0))
                .getRecordDataCollectionDataIO(any(RecordIdDTO.class), any(RecordServiceConnector.Params.class));
    }

    @Test
    public void execute_recordIsSkippedByDefaultSubmitterFilter() throws RecordServiceConnectorException {
        RecordIdDTO recordFrom190002 = new RecordIdDTO("123456789", 190002);
        rawRepoConnector = rawRepo3Connector(recordFrom190002);

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);
        verify(rawRepoRecordServiceConnector, times(0))
                .getRecordData(any(RecordIdDTO.class));
        verify(harvesterJobBuilder, times(0))
                .addRecord(any(AddiRecord.class));
    }

    @Test
    public void execute_enrichmentRecordIsSkippedByDefaultSubmitterFilter() throws RecordServiceConnectorException {
        RecordIdDTO enrichmentRecordFrom190002 = new RecordIdDTO("123456789", 191919);
        rawRepoConnector = rawRepo3Connector(enrichmentRecordFrom190002);

        final RecordEntryDTO enrichmentRecord = new RecordEntryBuilder()
                .defaults(enrichmentRecordFrom190002.getBibliographicRecordId(), enrichmentRecordFrom190002.getAgencyId())
                .trail("190002,191919")
                .build();

        when(rawRepoRecordServiceConnector.getRecordData(eq(enrichmentRecordFrom190002)))
                .thenReturn(enrichmentRecord);
        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                eq(enrichmentRecordFrom190002), any(RecordServiceConnector.Params.class)))
                .thenReturn(List.of(enrichmentRecord));

        HarvestOperation harvestOperation = newHarvestOperation();
        harvest(harvestOperation);
        verify(harvesterJobBuilder, times(0))
                .addRecord(any(AddiRecord.class));
    }

    @Test
    public void getJobSpecificationTemplate_interpolatesConfigValues() {
        RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig();
        JobSpecification expectedJobSpecificationTemplate = defaultJobSpecificationTemplate
                .withAncestry(new JobSpecification.Ancestry().withHarvesterToken(config.getHarvesterToken()));

        config.getContent()
                .withConsumerId("consumerId")
                .withFormat(expectedJobSpecificationTemplate.getFormat())
                .withDestination(expectedJobSpecificationTemplate.getDestination());
        HarvestOperation harvestOperation = newHarvestOperation(rawRepoConnector, config);

        assertThat(harvestOperation.getJobSpecificationTemplate(AGENCY_ID), is(expectedJobSpecificationTemplate));
    }

    @Test
    public void getJobSpecificationTemplate_interpolatesConfigWithFormatOverrides() {
        final String consumerId = "rrConsumer";
        final String formatOverride = "alternativeFormat";

        RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig();

        JobSpecification expectedJobSpecificationTemplate = defaultJobSpecificationTemplate
                .withFormat(formatOverride)
                .withAncestry(new JobSpecification.Ancestry().withHarvesterToken(config.getHarvesterToken()));

        config.getContent()
                .withConsumerId(consumerId)
                .withDestination(expectedJobSpecificationTemplate.getDestination())
                .withFormat("format")
                .withFormatOverridesEntry(AGENCY_ID, formatOverride);
        HarvestOperation harvestOperation = newHarvestOperation(rawRepoConnector, config);

        assertThat(harvestOperation.getJobSpecificationTemplate(AGENCY_ID), is(expectedJobSpecificationTemplate));
    }

    @Test
    public void getJobSpecificationTemplate_harvestOperationConfigJobTypeIsSetToTransientAsDefault() {
        RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig();
        HarvestOperation harvestOperation = newHarvestOperation(rawRepoConnector, config);
        assertThat(harvestOperation.getJobSpecificationTemplate(AGENCY_ID).getType(), is(JobSpecification.Type.TRANSIENT));
    }

    @Test
    public void getJobSpecificationTemplate_harvestOperationConfigJobTypeCanBeChangedFromDefault() {
        RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig();
        config.getContent().withType(JobSpecification.Type.TEST);
        HarvestOperation harvestOperation = newHarvestOperation(rawRepoConnector, config);
        assertThat(harvestOperation.getJobSpecificationTemplate(AGENCY_ID).getType(), is(JobSpecification.Type.TEST));
    }

    @Test
    public void getAgencyId_DBC_enrichmentTrailArgIsNull_throws() {
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().trail(null).build();
        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(() -> harvestOperation.getAgencyIdFromEnrichmentTrail(record), isThrowing(HarvesterInvalidRecordException.class));
    }

    @Test
    public void getAgencyId_DBC_enrichmentTrailArgIsEmpty_throws() {
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().trail(" ").build();
        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(() -> harvestOperation.getAgencyIdFromEnrichmentTrail(record), isThrowing(HarvesterInvalidRecordException.class));
    }

    @Test
    public void getAgencyId_DBC_no870TrailFound_throws() {
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().trail("191919,123456").build();
        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(() -> harvestOperation.getAgencyIdFromEnrichmentTrail(record), isThrowing(HarvesterInvalidRecordException.class));
    }

    @Test
    public void getAgencyId_DBC_invalid870TrailFound_throws() {
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().trail("191919,870abc").build();
        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(() -> harvestOperation.getAgencyIdFromEnrichmentTrail(record), isThrowing(HarvesterInvalidRecordException.class));
    }

    @Test
    public void getAgencyId_DBC_returnsAgencyIdFromEnrichmentTrail() throws HarvesterInvalidRecordException {
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().trail("191919,870970").build();
        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(harvestOperation.getAgencyIdFromEnrichmentTrail(record), is(870970));
    }

    @Test
    public void getAgencyId_DBC_returnsAutomarcAgencyIdFromEnrichmentTrail() throws HarvesterInvalidRecordException {
        RecordEntryDTO record = new RecordEntryBuilder().id(DBC_RECORD_ID).createdNow().trail("190004,191919").build();
        HarvestOperation harvestOperation = newHarvestOperation();
        assertThat(harvestOperation.getAgencyIdFromEnrichmentTrail(record), is(190004));
    }

    @Test
    public void fetchRecord_returnRecord() throws RecordServiceConnectorException, HarvesterInvalidRecordException, HarvesterSourceException {
        RecordEntryDTO expectedRecord = new RecordEntryBuilder().defaults("expected", HarvestOperation.DBC_LIBRARY).trackingId().trail("191919,870970").build();

        when(rawRepoRecordServiceConnector.getRecordData(any(RecordIdDTO.class)))
                .thenReturn(expectedRecord);

        HarvestOperation harvestOperation = newHarvestOperation();
        RecordEntryDTO fetched = harvestOperation.fetchRecord(expectedRecord.getRecordId());

        assertThat(fetched, notNullValue());
        assertThat(fetched.getRecordId(), is(expectedRecord.getRecordId()));
        assertThat(fetched.getContent(), is(expectedRecord.getContent()));
    }

    @Test
    public void fetchRecordCollection_returnRecordCollection() throws RecordServiceConnectorException, HarvesterInvalidRecordException, HarvesterSourceException {
        RecordEntryDTO expectedRecord = new RecordEntryBuilder()
                .defaults("expected", HarvestOperation.DBC_LIBRARY)
                .trackingId()
                .trail("191919,870970")
                .build();
        List<RecordEntryDTO> expectedRecordCollection = List.of(expectedRecord);

        when(rawRepoRecordServiceConnector.getRecordDataCollectionDataIO(
                any(RecordIdDTO.class), any(RecordServiceConnector.Params.class)))
                .thenReturn(expectedRecordCollection);

        HarvestOperation harvestOperation = newHarvestOperation();
        Map<String, RecordEntryDTO> fetched = harvestOperation.fetchRecordCollection(expectedRecord.getRecordId());

        assertThat(fetched, notNullValue());
        assertThat(fetched.size(), is(1));
        assertThat(fetched.containsKey(expectedRecord.getRecordId().getBibliographicRecordId()), is(true));
        assertThat(fetched.get(expectedRecord.getRecordId().getBibliographicRecordId()).getRecordId(), is(expectedRecord.getRecordId()));
        assertThat(fetched.get(expectedRecord.getRecordId().getBibliographicRecordId()).getContent(), is(expectedRecord.getContent()));
    }

    @Test
    void executeNextTask_jobsAreCreated_removesTheTask() throws HarvesterException {
        HarvestTask task = harvestTask("a", "b");

        int processed = taskOperation(task).executeNextTask();

        assertThat("processed", processed, is(2));
        verify(harvesterJobBuilder, times(2)).addRecord(any(AddiRecord.class));
        verify(harvesterJobBuilder).build();
        verify(entityManager).remove(task);
    }

    @Test
    void executeNextTask_jobFails_keepsTheTask() throws HarvesterException {
        when(harvesterJobBuilder.build()).thenThrow(new HarvesterException("DIED"));
        HarvestTask task = harvestTask("a", "b");
        HarvestOperation harvestOperation = taskOperation(task);
        clearInvocations(metricRegistry);

        assertThrows(HarvesterException.class, harvestOperation::executeNextTask);

        verify(entityManager, never()).remove(any());
        verify(metricRegistry).counter(HarvestOperation.exceptionCounterMetadata,
                new Tag("config", HarvesterTestUtil.getRRHarvesterConfig().getContent().getId()));
    }

    @Test
    void executeNextTask_noTask_returnsZero() throws HarvesterException {
        int processed = taskOperation(null, HarvesterTestUtil.getRRHarvesterConfig()).executeNextTask();

        assertThat("processed", processed, is(0));
        verify(entityManager, never()).remove(any());
    }

    @Test
    void executeNextTask_taskWithoutUsableRecords_removesTheTask() throws HarvesterException {
        HarvestTask task = new HarvestTask();
        task.setRecords(List.of(new AddiMetaData().withBibliographicRecordId("noSubmitter")));

        int processed = taskOperation(task).executeNextTask();

        assertThat("processed", processed, is(0));
        verify(harvesterJobBuilderFactory, never()).newHarvesterJobBuilder(any(JobSpecification.class), any(Fence.class));
        verify(entityManager).remove(task);
    }

    @Test
    void executeNextTask_taskBasedOnJob_setsPreviousJobIdInAncestry() throws HarvesterException {
        HarvestTask task = harvestTask("a");
        task.setBasedOnJob(42);

        taskOperation(task).executeNextTask();

        assertThat("previous job id", capturedJobSpecification().getAncestry().getPreviousJobId(), is(42));
    }

    @Test
    void executeNextTask_taskNotBasedOnJob_leavesPreviousJobIdUnset() throws HarvesterException {
        HarvestTask task = harvestTask("a");

        taskOperation(task).executeNextTask();

        assertThat("previous job id", capturedJobSpecification().getAncestry().getPreviousJobId(), is(nullValue()));
    }

    @Test
    void executeNextTask_dbcCommunityRecord_countsTheDbcLibraryTask() throws HarvesterException {
        HarvestTask task = new HarvestTask();
        task.setRecords(List.of(new AddiMetaData().withBibliographicRecordId("a").withSubmitterNumber(870970)));

        int processed = taskOperation(task).executeNextTask();

        assertThat("processed", processed, is(2));
    }

    @Test
    void executeNextTask_moreRecordsThanBatchSize_processesAllRecords() throws HarvesterException {
        HarvestTask task = harvestTask("a", "b");
        RRV3HarvesterConfig config = HarvesterTestUtil.getRRHarvesterConfig(
                HarvesterTestUtil.getRRHarvestConfigContent().withBatchSize(1));

        int processed = taskOperation(task, config).executeNextTask();

        assertThat("processed", processed, is(2));
        verify(harvesterJobBuilder, times(2)).addRecord(any(AddiRecord.class));
        verify(entityManager).remove(task);
    }

    private static HarvestTask harvestTask(String... bibliographicRecordIds) {
        HarvestTask task = new HarvestTask();
        task.setRecords(Stream.of(bibliographicRecordIds)
                .map(id -> new AddiMetaData().withBibliographicRecordId(id).withSubmitterNumber(710100))
                .toList());
        return task;
    }

    private JobSpecification capturedJobSpecification() {
        ArgumentCaptor<JobSpecification> captor = ArgumentCaptor.forClass(JobSpecification.class);
        verify(harvesterJobBuilderFactory).newHarvesterJobBuilder(captor.capture(), any(Fence.class));
        return captor.getValue();
    }

    private HarvestOperation taskOperation(HarvestTask task) {
        return taskOperation(task, HarvesterTestUtil.getRRHarvesterConfig());
    }

    private HarvestOperation taskOperation(HarvestTask task, RRV3HarvesterConfig config) {
        try {
            return new HarvestOperation("test:0", config, harvesterJobBuilderFactory,
                    new TaskRepo(entityManager) {
                        @Override
                        public Optional<HarvestTask> findNextHarvestTask(long configId) {
                            return Optional.ofNullable(task);
                        }
                    }, VIP_CORE_CONNECTION, rawRepoConnector, rawRepoRecordServiceConnector, metricRegistry, Fence.NONE);
        } catch (QueueException | SQLException | ConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    public static RawRepo3Connector rawRepo3Connector(RecordIdDTO... ids) {
        return new RawRepo3Connector((DataSource) null, "test:0") {
            @Override
            public BatchFetcher<RecordIdDTO> initFetcher(DataSource dataSource, String consumerId) {
                return (limit, batchConsumer) -> {
                    batchConsumer.accept(List.of(ids));
                    return ids.length;
                };
            }
        };
    }

    public HarvestOperation newHarvestOperation(RawRepo3Connector rawRepoConnector, RRV3HarvesterConfig config) {
        try {
            return new HarvestOperation("test:0", config, harvesterJobBuilderFactory,
                    newTaskRepo(), VIP_CORE_CONNECTION,
                    rawRepoConnector, rawRepoRecordServiceConnector, metricRegistry, Fence.NONE);
        } catch (QueueException | SQLException | ConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    public HarvestOperation newHarvestOperation(RawRepo3Connector rawRepoConnector) {
        return newHarvestOperation(rawRepoConnector, HarvesterTestUtil.getRRHarvesterConfig());
    }

    public HarvestOperation newHarvestOperation() {
        return newHarvestOperation(rawRepoConnector);
    }

    public TaskRepo newTaskRepo() {
        return new TaskRepo(entityManager) {
            @Override
            public Optional<HarvestTask> findNextHarvestTask(long configId) {
                return Optional.of(mock(HarvestTask.class));
            }
        };
    }

    private void assertHasDiagnostic(AddiRecord addiRecord) {
        assertThat("Addi record", addiRecord, is(notNullValue()));
        AddiMetaData addiMetaData = getAddiMetaData(addiRecord);
        assertThat("Addi record metadata", addiMetaData, is(notNullValue()));
        assertThat("Addi record metadata has diagnostic", addiMetaData.diagnostic(), is(notNullValue()));
    }

    private JobSpecification getJobSpecification() {
        return new JobSpecification()
                .withPackaging("addi-xml")
                .withCharset("utf8")
                .withFormat("katalog")
                .withDestination("destination")
                .withSubmitterId(AGENCY_ID)
                .withType(JobSpecification.Type.TRANSIENT);
    }

    private AddiMetaData getAddiMetaData(AddiRecord addiRecord) {
        try {
            return jsonbContext.unmarshall(new String(addiRecord.getMetaData(), StandardCharsets.UTF_8), AddiMetaData.class);
        } catch (JSONBException e) {
            throw new IllegalStateException(e);
        }
    }

    public static QueueItem getQueueItem(RecordIdDTO recordId, Date queued) {
        return new MockedQueueItem(recordId.getBibliographicRecordId(), recordId.getAgencyId(), "QUEUE_ID",
                new Timestamp(queued.getTime()));
    }

    public static QueueItem getQueueItem(RecordIdDTO recordId) {
        return getQueueItem(recordId, new Date());
    }
}
