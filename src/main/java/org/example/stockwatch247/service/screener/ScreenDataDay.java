package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.CandleCompletionService;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The one trading day a screen run reads (docs/market-screener-plan.md §1.7). Daily candles from both providers
 * start at 00:00 UTC of the exchange date, so a candle's day is its UTC date.
 */
public final class ScreenDataDay {
    private ScreenDataDay() {
    }

    public static LocalDate dayOf(long candleTimestamp) {
        return Instant.ofEpochSecond(candleTimestamp).atZone(ZoneOffset.UTC).toLocalDate();
    }

    /** Where the first candle after {@code dataDay} begins: a screen reads only candles before it. */
    public static long cutoff(LocalDate dataDay) {
        return CandleCompletionService.asOfCutoff(TimeInterval.DAILY, dataDay);
    }

    /**
     * The day a watchlist screen reads. {@code newestDays} holds each US member's newest completed day (members
     * outside the US and members without candles are left out by the caller).
     * <ul>
     *     <li>A rule with pattern conditions reads the newest day any member has: pattern snapshots exist only for a
     *     stock's newest candles, so an older day could never be read from the store.</li>
     *     <li>A value-only rule reads the latest READY index day when there is one, otherwise the newest day at least
     *     half of the members have reached, so one early member does not leave most of the list behind.</li>
     * </ul>
     * Empty when no member has candles.
     */
    public static Optional<LocalDate> forWatchlist(Collection<LocalDate> newestDays, boolean patternRule,
                                                   Optional<LocalDate> readyIndexDay) {
        List<LocalDate> days = newestDays.stream().filter(Objects::nonNull).sorted(java.util.Comparator.reverseOrder()).toList();
        if (days.isEmpty()) return Optional.empty();
        if (patternRule) return Optional.of(days.getFirst());
        if (readyIndexDay != null && readyIndexDay.isPresent()) return readyIndexDay;
        int half = (days.size() + 1) / 2;
        return Optional.of(days.get(half - 1));
    }

    /**
     * Whether a member's data is the screen's day: its newest completed candle before the screen's cut is on
     * {@code dataDay}. Unlike {@code CandleFreshness.isStale}, no missed session is tolerated.
     */
    public static boolean fresh(Long newestBeforeCut, LocalDate dataDay) {
        return newestBeforeCut != null && dayOf(newestBeforeCut).equals(dataDay);
    }

    /** Whether a member already has a completed candle after the screen's day. */
    public static boolean newer(Long newestCompleted, LocalDate dataDay) {
        return newestCompleted != null && dayOf(newestCompleted).isAfter(dataDay);
    }
}
