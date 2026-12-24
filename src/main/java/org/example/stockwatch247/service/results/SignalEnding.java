package org.example.stockwatch247.service.results;

/** How a followed trade ended. */
public enum SignalEnding {
    /** The profit target was reached; for a trade sold in halves, at least its first target. */
    TARGET,
    /** The stop was hit, or the Elliott count was broken. A candle that touched both stop and target counts here. */
    STOPPED,
    /** Neither was reached within the time limit, or the next Elliott wave ended first. */
    TIME
}
