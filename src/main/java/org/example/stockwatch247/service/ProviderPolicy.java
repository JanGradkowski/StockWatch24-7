package org.example.stockwatch247.service;

/**
 * Whether a calculation may ask a market-data provider for candles first. Candle replay and shared charts read
 * history that is already stored, so they use {@link #STORED_ONLY}: a replay step or a viewer must never spend the
 * shared provider allowance or wait for a provider.
 */
public enum ProviderPolicy {
    /** Refresh from a provider first when the stored candles may be stale, as the live chart does. */
    REFRESH,
    /** Use stored candles only. */
    STORED_ONLY
}
