package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.HarvesterException;

/**
 * Tells that the transaction of a batch is gone, so the locks on its records may be released.
 */
public class LocksLostException extends HarvesterException {
    public LocksLostException(String message, Exception cause) {
        super(message, cause);
    }
}
