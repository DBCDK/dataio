package dk.dbc.dataio.harvester.rr.v3.queue;

import dk.dbc.dataio.harvester.types.HarvesterException;

/**
 * Checks that the records being harvested are still locked, before a data file is uploaded and
 * before a job is created.
 * <p>
 * A batch holds row locks on its records until their jobs are created, so the next fetch of a
 * record follows the creation of its previous job, and a newer version of a record always gets a
 * higher job id than an older one. The database can end the batch's session while the harvester
 * keeps running, for example on a failover, a terminated backend or a server timeout. The
 * transaction is then rolled back and the locks are released at once, but the batch finds out
 * only at its next statement, and fetching records and creating jobs make none. Meanwhile another
 * batch can lock the same records, fetch newer versions and create their jobs. A job the first
 * batch creates after that carries the older versions with a higher job id, and the sink ends up
 * with the older versions. The check makes a statement in the batch's transaction, so it fails
 * once the session is gone, and the batch stops before it creates another job.
 * </p>
 * <p>
 * The check holds only at the moment it runs. A session that ends between a passed check and the
 * job id that job-store assigns, about 100 ms per job, can still let one job through out of
 * order. Closing that gap would need job-store to reject jobs per record by a lock token.
 * </p>
 */
@FunctionalInterface
public interface Fence {
    /**
     * Passes every check, for harvests that hold no locks.
     */
    Fence NONE = () -> {
    };

    /**
     * Throws when the locks may have been lost.
     *
     * @throws HarvesterException when the locks may have been lost
     */
    void check() throws HarvesterException;
}
