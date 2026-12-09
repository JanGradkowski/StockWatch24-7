package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.CandleRepository;
import org.springframework.stereotype.Service;

/**
 * Pattern inputs as of a candle replay day (docs/charting-multichart-replay-sharing-plan.md §4.1): the stored candles
 * before the cutoff, never fetched from a provider. Its own cache of 4 snapshots, so replay never evicts the live
 * chart's 8 ({@link HistoricalPatternInputs}). A snapshot is keyed by the fingerprint of exactly those candles, as the
 * replay results are.
 */
@Service
public class AsOfPatternInputs {
    private final CandleRepository candles;
    private final HistoricalPatternInputs inputs;
    private final BoundedTtlCache<Key, HistoricalPatternInputs.Snapshot> snapshots = new BoundedTtlCache<>(4, 600);
    private final Object[] locks = java.util.stream.IntStream.range(0, 8).mapToObj(index -> new Object()).toArray();

    public AsOfPatternInputs(CandleRepository candles, HistoricalPatternInputs inputs) {
        this.candles = candles;
        this.inputs = inputs;
    }

    public HistoricalPatternInputs.Snapshot load(String symbol, String interval, TimeInterval timeframe, long cutoff,
                                                 String fingerprint) {
        Key key = new Key(symbol, interval, cutoff, fingerprint);
        synchronized (locks[Math.floorMod(key.hashCode(), locks.length)]) {
            long now = java.time.Instant.now().getEpochSecond();
            HistoricalPatternInputs.Snapshot saved = snapshots.get(key, now);
            if (saved != null) return saved;
            HistoricalPatternInputs.Snapshot snapshot = inputs.snapshotOf(candles
                    .findBySymbolAndTimeIntervalAndTimestampLessThanEqualOrderByTimestampAsc(symbol, interval, cutoff - 1),
                    timeframe);
            snapshots.put(key, snapshot, now);
            return snapshot;
        }
    }

    private record Key(String symbol, String interval, long cutoff, String fingerprint) { }
}
