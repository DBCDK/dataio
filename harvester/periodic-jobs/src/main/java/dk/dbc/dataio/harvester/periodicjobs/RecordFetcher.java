package dk.dbc.dataio.harvester.periodicjobs;

import dk.dbc.commons.addi.AddiRecord;
import dk.dbc.commons.jsonb.JSONBContext;
import dk.dbc.commons.jsonb.JSONBException;
import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.dataio.commons.types.Diagnostic;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.types.HarvesterInvalidRecordException;
import dk.dbc.dataio.harvester.types.HarvesterRecord;
import dk.dbc.dataio.harvester.types.HarvesterSourceException;
import dk.dbc.dataio.harvester.types.MarcXchangeCollection;
import dk.dbc.dataio.harvester.types.PeriodicJobsHarvesterConfig;
import dk.dbc.libcore.DBC;
import dk.dbc.log.DBCTrackedLogContext;
import dk.dbc.rawrepo.dto.RecordDTO;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import dk.dbc.rawrepo.record.RecordServiceConnector;
import dk.dbc.rawrepo.record.RecordServiceConnectorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

public class RecordFetcher implements Callable<AddiRecord> {
    private static final Logger LOGGER = LoggerFactory.getLogger(RecordFetcher.class);
    private static final JSONBContext JSONB_CONTEXT = new JSONBContext();

    final RecordIdDTO recordId;
    final RecordServiceConnector recordServiceConnector;
    final PeriodicJobsHarvesterConfig config;

    public RecordFetcher(RecordIdDTO recordId, RecordServiceConnector recordServiceConnector,
                         PeriodicJobsHarvesterConfig config) {
        this.recordId = DBC.governs(recordId.getAgencyId())
                ? new RecordIdDTO(recordId.getBibliographicRecordId(), DBC.agency.toInt())
                : recordId;
        this.recordServiceConnector = recordServiceConnector;
        this.config = config;
    }

    @Override
    public AddiRecord call() throws HarvesterException {
        final AddiMetaData addiMetaData = new AddiMetaData()
                .withBibliographicRecordId(recordId.getBibliographicRecordId());
        try {
            return createAddiRecord(addiMetaData, getAddiContent(addiMetaData).asBytes());
        } catch (HarvesterInvalidRecordException | HarvesterSourceException e) {
            final String errorMsg = String.format("Harvesting RawRepo %s failed: %s", recordId, e.getMessage());
            LOGGER.error(errorMsg);

            return createAddiRecord(
                    addiMetaData.withDiagnostic(new Diagnostic(Diagnostic.Level.FATAL, errorMsg)), null);
        } finally {
            DBCTrackedLogContext.remove();
        }
    }

    HarvesterRecord getAddiContent(AddiMetaData addiMetaData)
            throws HarvesterException {
        final Map<String, RecordDTO> records;
        try {
            records = fetchRecordCollection(recordId);
        } catch (HarvesterSourceException e) {
            throw new HarvesterSourceException("Unable to fetch record collection for " +
                    recordId + ": " + e.getMessage(), e);
        }
        if (records.isEmpty()) {
            throw new HarvesterInvalidRecordException("Empty record collection returned for " +
                    recordId);
        }
        if (!records.containsKey(recordId.getBibliographicRecordId())) {
            throw new HarvesterInvalidRecordException(String.format(
                    "Record %s was not found in returned collection", recordId));
        }

        final RecordDTO recordData = records.get(recordId.getBibliographicRecordId());

        DBCTrackedLogContext.setTrackingId(recordData.getTrackingId());

        LOGGER.info("Fetched record collection for {}", recordId);

        addiMetaData
                .withTrackingId(recordData.getTrackingId())
                .withCreationDate(getRecordCreationDate(recordData))
                .withSubmitterNumber(resolveAgencyId(recordData))
                .withEnrichmentTrail(recordData.getEnrichmentTrail())
                .withFormat(config.getContent().getFormat());

        return createMarcXchangeCollection(records);
    }

    int resolveAgencyId(RecordDTO recordData) throws HarvesterInvalidRecordException {
        final String enrichmentTrail = recordData.getEnrichmentTrail();
        if (enrichmentTrail == null || enrichmentTrail.trim().isEmpty()) {
            return recordId.getAgencyId();
        }
        final Optional<String> agencyIdAsString = Arrays.stream(enrichmentTrail.split(","))
                .filter(agencyId -> agencyId.startsWith("870") || agencyId.startsWith("19000"))
                .findFirst();
        try {
            return agencyIdAsString.map(Integer::parseInt)
                    .orElseGet(() -> recordData.getRecordId().getAgencyId());
        } catch (NumberFormatException e) {
            throw new HarvesterInvalidRecordException(String.format(
                    "Record with ID %s has invalid 870* or 19000* agency ID in its enrichment trail '%s'",
                    recordData.getRecordId(), enrichmentTrail));
        }
    }

    Map<String, RecordDTO> fetchRecordCollection(RecordIdDTO recordId)
            throws HarvesterSourceException {
        try {
            final HashMap<String, RecordDTO> recordDataCollection =
                    recordServiceConnector.getRecordDataCollection(recordId, getRecordServiceParams(recordId));

            if (recordDataCollection == null) {
                return Collections.emptyMap();
            }
            return recordDataCollection;
        } catch (RecordServiceConnectorException e) {
            throw new HarvesterSourceException("Unable to fetch record collection for " +
                    recordId.getAgencyId() + ":" + recordId.getBibliographicRecordId() + " " +
                    e.getMessage(), e);
        }
    }

    /**
     * Builds the record-service parameters for fetching the record collection of the given record.
     * <p>
     * The base is this harvester's default of an expanded collection without authority records, deleted
     * records included, and {@code useParentAgency} {@code true} for the DBC agency and {@code false} for
     * any other. {@link PeriodicJobsHarvesterConfig.Content#derivedRecordServiceParams()} is applied on top
     * of that, and each non-null value in the config's {@code recordServiceParams} field then replaces that
     * one parameter.
     *
     * @param recordId ID of the record to fetch
     * @return parameters for {@link RecordServiceConnector#getRecordDataCollection}
     */
    RecordServiceConnector.Params getRecordServiceParams(RecordIdDTO recordId) {
        final PeriodicJobsHarvesterConfig.Content content = config.getContent();
        final RecordServiceConnector.Params params = new RecordServiceConnector.Params()
                .withUseParentAgency(isDbcAgency(recordId))
                .withExcludeAutRecords(true)
                .withAllowDeleted(true)
                .withExpand(true);
        applyRecordServiceParams(params, content.derivedRecordServiceParams());
        applyRecordServiceParams(params, content.getRecordServiceParams());
        return params;
    }

    private static void applyRecordServiceParams(RecordServiceConnector.Params params,
                                                 PeriodicJobsHarvesterConfig.RecordServiceParams values) {
        if (values == null) {
            return;
        }
        if (values.expand() != null) {
            params.withExpand(values.expand());
        }
        if (values.excludeAutRecords() != null) {
            params.withExcludeAutRecords(values.excludeAutRecords());
        }
        if (values.allowDeleted() != null) {
            params.withAllowDeleted(values.allowDeleted());
        }
        if (values.useParentAgency() != null) {
            params.withUseParentAgency(values.useParentAgency());
        }
    }

    private static boolean isDbcAgency(RecordIdDTO recordId) {
        return recordId.getAgencyId() == DBC.agency.toInt();
    }

    Map<String, RecordDTO> fetchRecordCollectionDataIO(RecordIdDTO recordId,
                                                       boolean expand,
                                                       boolean handleControlRecords,
                                                       boolean useParentAgency)
            throws HarvesterSourceException {
        try {
            final RecordServiceConnector.Params params = new RecordServiceConnector.Params()
                    .withExpand(expand)
                    .withHandleControlRecords(handleControlRecords)
                    .withUseParentAgency(useParentAgency);
            final HashMap<String, RecordDTO> recordDataCollection =
                    recordServiceConnector.getRecordDataCollectionDataIO(recordId, params);

            if (recordDataCollection == null) {
                return Collections.emptyMap();
            }
            return recordDataCollection;
        } catch (RecordServiceConnectorException e) {
            throw new HarvesterSourceException("Unable to fetch record collection for " +
                    recordId.getAgencyId() + ":" + recordId.getBibliographicRecordId() + " " +
                    e.getMessage(), e);
        }
    }

    Date getRecordCreationDate(RecordDTO recordData) throws HarvesterInvalidRecordException {
        if (recordData.getCreated() == null) {
            throw new HarvesterInvalidRecordException("Record creation date is null");
        }
        return Date.from(Instant.parse(recordData.getCreated()));
    }

    MarcXchangeCollection createMarcXchangeCollection(Map<String, RecordDTO> records)
            throws HarvesterException {
        final MarcXchangeCollection marcXchangeCollection = new MarcXchangeCollection();
        for (RecordDTO recordData : records.values()) {
            LOGGER.debug("Adding {} member to {} marcxchange collection", recordData.getRecordId(), recordId);
            marcXchangeCollection.addMember(getRecordContent(recordData));
        }
        return marcXchangeCollection;
    }

    byte[] getRecordContent(RecordDTO record) {
        if (record == null) {
            return null;
        }
        return record.getContent();
    }

    AddiRecord createAddiRecord(AddiMetaData metaData, byte[] content) throws HarvesterException {
        try {
            return new AddiRecord(JSONB_CONTEXT.marshall(metaData).getBytes(StandardCharsets.UTF_8), content);
        } catch (JSONBException e) {
            throw new HarvesterException(e);
        }
    }
}
