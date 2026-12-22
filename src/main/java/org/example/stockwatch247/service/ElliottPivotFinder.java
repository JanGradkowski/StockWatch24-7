package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds the swing highs and lows at each sensitivity.
 */
abstract class ElliottPivotFinder extends ElliottWaveRules {
    final ThreadLocal<Map<PivotScanKey, List<Pivot>>> pivotScans = new ThreadLocal<>();
    final ThreadLocal<Map<PivotOrigin, PivotTrajectory>> pivotTrajectories = new ThreadLocal<>();

    ElliottPivotFinder(int presentSignalLookbackCandles, ScoringModel scoringModel, DetectionRules detectionRules) {
        super(presentSignalLookbackCandles, scoringModel, detectionRules);
    }

    record PivotScanKey(List<EnrichedCandle> candles, double sensitivity) {}

    static final class PivotOrigin {
        final Object root; final int offset; final double sensitivity;
        PivotOrigin(ValidatedCandleWindow window, double sensitivity) {
            root = window.rootIdentity(); offset = window.rootOffset(); this.sensitivity = sensitivity;
        }
        @Override public int hashCode() { return 31 * (31 * System.identityHashCode(root) + offset) + Double.hashCode(sensitivity); }
        @Override public boolean equals(Object other) {
            return other instanceof PivotOrigin key && root == key.root && offset == key.offset && sensitivity == key.sensitivity;
        }
    }

    List<DevelopmentPivotSet> findDevelopmentPivotSets(List<EnrichedCandle> candles) {
        List<DevelopmentPivotSet> sets = new ArrayList<>();
        List<Double> sensitivities = new ArrayList<>(detectionRules.pivotSensitivities());
        double configuredMaximum = sensitivities.stream().mapToDouble(Double::doubleValue).max().orElse(3.0);
        sensitivities.add(configuredMaximum * 1.75);
        sensitivities.add(configuredMaximum * 2.50);
        // Bearish impulses need one additional parent-degree pass because the
        // percentage reversal floor shrinks after Wave I. Without it, valid
        // lower-degree Wave I pivots can survive every configured scale and
        // prevent 0/I from becoming a seed pair.
        sensitivities.add(configuredMaximum * 3.25);
        for (int scaleRank = 0; scaleRank < sensitivities.size(); scaleRank++) {
            double sensitivity = sensitivities.get(scaleRank);
            List<Pivot> pivots = findPivots(candles, sensitivity);
            if (pivots.size() < 3) continue;
            sets.add(new DevelopmentPivotSet(scaleRank, sensitivity, pivots));
        }
        return List.copyOf(sets);
    }

    List<List<Pivot>> findPivotSets(List<EnrichedCandle> candles) {
        Map<String, List<Pivot>> uniqueSets = new LinkedHashMap<>();
        for (double sensitivity : detectionRules.pivotSensitivities()) {
            JobLeaseGuard.checkActive();
            List<Pivot> pivots = findPivots(candles, sensitivity);
            if (pivots.size() < 5) {
                continue;
            }
            String key = pivots.stream()
                    .map(pivot -> pivot.type().name().charAt(0) + Integer.toString(pivot.index()))
                    .collect(java.util.stream.Collectors.joining("-"));
            uniqueSets.putIfAbsent(key, pivots);
        }
        return List.copyOf(uniqueSets.values());
    }

    List<Pivot> findPivots(List<EnrichedCandle> candles, double sensitivity) {
        var memo = pivotScans.get();
        if (memo == null) return computePivots(candles, sensitivity);
        var key = new PivotScanKey(candles, sensitivity);
        return memo.computeIfAbsent(key, ignored -> computePivots(candles, sensitivity));
    }

    private List<Pivot> computePivots(List<EnrichedCandle> candles, double sensitivity) {
        var trajectories = pivotTrajectories.get();
        if (trajectories != null && candles instanceof ValidatedCandleWindow window && candles.size() >= 3) {
            return trajectories.computeIfAbsent(new PivotOrigin(window, sensitivity),
                    ignored -> new PivotTrajectory(window.suffixFromStart(), sensitivity)).prefix(candles.size());
        }
        if (candles.size() < 3) {
            return List.of();
        }
        List<Pivot> pivots = new ArrayList<>();
        SwingDirection direction = SwingDirection.UNKNOWN;
        int highIndex = 0;
        int lowIndex = 0;
        double highPrice = candles.get(0).high();
        double lowPrice = candles.get(0).low();

        for (int index = 1; index < candles.size(); index++) {
            EnrichedCandle candle = candles.get(index);
            if (direction == SwingDirection.UNKNOWN) {
                if (candle.high() >= highPrice) {
                    highPrice = candle.high();
                    highIndex = index;
                }
                if (candle.low() <= lowPrice) {
                    lowPrice = candle.low();
                    lowIndex = index;
                }
                double threshold = Math.max(reversalAmount(candles, highIndex, sensitivity),
                        reversalAmount(candles, lowIndex, sensitivity));
                if (highPrice - lowPrice < threshold) {
                    continue;
                }
                if (lowIndex < highIndex || lowIndex == highIndex && closesInUpperHalf(candles.get(index))) {
                    appendPivot(pivots, new Pivot(lowIndex, PivotType.LOW, lowPrice));
                    direction = SwingDirection.UP;
                } else if (highIndex < lowIndex || highIndex == lowIndex) {
                    appendPivot(pivots, new Pivot(highIndex, PivotType.HIGH, highPrice));
                    direction = SwingDirection.DOWN;
                }
                continue;
            }

            if (direction == SwingDirection.UP) {
                boolean newHigh = candle.high() >= highPrice;
                if (newHigh) {
                    highPrice = candle.high();
                    highIndex = index;
                }
                boolean reversed = candle.low() <= highPrice - reversalAmount(candles, highIndex, sensitivity);
                boolean highBeforeLow = highIndex < index || closesInLowerHalf(candle);
                if (reversed && highBeforeLow) {
                    appendPivot(pivots, new Pivot(highIndex, PivotType.HIGH, highPrice));
                    direction = SwingDirection.DOWN;
                    lowIndex = index;
                    lowPrice = candle.low();
                }
            } else {
                boolean newLow = candle.low() <= lowPrice;
                if (newLow) {
                    lowPrice = candle.low();
                    lowIndex = index;
                }
                boolean reversed = candle.high() >= lowPrice + reversalAmount(candles, lowIndex, sensitivity);
                boolean lowBeforeHigh = lowIndex < index || closesInUpperHalf(candle);
                if (reversed && lowBeforeHigh) {
                    appendPivot(pivots, new Pivot(lowIndex, PivotType.LOW, lowPrice));
                    direction = SwingDirection.UP;
                    highIndex = index;
                    highPrice = candle.high();
                }
            }
        }
        return List.copyOf(pivots);
    }

    /** Persistent pivot tails preserve the exact result at every historical prefix,
     * including replacement of the last pivot. Extending a leg visits only new bars. */
    final class PivotTrajectory {
        final List<EnrichedCandle> candles;
        final double sensitivity;
        final List<PivotTail> prefixes = new ArrayList<>();
        SwingDirection direction = SwingDirection.UNKNOWN;
        int highIndex, lowIndex;
        double highPrice, lowPrice;
        PivotTail tail;
        PivotTrajectory(List<EnrichedCandle> candles, double sensitivity) {
            this.candles = candles; this.sensitivity = sensitivity;
            highPrice = candles.getFirst().high(); lowPrice = candles.getFirst().low();
            prefixes.add(null);
        }
        List<Pivot> prefix(int size) {
            for (int index = prefixes.size(); index < size; index++) {
                EnrichedCandle candle = candles.get(index);
                if (direction == SwingDirection.UNKNOWN) {
                    if (candle.high() >= highPrice) { highPrice = candle.high(); highIndex = index; }
                    if (candle.low() <= lowPrice) { lowPrice = candle.low(); lowIndex = index; }
                    double threshold = Math.max(reversalAmount(candles, highIndex, sensitivity), reversalAmount(candles, lowIndex, sensitivity));
                    if (highPrice - lowPrice >= threshold) {
                        if (lowIndex < highIndex || lowIndex == highIndex && closesInUpperHalf(candle)) {
                            append(new Pivot(lowIndex, PivotType.LOW, lowPrice)); direction = SwingDirection.UP;
                        } else { append(new Pivot(highIndex, PivotType.HIGH, highPrice)); direction = SwingDirection.DOWN; }
                    }
                } else if (direction == SwingDirection.UP) {
                    if (candle.high() >= highPrice) { highPrice = candle.high(); highIndex = index; }
                    if (candle.low() <= highPrice - reversalAmount(candles, highIndex, sensitivity)
                            && (highIndex < index || closesInLowerHalf(candle))) {
                        append(new Pivot(highIndex, PivotType.HIGH, highPrice)); direction = SwingDirection.DOWN;
                        lowIndex = index; lowPrice = candle.low();
                    }
                } else {
                    if (candle.low() <= lowPrice) { lowPrice = candle.low(); lowIndex = index; }
                    if (candle.high() >= lowPrice + reversalAmount(candles, lowIndex, sensitivity)
                            && (lowIndex < index || closesInUpperHalf(candle))) {
                        append(new Pivot(lowIndex, PivotType.LOW, lowPrice)); direction = SwingDirection.UP;
                        highIndex = index; highPrice = candle.high();
                    }
                }
                prefixes.add(tail);
            }
            var result = new ArrayList<Pivot>();
            for (PivotTail node = prefixes.get(size - 1); node != null; node = node.previous()) result.add(node.pivot());
            java.util.Collections.reverse(result);
            return List.copyOf(result);
        }
        void append(Pivot candidate) {
            if (tail == null) { tail = new PivotTail(candidate, null); return; }
            Pivot previous = tail.pivot();
            if (previous.index() == candidate.index() && previous.type() != candidate.type()) return;
            if (previous.type() != candidate.type()) tail = new PivotTail(candidate, tail);
            else if (candidate.type() == PivotType.HIGH ? candidate.price() > previous.price() : candidate.price() < previous.price())
                tail = new PivotTail(candidate, tail.previous());
        }
    }

    private record PivotTail(Pivot pivot, PivotTail previous) { }

    private void appendPivot(List<Pivot> pivots, Pivot candidate) {
        if (pivots.isEmpty()) {
            pivots.add(candidate);
            return;
        }
        Pivot previous = pivots.getLast();
        if (previous.index() == candidate.index() && previous.type() != candidate.type()) {
            return;
        }
        if (previous.type() != candidate.type()) {
            pivots.add(candidate);
            return;
        }
        boolean moreExtreme = candidate.type() == PivotType.HIGH
                ? candidate.price() > previous.price()
                : candidate.price() < previous.price();
        if (moreExtreme) {
            pivots.set(pivots.size() - 1, candidate);
        }
    }

    private boolean closesInUpperHalf(EnrichedCandle candle) {
        return candle.close() >= candle.low() + (candle.high() - candle.low()) * 0.5;
    }

    private boolean closesInLowerHalf(EnrichedCandle candle) {
        return candle.close() <= candle.low() + (candle.high() - candle.low()) * 0.5;
    }

    private double reversalAmount(List<EnrichedCandle> candles, int index, double sensitivity) {
        EnrichedCandle candle = candles.get(index);
        double volatility = isAvailable(candle.atr()) && candle.atr() > 0.0
                ? candle.atr()
                : averageTrueRange(candles, Math.max(0, index - 13), index);
        double percentageFloor = Math.abs(candle.close())
                * detectionRules.reversalFloorFraction() * sensitivity;
        return Math.max(volatility * sensitivity, percentageFloor);
    }

    List<Pivot> lastAlternating(List<Pivot> pivots, PivotType... types) {
        if (pivots.size() < types.length) {
            return List.of();
        }

        for (int start = pivots.size() - types.length; start >= 0; start--) {
            boolean matches = true;
            for (int offset = 0; offset < types.length; offset++) {
                if (pivots.get(start + offset).type() != types[offset]) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return List.copyOf(pivots.subList(start, start + types.length));
            }
        }
        return List.of();
    }

    private enum SwingDirection {
        UNKNOWN,
        UP,
        DOWN
    }

    record DevelopmentPivotSet(int scaleRank, double sensitivity, List<Pivot> pivots) {
        DevelopmentPivotSet {
            pivots = List.copyOf(pivots);
        }
    }
}
