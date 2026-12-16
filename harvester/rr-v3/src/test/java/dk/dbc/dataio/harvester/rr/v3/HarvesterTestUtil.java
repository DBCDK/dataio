package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.rawrepo.dto.RecordIdDTO;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public class HarvesterTestUtil {
    private HarvesterTestUtil() {
    }

    /**
     * Takes the records the operation's rawrepo connector hands out and processes them as one
     * batch.
     *
     * @param harvestOperation operation whose connector supplies the records
     * @return records whose jobs were all created
     */
    public static List<RecordIdDTO> harvest(HarvestOperation harvestOperation) {
        List<RecordIdDTO> recordIds = new ArrayList<>();
        try {
            harvestOperation.rawRepoConnector.dequeue(Integer.MAX_VALUE, recordIds::addAll);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return harvestOperation.executeBatch(recordIds);
    }

    public static List<RRV3HarvesterConfig> getRRHarvesterConfigs(RRV3HarvesterConfig.Content... entries) {
        List<RRV3HarvesterConfig> configs = new ArrayList<>(entries.length);
        long id = 1;
        for (RRV3HarvesterConfig.Content content : entries) {
            configs.add(new RRV3HarvesterConfig(id++, 1, content));
        }
        return configs;
    }

    public static RRV3HarvesterConfig getRRHarvesterConfig(RRV3HarvesterConfig.Content content) {
        return new RRV3HarvesterConfig(1, 1, content);
    }

    public static RRV3HarvesterConfig getRRHarvesterConfig() {
        return getRRHarvesterConfig(getRRHarvestConfigContent());
    }

    public static RRV3HarvesterConfig.Content getRRHarvestConfigContent() {
        return new RRV3HarvesterConfig.Content()
                .withId("id")
                .withResource("resource")
                .withConsumerId("consumerId")
                .withFormat("format")
                .withDestination("destination")
                .withIncludeRelations(false)
                .withSubmitterFilter(HarvesterConfigurationBean.DEFAULT_SUBMITTER_FILTER);
    }
}
