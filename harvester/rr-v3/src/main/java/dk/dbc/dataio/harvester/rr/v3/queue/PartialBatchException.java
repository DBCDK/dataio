package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.HarvesterException;
import dk.dbc.rawrepo.dto.RecordIdDTO;

import java.util.List;

/**
 * Tells that a batch stopped creating jobs after a failure, and which of its records had all their
 * jobs created before it stopped.
 */
public class PartialBatchException extends HarvesterException {
    private final transient List<RecordIdDTO> completed;

    public PartialBatchException(HarvesterException cause, List<RecordIdDTO> completed) {
        super(cause.getMessage(), cause);
        this.completed = List.copyOf(completed);
    }

    /**
     * Returns the records whose jobs were all created before the failure.
     *
     * @return records whose jobs were all created
     */
    public List<RecordIdDTO> completed() {
        return completed;
    }
}
