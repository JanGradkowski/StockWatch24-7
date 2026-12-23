package org.example.stockwatch247.service.results;

/**
 * Whether a signal counts in the results, or the one reason it does not. The page shows the size of every group, so
 * nothing is left out silently.
 */
public enum SignalResultGroup {
    COUNTED,
    /** Finished before its time limit passed. Quick endings arrive first and look better, so they wait for the slow ones. */
    EARLY,
    /** Still followed, or waiting for its confirmation or entry. */
    OPEN,
    /** The pattern was rejected before its entry, or the next candle opened beyond the stop or target. */
    NOT_ENTERED,
    /** An Elliott trade replaced while it ran because the count was redrawn: neither stop, target nor time ended it. */
    REVISED,
    /** The same pattern with the same entry as a signal received earlier, from a parallel count or a second follow. */
    DUPLICATE,
    /** No valid stop and target existed, or the signal is from before trade plans. */
    NO_PLAN,
    /** Its plan used rules whose results cannot be added to today's. */
    OLDER_RULES,
    /** A price is missing, or the entry is not between stop and target. */
    UNUSABLE,
    /** Deleted from the archive. */
    DELETED
}
