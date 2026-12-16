package dk.dbc.dataio.harvester.rr.v3;

import dk.dbc.dataio.bfs.api.BinaryFileStore;
import dk.dbc.dataio.commons.types.FileStoreUrn;
import dk.dbc.dataio.commons.types.JobSpecification;
import dk.dbc.dataio.commons.utils.jobstore.JobStoreServiceConnector;
import dk.dbc.dataio.filestore.service.connector.FileStoreServiceConnector;
import dk.dbc.dataio.harvester.rr.v3.queue.Fence;
import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.dataio.harvester.utils.harvesterjobbuilder.AbstractHarvesterJobBuilder;

import java.util.Objects;

/**
 * Class used to build dataIO job from harvested records
 */
public class HarvesterJobBuilder extends AbstractHarvesterJobBuilder {
    private final Fence fence;

    /**
     * Class constructor
     *
     * @param binaryFileStore           binaryFileStore implementation for tmp file writing
     * @param fileStoreServiceConnector file-store service connector for datafile uploads
     * @param jobStoreServiceConnector  job-store service connector for job creation
     * @param jobSpecificationTemplate  job specification template
     * @param fence                     checked after the data file is uploaded, before the job is created
     * @throws NullPointerException if given null-valued argument
     * @throws HarvesterException   on failure to create harvester data file
     *                              backed by temporary binary file
     */
    public HarvesterJobBuilder(BinaryFileStore binaryFileStore, FileStoreServiceConnector fileStoreServiceConnector,
                               JobStoreServiceConnector jobStoreServiceConnector, JobSpecification jobSpecificationTemplate,
                               Fence fence)
            throws NullPointerException, HarvesterException {
        super(binaryFileStore, fileStoreServiceConnector, jobStoreServiceConnector, jobSpecificationTemplate);
        this.fence = Objects.requireNonNull(fence, "fence");
    }

    /**
     * Returns the job specification for the given file id. The fence is checked first, since the
     * job is created right after this returns.
     */
    @Override
    protected JobSpecification createJobSpecification(String fileId) throws HarvesterException {
        fence.check();
        final FileStoreUrn fileStoreUrn = FileStoreUrn.create(fileId);
        return new JobSpecification()
                .withPackaging(jobSpecificationTemplate.getPackaging())
                .withFormat(jobSpecificationTemplate.getFormat())
                .withCharset(jobSpecificationTemplate.getCharset())
                .withDestination(jobSpecificationTemplate.getDestination())
                .withSubmitterId(jobSpecificationTemplate.getSubmitterId())
                .withMailForNotificationAboutVerification(JobSpecification.EMPTY_MAIL_FOR_NOTIFICATION_ABOUT_VERIFICATION)
                .withMailForNotificationAboutProcessing(JobSpecification.EMPTY_MAIL_FOR_NOTIFICATION_ABOUT_PROCESSING)
                .withResultmailInitials(JobSpecification.EMPTY_RESULT_MAIL_INITIALS)
                .withDataFile(fileStoreUrn.toString())
                .withType(jobSpecificationTemplate.getType())
                .withAncestry(jobSpecificationTemplate.getAncestry());
    }
}
