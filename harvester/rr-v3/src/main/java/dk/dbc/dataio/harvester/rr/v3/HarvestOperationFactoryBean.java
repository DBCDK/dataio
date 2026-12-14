package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.bfs.ejb.BinaryFileStoreBean;
import dk.dbc.dataio.commons.utils.jobstore.ejb.JobStoreServiceConnectorBean;
import dk.dbc.dataio.filestore.service.connector.ejb.FileStoreServiceConnectorBean;
import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.task.TaskRepo;
import dk.dbc.dataio.harvester.types.RRV3HarvesterConfig;
import dk.dbc.ocnrepo.OcnRepo;
import dk.dbc.rawrepo.queue.ConfigurationException;
import dk.dbc.rawrepo.queue.QueueException;
import dk.dbc.vipcore.libraryrules.VipCoreLibraryRulesConnector;
import jakarta.ejb.EJB;
import jakarta.ejb.Stateless;
import jakarta.inject.Inject;
import org.eclipse.microprofile.metrics.MetricRegistry;
import org.eclipse.microprofile.metrics.annotation.RegistryType;

import java.sql.SQLException;

@Stateless
public class HarvestOperationFactoryBean {
    @EJB
    public BinaryFileStoreBean binaryFileStoreBean;

    @EJB
    public FileStoreServiceConnectorBean fileStoreServiceConnectorBean;

    @EJB
    public JobStoreServiceConnectorBean jobStoreServiceConnectorBean;

    @EJB
    public OcnRepo ocnRepo;

    @EJB
    public TaskRepo taskRepo;

    @Inject
    private VipCoreLibraryRulesConnector vipCoreLibraryRulesConnector;

    @Inject
    @RegistryType(type = MetricRegistry.Type.APPLICATION)
    MetricRegistry metricRegistry;

    /**
     * Creates the harvest operation for the harvester type of the given config.
     *
     * @param config harvester config
     * @param fence  checked by the operation before every data file upload and job creation
     * @return harvest operation for the config
     */
    public HarvestOperation createFor(RRV3HarvesterConfig config, Fence fence) {
        String consumerId = config.getContent().getConsumerId();
        final HarvesterJobBuilderFactory harvesterJobBuilderFactory = new HarvesterJobBuilderFactory(binaryFileStoreBean,
                fileStoreServiceConnectorBean.getConnector(), jobStoreServiceConnectorBean.getConnector());
        try {
            return switch (config.getContent().getHarvesterType()) {
                case IMS -> new ImsHarvestOperation(consumerId, config, harvesterJobBuilderFactory, taskRepo, vipCoreLibraryRulesConnector, metricRegistry, fence);
                case WORLDCAT -> new WorldCatHarvestOperation(consumerId, config, harvesterJobBuilderFactory, taskRepo, vipCoreLibraryRulesConnector, ocnRepo, metricRegistry, fence);
                default -> new HarvestOperation(consumerId, config, harvesterJobBuilderFactory, taskRepo, vipCoreLibraryRulesConnector, metricRegistry, fence);
            };
        } catch (ConfigurationException | QueueException | SQLException e) {
            throw new IllegalStateException("ConfigurationException thrown", e);
        }
    }
}
