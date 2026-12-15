package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.rawrepo.dto.RecordIdDTO;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the records of a harvest task in the task repository into record harvest tasks.
 */
final class TaskRecords {
    private TaskRecords() {
    }

    /**
     * Creates one record harvest task per record, in the order of the records.
     * <p>
     * A record without a submitter number or bibliographic record id is skipped. A record of a
     * {@link HarvestOperation#DBC_COMMUNITY} agency is followed by a task for the same
     * bibliographic record id with agency {@link HarvestOperation#DBC_LIBRARY}, because
     * {@code HarvestOperation} lets through only one of the two, depending on whether the record
     * is deleted. Both tasks share the {@link AddiMetaData} instance of the record.
     * </p>
     *
     * @param records records of a harvest task, may be null
     * @return record harvest tasks, empty when there are no usable records
     */
    static List<RawRepoRecordHarvestTask> toRecordHarvestTasks(List<AddiMetaData> records) {
        List<RawRepoRecordHarvestTask> recordTasks = new ArrayList<>();
        if (records == null) {
            return recordTasks;
        }
        for (AddiMetaData addiMetaData : records) {
            if (addiMetaData == null
                    || addiMetaData.submitterNumber() == null
                    || addiMetaData.bibliographicRecordId() == null) {
                continue;
            }
            recordTasks.add(new RawRepoRecordHarvestTask()
                    .withRecordId(new RecordIdDTO(addiMetaData.bibliographicRecordId(), addiMetaData.submitterNumber()))
                    .withAddiMetaData(addiMetaData));
            if (HarvestOperation.DBC_COMMUNITY.contains(addiMetaData.submitterNumber())) {
                recordTasks.add(new RawRepoRecordHarvestTask()
                        .withRecordId(new RecordIdDTO(addiMetaData.bibliographicRecordId(), HarvestOperation.DBC_LIBRARY))
                        .withAddiMetaData(addiMetaData));
            }
        }
        return recordTasks;
    }
}
