package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.rawrepo.dto.RecordIdDTO;

import java.util.List;

/**
 * Tells that a batch stopped creating jobs after a failure, which of its records had all their
 * jobs created before it stopped, and how many jobs were created.
 */
public class PartialBatchException extends HarvesterException {
    private final transient List<RecordIdDTO> completed;
    private final int jobsCreated;

    public PartialBatchException(HarvesterException cause, List<RecordIdDTO> completed, int jobsCreated) {
        super(cause.getMessage(), cause);
        this.completed = List.copyOf(completed);
        this.jobsCreated = jobsCreated;
    }

    /**
     * Returns the records whose jobs were all created before the failure.
     *
     * @return records whose jobs were all created
     */
    public List<RecordIdDTO> completed() {
        return completed;
    }

    /**
     * Returns the number of jobs created before the failure.
     *
     * @return number of jobs created
     */
    public int jobsCreated() {
        return jobsCreated;
    }
}
