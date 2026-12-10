package dk.dbc.dataio.jobstore.service.dependencytracking;

import dk.dbc.dataio.jobstore.distributed.DependencyTracking;

import java.util.Optional;

/**
 * Result of a completion callback's attempt to move a chunk's row on.
 * <p>
 * Carries the row as it stood when the callback locked it, so that a caller whose attempt changed
 * nothing can say why without reading the row again.
 *
 * @param outcome what the attempt changed, or empty if it changed nothing
 * @param locked  the row as locked before the attempt, or empty if the chunk had no row
 * @param <T>     type of change the attempt makes: the removed {@link DependencyTracking} row for
 *                a delivery acknowledgement, the {@code StatusChangeEvent} for a processing
 *                acknowledgement
 */
public record Acknowledgement<T>(Optional<T> outcome, Optional<DependencyTracking> locked) {
}
