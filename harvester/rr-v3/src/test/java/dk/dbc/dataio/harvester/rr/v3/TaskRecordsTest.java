package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.commons.types.AddiMetaData;
import dk.dbc.rawrepo.dto.RecordIdDTO;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.sameInstance;

class TaskRecordsTest {
    @Test
    void toRecordHarvestTasks_keepsTheOrderOfTheRecords() {
        AddiMetaData first = addiMetaData("id1", 710100);
        AddiMetaData second = addiMetaData("id2", 123456);

        List<RawRepoRecordHarvestTask> recordTasks = TaskRecords.toRecordHarvestTasks(List.of(first, second));

        assertThat(recordTasks, contains(
                recordTask("id1", 710100, first),
                recordTask("id2", 123456, second)));
    }

    @Test
    void toRecordHarvestTasks_skipsRecordsWithoutAnId() {
        AddiMetaData usable = addiMetaData("id", 710100);

        List<RawRepoRecordHarvestTask> recordTasks = TaskRecords.toRecordHarvestTasks(Arrays.asList(
                null,
                new AddiMetaData().withBibliographicRecordId("missingAgencyId"),
                new AddiMetaData().withSubmitterNumber(710100),
                usable));

        assertThat(recordTasks, contains(recordTask("id", 710100, usable)));
    }

    @Test
    void toRecordHarvestTasks_870970_addsDbcLibraryTaskAfterIt() {
        assertDbcLibraryTaskAfter(870970);
    }

    @Test
    void toRecordHarvestTasks_190004_addsDbcLibraryTaskAfterIt() {
        assertDbcLibraryTaskAfter(190004);
    }

    private static void assertDbcLibraryTaskAfter(int agencyId) {
        AddiMetaData dbc = addiMetaData("id", agencyId);
        AddiMetaData next = addiMetaData("next", 710100);

        List<RawRepoRecordHarvestTask> recordTasks = TaskRecords.toRecordHarvestTasks(List.of(dbc, next));

        assertThat(recordTasks, contains(
                recordTask("id", agencyId, dbc),
                recordTask("id", HarvestOperation.DBC_LIBRARY, dbc),
                recordTask("next", 710100, next)));
    }

    @Test
    void toRecordHarvestTasks_dbcLibraryTaskSharesTheMetaDataInstance() {
        AddiMetaData dbc = addiMetaData("id", 870970);

        List<RawRepoRecordHarvestTask> recordTasks = TaskRecords.toRecordHarvestTasks(List.of(dbc));

        assertThat(recordTasks.get(1).getAddiMetaData(), sameInstance(dbc));
    }

    @Test
    void toRecordHarvestTasks_otherAgency_addsNoDbcLibraryTask() {
        AddiMetaData record = addiMetaData("id", 710100);

        List<RawRepoRecordHarvestTask> recordTasks = TaskRecords.toRecordHarvestTasks(List.of(record));

        assertThat(recordTasks, contains(recordTask("id", 710100, record)));
    }

    @Test
    void toRecordHarvestTasks_emptyList_returnsEmptyList() {
        assertThat(TaskRecords.toRecordHarvestTasks(List.of()), empty());
    }

    @Test
    void toRecordHarvestTasks_null_returnsEmptyList() {
        assertThat(TaskRecords.toRecordHarvestTasks(null), empty());
    }

    private static AddiMetaData addiMetaData(String bibliographicRecordId, int submitterNumber) {
        return new AddiMetaData()
                .withBibliographicRecordId(bibliographicRecordId)
                .withSubmitterNumber(submitterNumber);
    }

    private static RawRepoRecordHarvestTask recordTask(String bibliographicRecordId, int agencyId, AddiMetaData addiMetaData) {
        return new RawRepoRecordHarvestTask()
                .withRecordId(new RecordIdDTO(bibliographicRecordId, agencyId))
                .withAddiMetaData(addiMetaData);
    }
}
