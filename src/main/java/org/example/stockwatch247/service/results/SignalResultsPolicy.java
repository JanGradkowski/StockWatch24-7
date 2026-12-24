package org.example.stockwatch247.service.results;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Turns stored signals into {@link SignalResult}s: which are counted, how each ended and what it returned. Pure rules,
 * described in docs/signal-results-plan.md; {@link SignalResultsQuery} reads the rows.
 */
public final class SignalResultsPolicy {
    /**
     * The trade plan versions whose results may be added together: entry at the next candle's open, a stop filled at
     * the stop or a worse gap, the stop first when the order cannot be told. Older versions entered at the signal's own
     * close, which nobody could still trade, and look better for it. A policy's new version is not counted until it is
     * added here, and a test fails until someone has decided.
     */
    public static final Set<String> COMPARABLE_VERSIONS = Set.of("CANDLE_RR_V5", "ELLIOTT_FIB_RR_V4", "HARMONIC_TRADE_V3");

    /** What a harmonic trade's reason starts with once its first half was sold at the first target. */
    public static final String FIRST_TARGET_REASON = "First target reached";

    private SignalResultsPolicy() {
    }

    /**
     * A stored signal before it is judged.
     *
     * @param copy     a second copy of a signal another follow already had, which a migration removed
     * @param revision the Elliott plan's revision; 0 for the other families
     * @param status   the family's own status word: the lifecycle status of a candlestick, the stop status of a
     *                 harmonic formation, the plan status of an Elliott stage
     * @param start    the entry candle, or the signal candle without an entry
     * @param limit    the last candle of its time limit; null while the stock has no such candle yet
     * @param recorded the day the plan was stored, where that is known (Elliott)
     */
    record Stored(long id, boolean deleted, boolean copy, SignalFamily family, String pattern, int revision, boolean buy, long stockId,
                  String symbol, String company, String interval, String version, boolean qualified, String status, String reason,
                  Double entry, Double stop, Double target, Double exit, long start, Long end, Long limit, LocalDate recorded) {
    }

    /**
     * Every signal, judged, in the order received. Of the same pattern with the same entry the first one received is
     * kept, whatever becomes of either, so an outcome never decides which one counts.
     *
     * @param indexSymbol     the index itself is not compared with itself
     * @param firstIncomplete the first candle of an interval that is not complete yet
     */
    static List<SignalResult> judge(List<Stored> stored, MarketCandles market, String indexSymbol, ToLongFunction<String> firstIncomplete) {
        List<SignalResult> results = new ArrayList<>(stored.size());
        Set<Trade> seen = new HashSet<>();
        for (Stored signal : stored.stream().sorted(Comparator.comparingLong(Stored::id).thenComparingInt(Stored::revision)).toList()) {
            SignalResultGroup group = beforeState(signal);
            if (group == null) {
                Trade trade = new Trade(signal.stockId(), signal.interval(), signal.family(), signal.pattern(), signal.buy(), signal.start());
                group = seen.add(trade) ? state(signal, firstIncomplete) : SignalResultGroup.DUPLICATE;
            }
            boolean finished = ending(signal) != null && signal.end() != null;
            boolean measured = group == SignalResultGroup.COUNTED || group == SignalResultGroup.EARLY;
            // Also for deleted and redrawn trades, so the page can say how they did.
            boolean valued = measured || group == SignalResultGroup.REVISED && usable(signal)
                    || group == SignalResultGroup.DELETED && comparable(signal) && finished && usable(signal);
            results.add(new SignalResult(signal.id(), group, signal.family(), signal.pattern(), signal.buy(), signal.stockId(),
                    signal.symbol(), signal.company(), signal.interval(), signal.qualified(), signal.start(),
                    finished ? signal.end() : null, finished ? ending(signal) : null,
                    valued ? change(signal.buy(), signal.entry(), signal.exit()) : null,
                    measured && !signal.symbol().equals(indexSymbol)
                            ? market.change(signal.interval(), signal.buy(), signal.start(), signal.end()) : null,
                    finished && signal.recorded() != null
                            && signal.recorded().isAfter(SignalResult.lastDay(signal.interval(), signal.end()))));
        }
        return results;
    }

    private record Trade(long stockId, String interval, SignalFamily family, String pattern, boolean buy, long start) {
    }

    /** The group of a signal that never became a trade under today's rules; null when it did. */
    private static SignalResultGroup beforeState(Stored signal) {
        if (signal.deleted()) return signal.copy() ? SignalResultGroup.DUPLICATE : SignalResultGroup.DELETED;
        // A pattern waiting for its confirming candle gets its plan with the confirmation.
        if (signal.version() == null) return "POTENTIAL".equals(signal.status()) ? SignalResultGroup.OPEN : SignalResultGroup.NO_PLAN;
        if (!comparable(signal)) return SignalResultGroup.OLDER_RULES;
        return "REJECTED".equals(signal.status()) || "NOT_FILLED".equals(signal.status()) ? SignalResultGroup.NOT_ENTERED : null;
    }

    private static SignalResultGroup state(Stored signal, ToLongFunction<String> firstIncomplete) {
        if ("REVISED".equals(signal.status())) return SignalResultGroup.REVISED;
        if (ending(signal) == null) return SignalResultGroup.OPEN;
        if (!usable(signal)) return SignalResultGroup.UNUSABLE;
        boolean limitPassed = signal.limit() != null && signal.limit() < firstIncomplete.applyAsLong(signal.interval());
        return limitPassed ? SignalResultGroup.COUNTED : SignalResultGroup.EARLY;
    }

    private static boolean comparable(Stored signal) {
        return signal.version() != null && COMPARABLE_VERSIONS.contains(signal.version());
    }

    /** A trade: every price is there and the entry lies strictly between the stop and the target. */
    private static boolean usable(Stored signal) {
        if (signal.entry() == null || signal.stop() == null || signal.target() == null || signal.exit() == null || signal.end() == null) return false;
        if (!(signal.entry() > 0) || !Double.isFinite(signal.exit())) return false;
        int side = signal.buy() ? 1 : -1;
        return side * (signal.entry() - signal.stop()) > 0 && side * (signal.target() - signal.entry()) > 0;
    }

    static SignalEnding ending(Stored signal) {
        String status = signal.status() == null ? "" : signal.status();
        return switch (signal.family()) {
            case CANDLESTICK -> switch (status) {
                case "CONFIRMED" -> SignalEnding.TARGET;
                case "INVALIDATED" -> SignalEnding.STOPPED;
                case "EXPIRED" -> SignalEnding.TIME;
                default -> null;
            };
            case HARMONIC -> switch (status) {
                case "TARGET_REACHED" -> SignalEnding.TARGET;
                case "STOPPED" -> SignalEnding.STOPPED;
                // Half was sold at the first target and the rest closed at the time limit.
                case "TIME_STOPPED" -> signal.reason() != null && signal.reason().startsWith(FIRST_TARGET_REASON)
                        ? SignalEnding.TARGET : SignalEnding.TIME;
                default -> null;
            };
            case ELLIOTT -> switch (status) {
                case "TARGET_REACHED" -> SignalEnding.TARGET;
                case "STOPPED", "STRUCTURE_INVALIDATED" -> SignalEnding.STOPPED;
                case "TIME_STOPPED", "STAGE_COMPLETED" -> SignalEnding.TIME;
                default -> null;
            };
        };
    }

    /** The change in percent from the first price to the second, positive when it went the signal's way. */
    static double change(boolean buy, double from, double to) {
        return (buy ? 1 : -1) * (to - from) / from * 100;
    }
}
