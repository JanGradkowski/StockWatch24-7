package org.example.stockwatch247.service;

import org.example.stockwatch247.config.ChartFeatures;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.function.Supplier;

/**
 * Pattern range requests as of a candle replay day (docs/charting-multichart-replay-sharing-plan.md §4.1, §8 rows
 * 11–15): the checks every overlay shares, then {@link ReplayJobs}. The replay flag is checked before any other input,
 * so a request with {@code asOf} learns nothing while replay is off.
 */
@Service
public class ReplayPatternRanges {
    private final ChartFeatures features;
    private final ReplayDates dates;
    private final AsOfPatternInputs inputs;
    private final HistoricalSignalCacheService cache;
    private final ReplayJobs jobs;

    public ReplayPatternRanges(ChartFeatures features, ReplayDates dates, AsOfPatternInputs inputs,
                               HistoricalSignalCacheService cache, ReplayJobs jobs) {
        this.features = features;
        this.dates = dates;
        this.inputs = inputs;
        this.cache = cache;
        this.jobs = jobs;
    }

    /** One aligned chunk as of a replay day: its cutoff, the fingerprint of the candles before it, and those candles. */
    public record Range(String symbol, String interval, long cutoff, String fingerprint,
                        Supplier<HistoricalPatternInputs.Snapshot> inputs) { }

    public Range range(String symbol, String interval, String asOf, long from, long to) {
        requireEnabled();
        String validSymbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String validInterval = SecurityInputValidator.requireChartInterval(interval);
        HistoricalPatternInputs.validateChunk(validInterval, from, to);
        TimeInterval timeframe = timeframe(validInterval);
        long cutoff = CandleCompletionService.asOfCutoff(validInterval,
                dates.requireReplayable(SecurityInputValidator.requireAsOfDate(asOf), validSymbol, validInterval));
        String fingerprint = cache.candleFingerprint(validSymbol, validInterval, Long.MIN_VALUE, cutoff);
        return new Range(validSymbol, validInterval, cutoff, fingerprint,
                () -> inputs.load(validSymbol, validInterval, timeframe, cutoff, fingerprint));
    }

    public <T> ResponseEntity<Object> answer(HistoricalSignalCacheService.Family family, Range range, String version,
                                             Object settings, Class<T> type, Principal principal, Supplier<T> calculation) {
        return jobs.answer(new HistoricalSignalCacheService.ReplayJob(family, range.symbol(), range.interval(),
                range.cutoff(), "RANGE:" + version, settings, range.fingerprint()), type, principal, calculation);
    }

    /**
     * The Elliott hierarchy as of a replay day: the monthly, weekly and daily candles complete by the end of it. Its
     * boundary is the daily cutoff, as {@code asOfExclusive} already works.
     */
    public long hierarchyCutoff(String symbol, String asOf) {
        requireEnabled();
        String validSymbol = SecurityInputValidator.requireMarketSymbol(symbol);
        return CandleCompletionService.asOfCutoff("1d",
                dates.requireReplayable(SecurityInputValidator.requireAsOfDate(asOf), validSymbol, "1d"));
    }

    public <T> ResponseEntity<Object> answerHierarchy(String symbol, long cutoff, Object settings, Class<T> type,
                                                      Principal principal, Supplier<T> calculation) {
        String validSymbol = SecurityInputValidator.requireMarketSymbol(symbol);
        return jobs.answer(new HistoricalSignalCacheService.ReplayJob(HistoricalSignalCacheService.Family.ELLIOTT_HIERARCHY,
                validSymbol, "1d", cutoff, ElliottWaveDetectionService.DETECTION_RULE_VERSION, settings,
                cache.hierarchyFingerprint(validSymbol, cutoff)), type, principal, calculation);
    }

    public void requireEnabled() {
        if (!features.replay()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static TimeInterval timeframe(String interval) {
        return switch (interval) {
            case "1d" -> TimeInterval.DAILY;
            case "1wk" -> TimeInterval.WEEKLY;
            case "1mo" -> TimeInterval.MONTHLY;
            default -> throw new IllegalArgumentException("Daily, weekly or monthly candles only.");
        };
    }
}
