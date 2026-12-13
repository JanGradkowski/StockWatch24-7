package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.service.chartindicator.TaMath;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Finds divergences between price and an oscillator (RSI): two lows where price and RSI disagree, or two highs.
 * The rules are those of docs/custom-alert-rsi-divergence-plan.md, "Precise rules"; this is a pure function of the
 * candles and the oscillator, with no Spring or database.
 *
 * <p>Each hit counts on one candle: the candle that confirmed it, or with confirmation off the candle that made the
 * second low. A hit reads only candles up to that one, so the hits of the first {@code n} candles never change when
 * later candles arrive.</p>
 *
 * <p>Bearish divergences are found with the bullish rules on mirrored data: highs become lows ({@code -high}), and
 * RSI {@code r} becomes {@code 100 - r}, so a lower RSI high becomes a higher RSI low and "overbought at 70 or
 * above" becomes "at or below 30".</p>
 */
public final class CustomAlertDivergences {
    /** Kinds of divergence: price lower low (regular), about the same low (exaggerated), higher low (hidden). */
    public static final List<String> KINDS = List.of("REGULAR", "HIDDEN", "EXAGGERATED");
    public static final Set<String> CONFIRMATIONS = Set.of("TURN", "BREAKOUT", "NONE");
    /** Two lows are "the same" within this many ATRs of each other. */
    static final double SAME_LEVEL_ATR = 0.25;
    static final int ATR_PERIOD = 14;
    /** The oscillator must differ by at least this much between the two lows (RSI points). */
    static final double MIN_OSCILLATOR_DIFFERENCE = 2.0;
    /** The oscillator's low near a price low: its lowest reading this many candles either side of it. */
    static final int OSCILLATOR_REACH = 2;

    private CustomAlertDivergences() { }

    /**
     * What to look for. {@code lowerZone} is the oversold level the first low's RSI must be at or below, and
     * {@code upperZone} the overbought level for highs; both null when the filter is off. They apply to regular and
     * exaggerated divergences only.
     */
    public record Settings(boolean bullish, boolean bearish, Set<String> kinds, int minCandles, int maxCandles, int swing,
                           Double lowerZone, Double upperZone, String confirm, int confirmWithin) {
        public Settings {
            kinds = Set.copyOf(kinds);
        }

        boolean confirmed() { return !"NONE".equals(confirm); }
    }

    /** A low (or high) of a divergence: its candle, its price, and the oscillator's reading there. */
    public record Point(int index, double price, double oscillator) { }

    /**
     * One divergence. {@code at} is the candle it counts on; {@code confirmedAt} is that candle when a confirmation was
     * asked for (null otherwise), and {@code level} the price the confirmation closed beyond.
     */
    public record Hit(int at, boolean bullish, String kind, Point first, Point second, String confirm, Integer confirmedAt,
                      Double level) { }

    /** Every divergence over the candles, oldest first; at most one per direction and candle. */
    public static List<Hit> find(double[] high, double[] low, double[] close, double[] oscillator, Settings settings) {
        int size = close.length;
        if (high.length != size || low.length != size || oscillator.length != size) {
            throw new IllegalArgumentException("Every series needs one value per candle.");
        }
        double[] atr = TaMath.atr(high, low, close, ATR_PERIOD);
        List<Hit> hits = new ArrayList<>();
        if (settings.bullish()) hits.addAll(side(new Side(high, low, close, oscillator, atr, true), settings, settings.lowerZone()));
        if (settings.bearish()) {
            double[] mirroredHigh = new double[size];
            double[] mirroredLow = new double[size];
            double[] mirroredClose = new double[size];
            double[] mirroredOscillator = new double[size];
            for (int at = 0; at < size; at++) {
                mirroredHigh[at] = -low[at];
                mirroredLow[at] = -high[at];
                mirroredClose[at] = -close[at];
                mirroredOscillator[at] = 100 - oscillator[at];
            }
            Double zone = settings.upperZone() == null ? null : 100 - settings.upperZone();
            hits.addAll(side(new Side(mirroredHigh, mirroredLow, mirroredClose, mirroredOscillator, atr, false), settings, zone));
        }
        hits.sort(Comparator.comparingInt(Hit::at));
        return List.copyOf(hits);
    }

    /** One direction's data, mirrored for bearish so the rules below only ever look at lows. */
    private record Side(double[] high, double[] low, double[] close, double[] oscillator, double[] atr, boolean bullish) {
        /** The value as the user sees it: a mirrored price or reading turned back. */
        double price(double value) { return bullish ? value : -value; }

        double reading(double value) { return bullish ? value : 100 - value; }
    }

    private static List<Hit> side(Side side, Settings settings, Double zone) {
        int size = side.close().length;
        boolean[] leftLow = new boolean[size];
        boolean[] swingLow = new boolean[size];
        for (int at = 0; at < size; at++) {
            leftLow[at] = lowestOnTheLeft(side.low(), at, settings.swing());
            swingLow[at] = leftLow[at] && notUndercutOnTheRight(side.low(), at, settings.swing());
        }
        List<Hit> hits = new ArrayList<>();
        for (int at = 0; at < size; at++) {
            Hit hit = settings.confirmed() ? confirmedAt(side, settings, zone, leftLow, swingLow, at)
                    : unconfirmedAt(side, settings, zone, leftLow, swingLow, at);
            if (hit != null) hits.add(hit);
        }
        return hits;
    }

    /** Without confirmation the candle itself is the second low. */
    private static Hit unconfirmedAt(Side side, Settings settings, Double zone, boolean[] leftLow, boolean[] swingLow, int at) {
        if (!leftLow[at]) return null;
        Pair pair = pair(side, settings, zone, swingLow, at, at);
        return pair == null ? null : hit(side, pair, settings, at, null);
    }

    /**
     * With confirmation the second low is an earlier candle, nearest first: still unbroken, and this candle is the
     * first to close beyond its turn level (the second low's candle high) or its breakout level (the highest high
     * between the two lows).
     */
    private static Hit confirmedAt(Side side, Settings settings, Double zone, boolean[] leftLow, boolean[] swingLow, int at) {
        double[] low = side.low();
        double[] close = side.close();
        if (!Double.isFinite(close[at])) return null;
        // Kept while the second low moves back: over the candles after it, the lowest low (and whether one is unknown),
        // and the highest close before this candle.
        double lowestAfter = low[at];
        boolean unknownAfter = !Double.isFinite(low[at]);
        double highestCloseBefore = Double.NEGATIVE_INFINITY;
        for (int second = at - 1; second >= Math.max(0, at - settings.confirmWithin()); second--) {
            if (second + 1 < at) {
                double next = low[second + 1];
                if (Double.isFinite(next)) lowestAfter = Math.min(lowestAfter, next);
                else unknownAfter = true;
                if (Double.isFinite(close[second + 1])) highestCloseBefore = Math.max(highestCloseBefore, close[second + 1]);
            }
            // A low broken by a later candle is no longer the second low.
            if (!leftLow[second] || unknownAfter || !(lowestAfter >= low[second])) continue;
            if ("TURN".equals(settings.confirm())) {
                double level = side.high()[second];
                if (!(close[at] > level) || highestCloseBefore > level) continue;
                Pair pair = pair(side, settings, zone, swingLow, second, at);
                if (pair != null) return hit(side, pair, settings, at, level);
            } else {
                Pair pair = breakoutPair(side, settings, zone, swingLow, second, at, highestCloseBefore);
                if (pair != null) return hit(side, pair, settings, at, pair.level());
            }
        }
        return null;
    }

    private record Pair(int first, int second, String kind, double firstReading, double secondReading, double level) { }

    /** The nearest first low that makes a divergence with {@code second}, as known on candle {@code at}. */
    private static Pair pair(Side side, Settings settings, Double zone, boolean[] swingLow, int second, int at) {
        for (int first = second - settings.minCandles(); first >= Math.max(0, second - settings.maxCandles()); first--) {
            Pair pair = divergence(side, settings, zone, swingLow, first, second, at, Double.NaN);
            if (pair != null) return pair;
        }
        return null;
    }

    /**
     * As {@link #pair}, where the confirmation is the first close above the highest high between the two lows: this
     * candle closes above it, and no close since the second low ({@code highestCloseBefore} is the highest) did.
     */
    private static Pair breakoutPair(Side side, Settings settings, Double zone, boolean[] swingLow, int second, int at,
                                     double highestCloseBefore) {
        int nearest = second - settings.minCandles();
        if (nearest < 0) return null;
        double[] high = side.high();
        double close = side.close()[at];
        // The highest high between the first low and the second; unknown (NaN) once any high is.
        double level = Double.NEGATIVE_INFINITY;
        for (int between = nearest + 1; between < second; between++) level = Math.max(level, high[between]);
        for (int first = nearest; first >= Math.max(0, second - settings.maxCandles()); first--) {
            if (first < nearest) level = Math.max(level, high[first + 1]);
            // The level only rises as the first low moves back: once this close is not above it, no earlier low works.
            if (!(close > level)) return null;
            if (!swingLow[first] || first + settings.swing() > at || highestCloseBefore > level) continue;
            Pair pair = divergence(side, settings, zone, swingLow, first, second, at, level);
            if (pair != null) return pair;
        }
        return null;
    }

    private static Pair divergence(Side side, Settings settings, Double zone, boolean[] swingLow, int first, int second, int at,
                                   double level) {
        // The first low must be a full swing low whose right side is known by now.
        if (!swingLow[first] || first + settings.swing() > at) return null;
        double atr = side.atr()[second];
        double firstLow = side.low()[first];
        double secondLow = side.low()[second];
        if (!Double.isFinite(atr) || !Double.isFinite(firstLow) || !Double.isFinite(secondLow)) return null;
        double tolerance = SAME_LEVEL_ATR * atr;
        double difference = secondLow - firstLow;
        String kind = difference < -tolerance ? "REGULAR" : difference > tolerance ? "HIDDEN" : "EXAGGERATED";
        if (!settings.kinds().contains(kind)) return null;
        double firstReading = reading(side.oscillator(), first, at);
        double secondReading = reading(side.oscillator(), second, at);
        if (!Double.isFinite(firstReading) || !Double.isFinite(secondReading)) return null;
        boolean hidden = "HIDDEN".equals(kind);
        double change = secondReading - firstReading;
        if (hidden ? change > -MIN_OSCILLATOR_DIFFERENCE : change < MIN_OSCILLATOR_DIFFERENCE) return null;
        if (!hidden && zone != null && firstReading > zone) return null;
        if (!cleanLines(side, first, second, firstReading, secondReading)) return null;
        return new Pair(first, second, kind, firstReading, secondReading, level);
    }

    /**
     * Between the two lows, apart from the candles next to each, no low goes below the line joining the two price lows
     * and no reading below the line joining the two readings: what drawing the two lines by hand would show.
     */
    private static boolean cleanLines(Side side, int first, int second, double firstReading, double secondReading) {
        double priceSlope = (side.low()[second] - side.low()[first]) / (second - first);
        double readingSlope = (secondReading - firstReading) / (second - first);
        for (int between = first + OSCILLATOR_REACH + 1; between < second - OSCILLATOR_REACH; between++) {
            double steps = between - first;
            double low = side.low()[between];
            double reading = side.oscillator()[between];
            if (Double.isFinite(low) && low < side.low()[first] + priceSlope * steps) return false;
            if (Double.isFinite(reading) && reading < firstReading + readingSlope * steps) return false;
        }
        return true;
    }

    /** The oscillator's lowest reading within {@link #OSCILLATOR_REACH} candles of {@code index}, as known on {@code at}. */
    static double reading(double[] oscillator, int index, int at) {
        double lowest = Double.NaN;
        for (int near = Math.max(0, index - OSCILLATOR_REACH); near <= Math.min(at, index + OSCILLATOR_REACH); near++) {
            double value = oscillator[near];
            if (Double.isFinite(value) && !(value >= lowest)) lowest = value;
        }
        return lowest;
    }

    /** Lower than each of the {@code swing} candles before it (and every value known). */
    private static boolean lowestOnTheLeft(double[] low, int at, int swing) {
        if (at - swing < 0 || !Double.isFinite(low[at])) return false;
        for (int before = at - swing; before < at; before++) {
            if (!Double.isFinite(low[before]) || low[before] <= low[at]) return false;
        }
        return true;
    }

    /** Not undercut by any of the {@code swing} candles after it (an equal low leaves the earlier one the swing low). */
    private static boolean notUndercutOnTheRight(double[] low, int at, int swing) {
        if (at + swing >= low.length) return false;
        for (int after = at + 1; after <= at + swing; after++) {
            if (!Double.isFinite(low[after]) || low[after] < low[at]) return false;
        }
        return true;
    }

    private static Hit hit(Side side, Pair pair, Settings settings, int at, Double level) {
        Point first = new Point(pair.first(), side.price(side.low()[pair.first()]), side.reading(pair.firstReading()));
        Point second = new Point(pair.second(), side.price(side.low()[pair.second()]), side.reading(pair.secondReading()));
        boolean confirmed = settings.confirmed();
        return new Hit(at, side.bullish(), pair.kind(), first, second, settings.confirm(), confirmed ? at : null,
                confirmed && level != null ? side.price(level) : null);
    }
}
