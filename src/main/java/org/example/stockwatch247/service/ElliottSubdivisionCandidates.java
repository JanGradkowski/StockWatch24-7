package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Lists the pivot sequences inside one wave that could be its subdivision: impulses, diagonals, zigzags, flats, triangles and combinations.
 */
abstract class ElliottSubdivisionCandidates extends ElliottPivotFinder {
    final ThreadLocal<Map<List<Pivot>, PivotContainment>> coherenceRanges = new ThreadLocal<>();
    final ThreadLocal<Map<BoundaryKey, java.util.Optional<Pivot>>> boundaryPivots = new ThreadLocal<>();

    ElliottSubdivisionCandidates(int presentSignalLookbackCandles, ScoringModel scoringModel, DetectionRules detectionRules) {
        super(presentSignalLookbackCandles, scoringModel, detectionRules);
    }

    record BoundaryKey(List<EnrichedCandle> candles, double price, PivotType type, boolean earlier) { }

    PivotType[] alternatingInteriorTypes(PivotType startType, int count) {
        PivotType[] types = new PivotType[count];
        PivotType next = opposite(startType);
        for (int index = 0; index < count; index++) {
            types[index] = next;
            next = opposite(next);
        }
        return types;
    }

    void collectStrictMotiveSubdivisionCandidates(List<EnrichedCandle> candles,
                                                            List<Pivot> detected,
                                                            double startPrice,
                                                            double endPrice,
                                                            boolean diagonalAllowed,
                                                            List<SubdivisionCandidate> candidates) {
        boolean rising = endPrice > startPrice;
        PivotType startType = rising ? PivotType.LOW : PivotType.HIGH;
        PivotType[] interiorTypes = rising
                ? new PivotType[]{PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW}
                : new PivotType[]{PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH};
        Pivot start = closestBoundaryPivot(candles, startPrice, startType, true);
        Pivot end = closestBoundaryPivot(candles, endPrice, opposite(startType), false);
        if (start == null || end == null || start.index() >= end.index()) return;
        List<Pivot> interior = pivotsStrictlyBetween(detected, start, end);
        // Both legal motive forms keep every selected pivot beyond the origin.
        // Grouping also keeps all skipped pivots inside those legs. Therefore a
        // breach of the origin anywhere in the interior cannot be repaired by
        // enumerating a different four-pivot selection.
        double magnitude = Math.max(Math.abs(start.price()), Math.abs(end.price()));
        double extreme = rising ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        for (Pivot pivot : interior) {
            magnitude = Math.max(magnitude, Math.abs(pivot.price()));
            extreme = rising ? Math.min(extreme, pivot.price()) : Math.max(extreme, pivot.price());
        }
        if (rising ? extreme < start.price() - magnitude * 1e-9 : extreme > start.price() + magnitude * 1e-9) return;
        for (List<Pivot> selected : selectDegreePivots(
                interior, interiorTypes, start, end, Integer.MAX_VALUE, true, diagonalAllowed)) {
            List<Pivot> sequence = List.of(start, selected.get(0), selected.get(1),
                    selected.get(2), selected.get(3), end);
            if (!isScaleCoherentGrouping(interior, sequence)) continue;
            boolean standard = passesFractalMotiveHardRules(sequence, rising);
            boolean diagonal = !standard && diagonalAllowed && isDiagonalSubdivision(sequence, rising);
            if (!standard && !diagonal) continue;
            int groupedPivots = interior.size() - selected.size();
            int confidence = Math.max(60,
                    motiveSubdivisionConfidence(sequence, rising, diagonal)
                            - Math.min(18, groupedPivots * 2));
            List<String> evidence = new ArrayList<>(diagonal
                    ? List.of(
                        "Five chronological waves form a motive diagonal in a legal Wave I/V position.",
                        "Wave 2 does not retrace beyond the origin of Wave 1.",
                        "Wave 3 is not the shortest of Waves 1, 3, and 5.",
                        "Wave 4 overlaps Wave 1 price territory, as required for a diagonal count.")
                    : List.of(
                        "Five chronological child waves fit inside the parent boundary.",
                        "Wave 2 does not retrace beyond the origin of Wave 1.",
                        "Wave 3 is not the shortest of Waves 1, 3, and 5.",
                        "Wave 4 stays outside Wave 1 price territory."));
            if (groupedPivots > 0) {
                evidence.add(groupedPivots
                        + " smaller pivots were retained inside their enclosing wave segments instead of being mistaken for parent-degree waves.");
            } else {
                evidence.add("Every detected pivot at this sensitivity is consumed by the five-wave count.");
            }
            candidates.add(new SubdivisionCandidate(
                    diagonal ? SubdivisionKind.DIAGONAL : SubdivisionKind.MOTIVE,
                    confidence, sequence, List.copyOf(evidence)));
        }
    }

    /**
     * Selects the pivots belonging to the requested Elliott degree. Real waves commonly
     * contain visible lower-degree pivots, so requiring the raw detector to return exactly
     * four (or two) interior pivots confuses degree with grammar. Extra pivots may only be
     * grouped when they stay inside one of the selected enclosing legs; the Elliott hard
     * rules are still evaluated on the selected sequence by the caller.
     */
    private List<List<Pivot>> selectDegreePivots(
            List<Pivot> interior,
            PivotType[] expectedTypes,
            Pivot start,
            Pivot end,
            int maximumSelections) {
        return selectDegreePivots(interior, expectedTypes, start, end, maximumSelections, false, false);
    }

    private List<List<Pivot>> selectDegreePivots(List<Pivot> interior, PivotType[] expectedTypes,
            Pivot start, Pivot end, int maximumSelections, boolean motive, boolean diagonalAllowed) {
        if (interior.size() < expectedTypes.length) return List.of();
        List<List<Pivot>> selections = new ArrayList<>();
        var containment = new PivotContainment(interior);
        byte[][] reachable = interior.size() > 24
                ? new byte[expectedTypes.length][interior.size()] : null;
        selectDegreePivots(interior, expectedTypes, start, end, 0,
                new ArrayList<>(), selections, maximumSelections, containment, reachable, motive, diagonalAllowed);
        return List.copyOf(selections);
    }

    /** Check only suffixes reached by a valid prefix. Eagerly solving every suffix
     * made long child windows quadratic even when the origin could reach no pivot.
     * 0 = unknown, 1 = unreachable, 2 = reachable; eviction is unnecessary within a selection. */
    private boolean canReachSelectionEnd(List<Pivot> interior, PivotType[] types, Pivot end,
            PivotContainment containment, byte[][] reachable, int position, int index) {
        if (reachable[position][index] != 0) return reachable[position][index] == 2;
        Pivot from = containment.at(index);
        boolean found = false;
        if (position == types.length - 1) {
            found = end.index() - from.index() >= detectionRules.minimumLegSpanCandles()
                    && containment.contains(from, end);
        } else {
            for (int next : containment.followingAt(index)) {
                if ((++containment.cancellationSteps & 4095) == 0) containment.cancellation.run();
                Pivot to = containment.at(next);
                if (to.type() == types[position + 1]
                        && to.index() - from.index() >= detectionRules.minimumLegSpanCandles()
                        && canReachSelectionEnd(interior, types, end, containment, reachable, position + 1, next)) {
                    found = true;
                    break;
                }
            }
        }
        reachable[position][index] = (byte) (found ? 2 : 1);
        return found;
    }

    private void selectDegreePivots(
            List<Pivot> interior,
            PivotType[] expectedTypes,
            Pivot start,
            Pivot end,
            int fromIndex,
            List<Pivot> selected,
            List<List<Pivot>> selections,
            int maximumSelections, PivotContainment containment, byte[][] reachable,
            boolean motive, boolean diagonalAllowed) {
        if (selections.size() >= maximumSelections) return;
        int position = selected.size();
        if (position == expectedTypes.length) {
            if (end.index() - selected.getLast().index()
                    >= detectionRules.minimumLegSpanCandles()
                    && containment.contains(selected.getLast(), end)) {
                selections.add(List.copyOf(selected));
            }
            return;
        }
        int remaining = expectedTypes.length - position - 1;
        Pivot previous = selected.isEmpty() ? start : selected.getLast();
        // The last selected pivot is the interior one just before fromIndex (see the recursive call below).
        int[] following = selected.isEmpty() ? containment.following(start) : containment.followingAt(fromIndex - 1);
        for (int index : following) {
            if (index < fromIndex) continue;
            if (index >= interior.size() - remaining) break;
            if ((++containment.cancellationSteps & 4095) == 0) containment.cancellation.run();
            Pivot candidate = containment.at(index);
            if (candidate.type() != expectedTypes[position]
                    || candidate.index() - previous.index()
                    < detectionRules.minimumLegSpanCandles()) continue;
            if (motive && !motivePrefixCanComplete(start, end, selected, candidate, diagonalAllowed)) continue;
            if (reachable != null && !canReachSelectionEnd(
                    interior, expectedTypes, end, containment, reachable, position, index)) continue;
            selected.add(candidate);
            selectDegreePivots(interior, expectedTypes, start, end, index + 1,
                    selected, selections, maximumSelections, containment, reachable, motive, diagonalAllowed);
            selected.removeLast();
            if (selections.size() >= maximumSelections) return;
        }
    }

    private boolean motivePrefixCanComplete(Pivot start, Pivot end, List<Pivot> selected,
                                            Pivot candidate, boolean diagonalAllowed) {
        boolean rising = end.price() > start.price();
        int position = selected.size();
        Pivot one = position == 0 ? candidate : selected.getFirst();
        // Standard IV must lie beyond I and before V. A diagonal instead requires
        // II before both IV (which overlaps I) and V. If neither interval exists,
        // adding more pivots cannot repair this prefix.
        boolean standardPossible = rising ? end.price() > one.price() : end.price() < one.price();
        boolean diagonalPossible = diagonalAllowed;
        if (position > 0 && diagonalPossible) {
            Pivot two = position == 1 ? candidate : selected.get(1);
            diagonalPossible = rising
                    ? two.price() < one.price() && two.price() < end.price()
                    : two.price() > one.price() && two.price() > end.price();
        }
        if (!standardPossible && !diagonalPossible) return false;
        // Conditions shared by both final motive validators, evaluated as soon as fixed.
        if (position < 2) return rising ? candidate.price() > start.price() : candidate.price() < start.price();
        if (position == 2) return rising ? candidate.price() > selected.getFirst().price()
                : candidate.price() < selected.getFirst().price();
        var sequence = List.of(start, selected.get(0), selected.get(1), selected.get(2), candidate, end);
        return passesFractalMotiveHardRules(sequence, rising)
                || diagonalAllowed && isDiagonalSubdivision(sequence, rising);
    }

    /**
     * Range extrema replace repeatedly walking the same interior pivots during enumeration. The pivots are kept in
     * arrays and the follow-on pivots of an interior pivot are remembered by its position: the enumeration asks for
     * them millions of times, and hashing a pivot or searching through list views for each request cost about a
     * quarter of a whole Elliott count.
     */
    private static final class PivotContainment {
        private final Map<Pivot, int[]> following = new java.util.HashMap<>();
        private final int[][] followingAt;
        private int retainedEdges;

        int[] following(Pivot from) {
            int[] saved = following.get(from);
            if (saved != null) return saved;
            int[] result = computeFollowing(from);
            if (retainedEdges + result.length <= 1000000) {
                following.put(from, result);
                retainedEdges += result.length;
            }
            return result;
        }

        /** {@link #following(Pivot)} of the pivot at {@code position}. */
        int[] followingAt(int position) {
            int[] saved = followingAt[position];
            if (saved != null) return saved;
            int[] result = computeFollowing(pivots[position]);
            if (retainedEdges + result.length <= 1000000) {
                followingAt[position] = result;
                retainedEdges += result.length;
            }
            return result;
        }

        Pivot at(int position) {
            return pivots[position];
        }

        private int[] computeFollowing(Pivot from) {
            int first = lowerBound(from.index() + 1);
            int[] candidates = new int[pivots.length - first];
            int count = 0;
            double low = Double.POSITIVE_INFINITY;
            double high = Double.NEGATIVE_INFINITY;
            double maximumTolerance = Math.max(maximumAbsolutePrice, Math.abs(from.price())) * 1e-9;
            for (int index = first; index < pivots.length; index++) {
                if ((++cancellationSteps & 4095) == 0) cancellation.run();
                Pivot to = pivots[index];
                double tolerance = Math.max(Math.abs(from.price()), Math.abs(to.price())) * 1e-9;
                boolean contains = low >= Math.min(from.price(), to.price()) - tolerance
                        && high <= Math.max(from.price(), to.price()) + tolerance;
                if (low < from.price() - maximumTolerance && high > from.price() + maximumTolerance) break;
                low = Math.min(low, to.price());
                high = Math.max(high, to.price());
                if (contains) candidates[count++] = index;
            }
            return java.util.Arrays.copyOf(candidates, count);
        }
        private final Runnable cancellation = JobLeaseGuard.cancellationCheck();
        private int cancellationSteps;
        private final Pivot[] pivots;
        private final int[] candleIndexes;
        private double[][] lows, highs;
        private final double[] suffixLows, suffixHighs;
        private final double maximumAbsolutePrice;
        PivotContainment(List<Pivot> pivotList) {
            this.pivots = pivotList.toArray(Pivot[]::new);
            int size = pivots.length;
            followingAt = new int[size][];
            candleIndexes = new int[size];
            double maximum = 0;
            for (int i = 0; i < size; i++) {
                candleIndexes[i] = pivots[i].index();
                maximum = Math.max(maximum, Math.abs(pivots[i].price()));
            }
            maximumAbsolutePrice = maximum;
            suffixLows = new double[size + 1]; suffixHighs = new double[size + 1];
            suffixLows[size] = Double.POSITIVE_INFINITY; suffixHighs[size] = Double.NEGATIVE_INFINITY;
            for (int i = size - 1; i >= 0; i--) {
                suffixLows[i] = Math.min(pivots[i].price(), suffixLows[i+1]);
                suffixHighs[i] = Math.max(pivots[i].price(), suffixHighs[i+1]);
            }
        }
        private void prepareRanges() {
            if (lows != null) return;
            int size = pivots.length;
            int levels = size == 0 ? 1 : 32 - Integer.numberOfLeadingZeros(size);
            lows = new double[levels][size]; highs = new double[levels][size];
            for (int i = 0; i < size; i++) lows[0][i] = highs[0][i] = pivots[i].price();
            for (int k = 1; k < levels; k++) for (int i = 0; i + (1 << k) <= size; i++) {
                lows[k][i] = Math.min(lows[k-1][i], lows[k-1][i + (1 << (k-1))]);
                highs[k][i] = Math.max(highs[k-1][i], highs[k-1][i + (1 << (k-1))]);
            }
        }
        /** The first position whose pivot is at or after candle {@code index} (as {@link #pivotLowerBound}). */
        private int lowerBound(int index) {
            int low = 0, high = candleIndexes.length;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (candleIndexes[mid] < index) low = mid + 1; else high = mid;
            }
            return low;
        }
        /** Once intervening prices straddle the start, no later endpoint can
         * enclose them with that start. Use the largest possible tolerance so
         * even a later endpoint with a greater magnitude cannot repair the leg. */
        boolean blocksAllLaterEndpoints(Pivot from, Pivot to) {
            int first = lowerBound(from.index() + 1), end = lowerBound(to.index());
            if (first == end) return false;
            prepareRanges();
            int level = 31 - Integer.numberOfLeadingZeros(end - first);
            int last = end - (1 << level);
            double tolerance = Math.max(maximumAbsolutePrice, Math.abs(from.price())) * 1.0e-9;
            return Math.min(lows[level][first], lows[level][last]) < from.price() - tolerance
                    && Math.max(highs[level][first], highs[level][last]) > from.price() + tolerance;
        }
        boolean contains(Pivot from, Pivot to) {
            int first = lowerBound(from.index() + 1), end = lowerBound(to.index());
            if (first == end) return true;
            double tolerance = Math.max(Math.abs(from.price()), Math.abs(to.price())) * 1.0e-9;
            if (end == pivots.length) return suffixLows[first] >= Math.min(from.price(), to.price()) - tolerance
                    && suffixHighs[first] <= Math.max(from.price(), to.price()) + tolerance;
            prepareRanges();
            int level = 31 - Integer.numberOfLeadingZeros(end - first);
            int last = end - (1 << level);
            return Math.min(lows[level][first], lows[level][last]) >= Math.min(from.price(), to.price()) - tolerance
                    && Math.max(highs[level][first], highs[level][last]) <= Math.max(from.price(), to.price()) + tolerance;
        }
    }

    // A completed leg cannot be repaired by later pivots. Reject it during enumeration
    // rather than allocating every combination and rejecting the same leg afterwards.
    // This is exactly the containment rule in isScaleCoherentGrouping, without a cap.
    private boolean isScaleCoherentLeg(List<Pivot> interior, Pivot from, Pivot to) {
        double tolerance = Math.max(Math.abs(from.price()), Math.abs(to.price())) * 1.0e-9;
        double low = Math.min(from.price(), to.price()) - tolerance;
        double high = Math.max(from.price(), to.price()) + tolerance;
        for (Pivot pivot : interior) {
            if (pivot.index() <= from.index()) continue;
            if (pivot.index() >= to.index()) break;
            if (pivot.price() < low || pivot.price() > high) return false;
        }
        return true;
    }

    private boolean isScaleCoherentGrouping(List<Pivot> detectedInterior, List<Pivot> sequence) {
        var cache = coherenceRanges.get();
        PivotContainment ranges = cache == null ? null : cache.get(detectedInterior);
        if (ranges == null) {
            ranges = new PivotContainment(detectedInterior);
            if (cache != null) { if (cache.size() >= 512) cache.clear(); cache.put(detectedInterior, ranges); }
        }
        // Selected boundaries are excluded by the open interval in contains().
        for (int index = 0; index + 1 < sequence.size(); index++)
            if (!ranges.contains(sequence.get(index), sequence.get(index + 1))) return false;
        return true;
    }

    boolean diagonalAllowedAt(String normalizedParentLabel) {
        return java.util.Set.of("I", "V", "1", "5", "A", "C")
                .contains(normalizedParentLabel);
    }

    private boolean passesFractalMotiveHardRules(List<Pivot> sequence, boolean rising) {
        Pivot w0 = sequence.get(0);
        Pivot w1 = sequence.get(1);
        Pivot w2 = sequence.get(2);
        Pivot w3 = sequence.get(3);
        Pivot w4 = sequence.get(4);
        Pivot w5 = sequence.get(5);
        double one = Math.abs(w1.price() - w0.price());
        double three = Math.abs(w3.price() - w2.price());
        double five = Math.abs(w5.price() - w4.price());
        boolean directional = rising
                ? w1.price() > w0.price()
                && w2.price() > w0.price()
                && w3.price() > w1.price()
                && w4.price() > w1.price()
                && w5.price() > w4.price()
                : w1.price() < w0.price()
                && w2.price() < w0.price()
                && w3.price() < w1.price()
                && w4.price() < w1.price()
                && w5.price() < w4.price();
        return directional
                && one > 0.0 && three > 0.0 && five > 0.0
                && three >= Math.min(one, five)
                && hasValidImpulseTiming(w0, w1, w2, w3, w4)
                && w5.index() - w4.index() >= detectionRules.minimumLegSpanCandles();
    }

    void collectCorrectionSubdivisionCandidates(List<EnrichedCandle> candles,
                                                         List<Pivot> detected,
                                                         double startPrice,
                                                         double endPrice,
                                                         List<SubdivisionCandidate> candidates) {
        boolean rising = endPrice > startPrice;
        PivotType startType = rising ? PivotType.LOW : PivotType.HIGH;
        PivotType[] interiorTypes = rising
                ? new PivotType[]{PivotType.HIGH, PivotType.LOW}
                : new PivotType[]{PivotType.LOW, PivotType.HIGH};
        Pivot start = closestBoundaryPivot(candles, startPrice, startType, true);
        Pivot end = closestBoundaryPivot(candles, endPrice, opposite(startType), false);
        if (start == null || end == null || start.index() >= end.index()) return;
        List<Pivot> interior = pivotsStrictlyBetween(detected, start, end);
        if (isCompleteMotiveAtThisDegree(interior, start, end, rising)) return;
        for (List<Pivot> selected : selectDegreePivots(
                interior, interiorTypes, start, end, Integer.MAX_VALUE)) {
            List<Pivot> sequence = List.of(start, selected.get(0), selected.get(1), end);
            if (!isScaleCoherentGrouping(interior, sequence)) continue;
            double waveA = Math.abs(sequence.get(1).price() - sequence.get(0).price());
            double waveB = Math.abs(sequence.get(2).price() - sequence.get(1).price());
            double waveC = Math.abs(sequence.get(3).price() - sequence.get(2).price());
            double bRetracement = safeRatio(waveB, waveA);
            double cToA = safeRatio(waveC, waveA);
            boolean progresses = rising
                    ? sequence.get(3).price() > sequence.get(0).price()
                    : sequence.get(3).price() < sequence.get(0).price();
            if (!progresses || waveA <= 0.0 || waveC <= 0.0
                    || bRetracement < 0.10 || bRetracement > detectionRules.waveBMaximumRecovery()
                    || cToA < 0.25 || cToA > 3.0) {
                continue;
            }
            int confidence = 62;
            if (between(bRetracement, 0.382, 0.786)) confidence += 8;
            else if (between(bRetracement, 0.236, 1.0)) confidence += 4;
            if (!waveCToARatioAllowed(cToA)) continue;
            if (between(cToA, detectionRules.waveCCommonMinRatio(), detectionRules.waveCCommonMaxRatio())) confidence += 10;
            else if (between(cToA, detectionRules.waveCPreferredMinRatio(), detectionRules.waveCPreferredMaxRatio())) confidence += 5;
            if (sequence.get(1).index() - sequence.get(0).index() >= detectionRules.minimumLegSpanCandles()
                    && sequence.get(3).index() - sequence.get(2).index() >= detectionRules.minimumLegSpanCandles()) {
                confidence += 5;
            }
            boolean flat = bRetracement >= .90;
            if (!flat && !(rising ? end.price() > sequence.get(1).price()
                    : end.price() < sequence.get(1).price())) continue;
            int groupedPivots = interior.size() - selected.size();
            confidence = Math.max(60, confidence - Math.min(18, groupedPivots * 2));
            SubdivisionKind correctionKind = flat
                    ? SubdivisionKind.FLAT : SubdivisionKind.ZIGZAG;
            List<String> evidence = new ArrayList<>(List.of(
                    flat
                            ? "Three alternating lower-degree legs form a flat A-B-C at the selected degree."
                            : "Three alternating lower-degree legs form a zigzag A-B-C at the selected degree.",
                    "Wave B retraces " + formatPercentage(bRetracement) + " of Wave A.",
                    "Wave C is " + roundRatio(cToA) + "x the length of Wave A.",
                    flat
                            ? "The flat requires 3-3-5 children; finer child counts are not established by these endpoints."
                            : "The zigzag requires 5-3-5 children; finer child counts are not established by these endpoints."));
            evidence.add(groupedPivots > 0
                    ? groupedPivots + " smaller pivots remain bounded inside their enclosing A/B/C legs."
                    : "Every detected pivot at this sensitivity is consumed by the A-B-C count.");
            candidates.add(new SubdivisionCandidate(
                    correctionKind,
                    Math.min(92, confidence),
                    sequence,
                    List.copyOf(evidence)));
        }
    }

    private boolean isCompleteMotiveAtThisDegree(
            List<Pivot> interior, Pivot start, Pivot end, boolean rising) {
        if (interior.size() != 4) return false;
        PivotType[] motiveTypes = alternatingInteriorTypes(start.type(), 4);
        if (!matchesTypes(interior, motiveTypes)) return false;
        List<Pivot> sequence = List.of(start, interior.get(0), interior.get(1),
                interior.get(2), interior.get(3), end);
        return passesFractalMotiveHardRules(sequence, rising)
                || isDiagonalSubdivision(sequence, rising);
    }

    private List<Pivot> pivotsStrictlyBetween(List<Pivot> detected, Pivot start, Pivot end) {
        int from = pivotLowerBound(detected, start.index() + 1);
        int to = pivotLowerBound(detected, end.index());
        return detected.subList(from, Math.max(from, to));
    }

    private static int pivotLowerBound(List<Pivot> pivots, int index) {
        int low = 0, high = pivots.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (pivots.get(mid).index() < index) low = mid + 1; else high = mid;
        }
        return low;
    }

    void collectComplexCorrectionSubdivisionCandidates(
            List<EnrichedCandle> candles,
            List<Pivot> detected,
            double startPrice,
            double endPrice,
            List<SubdivisionCandidate> candidates) {
        boolean rising = endPrice > startPrice;
        PivotType startType = rising ? PivotType.LOW : PivotType.HIGH;
        Pivot start = closestBoundaryPivot(candles, startPrice, startType, true);
        Pivot end = closestBoundaryPivot(candles, endPrice, opposite(startType), false);
        if (start == null || end == null || start.index() >= end.index()) return;
        collectComplexCorrection(candles, detected, start, end, rising, 7, candidates);
        collectComplexCorrection(candles, detected, start, end, rising, 11, candidates);
        if (detectionRules.allowTriangles()) {
            collectTriangleEndingCombination(detected, start, end, rising, false, candidates);
            collectTriangleEndingCombination(detected, start, end, rising, true, candidates);
        }
    }

    private void collectTriangleEndingCombination(
            List<Pivot> detected,
            Pivot start,
            Pivot end,
            boolean rising,
            boolean triple,
            List<SubdivisionCandidate> candidates) {
        int legCount = triple ? 13 : 9;
        int interiorCount = legCount - 1;
        PivotType[] expected = alternatingInteriorTypes(start.type(), interiorCount);
        List<Pivot> interior = pivotsStrictlyBetween(detected, start, end);
        if (interior.size() != interiorCount || !matchesTypes(interior, expected)) return;
            List<Pivot> sequence = new ArrayList<>();
            sequence.add(start);
            sequence.addAll(interior);
            sequence.add(end);
            if (minimumLegSpan(sequence, legCount) < 1) return;

            CorrectionComponentType first = correctionComponentType(sequence, 0, rising);
            CorrectionComponentType second = triple
                    ? correctionComponentType(sequence, 4, rising) : CorrectionComponentType.NONE;
            int triangleStart = triple ? 8 : 4;
            List<Pivot> triangle = List.copyOf(sequence.subList(triangleStart, triangleStart + 6));
            int zigzags = (first == CorrectionComponentType.ZIGZAG ? 1 : 0)
                    + (second == CorrectionComponentType.ZIGZAG ? 1 : 0);
            boolean connectors = directedMove(sequence.get(3), sequence.get(4), !rising)
                    && (!triple || directedMove(sequence.get(7), sequence.get(8), !rising));
            if (first == CorrectionComponentType.NONE
                    || triple && second == CorrectionComponentType.NONE
                    || zigzags > 1 || !connectors
                    || !directedMove(sequence.getFirst(), sequence.getLast(), rising)
                    || !isTriangleSequence(triangle, rising)) return;

            SubdivisionKind kind = triple ? SubdivisionKind.TRIPLE_THREE : SubdivisionKind.DOUBLE_THREE;
            candidates.add(new SubdivisionCandidate(
                    kind,
                    triple ? 62 : 78,
                    List.copyOf(sequence),
                    List.of(
                            kind.displayName + " ends with the only triangle in the combination.",
                            "Every X connector is corrective and moves against the larger correction.",
                            "The final A-B-C-D-E contracts and occupies the terminal actionary position.")));
    }

    private void collectComplexCorrection(
            List<EnrichedCandle> candles,
            List<Pivot> detected,
            Pivot start,
            Pivot end,
            boolean rising,
            int legCount,
            List<SubdivisionCandidate> candidates) {
        int interiorCount = legCount - 1;
        PivotType[] expected = alternatingInteriorTypes(start.type(), interiorCount);
        List<Pivot> interior = pivotsStrictlyBetween(detected, start, end);
        if (interior.size() != interiorCount || !matchesTypes(interior, expected)) return;
            List<Pivot> sequence = new ArrayList<>();
            sequence.add(start);
            sequence.addAll(interior);
            sequence.add(end);
            if (sequence.size() != legCount + 1 || minimumLegSpan(sequence, legCount) < 1) return;

            CorrectionComponentType first = correctionComponentType(sequence, 0, rising);
            CorrectionComponentType second = correctionComponentType(sequence, 4, rising);
            CorrectionComponentType third = legCount == 7
                    ? CorrectionComponentType.NONE : correctionComponentType(sequence, 8, rising);
            boolean connectors = directedMove(sequence.get(3), sequence.get(4), !rising)
                    && (legCount == 7 || directedMove(sequence.get(7), sequence.get(8), !rising));
            boolean progresses = directedMove(sequence.getFirst(), sequence.getLast(), rising);
            if (first == CorrectionComponentType.NONE || second == CorrectionComponentType.NONE
                    || legCount == 11 && third == CorrectionComponentType.NONE
                    || !connectors || !progresses) return;

            int zigzags = (first == CorrectionComponentType.ZIGZAG ? 1 : 0)
                    + (second == CorrectionComponentType.ZIGZAG ? 1 : 0)
                    + (third == CorrectionComponentType.ZIGZAG ? 1 : 0);
            boolean allZigzags = zigzags == (legCount == 7 ? 2 : 3);
            boolean textbookCombination = !allZigzags && zigzags <= 1;
            if (!allZigzags && !textbookCombination) return;
            SubdivisionKind kind = legCount == 7
                    ? allZigzags ? SubdivisionKind.DOUBLE_ZIGZAG : SubdivisionKind.DOUBLE_THREE
                    : allZigzags ? SubdivisionKind.TRIPLE_ZIGZAG : SubdivisionKind.TRIPLE_THREE;
            String label = kind.displayName;
            int confidence = switch (kind) {
                case DOUBLE_ZIGZAG -> 76;
                case DOUBLE_THREE -> 74;
                case TRIPLE_ZIGZAG -> 64;
                case TRIPLE_THREE -> 60;
                default -> throw new IllegalStateException("Unexpected complex correction kind " + kind);
            };
            candidates.add(new SubdivisionCandidate(
                    kind,
                    confidence,
                    List.copyOf(sequence),
                    List.of(
                            label + " contains " + legCount + " chronological corrective legs.",
                            "W/Y" + (legCount == 11 ? "/Z" : "") + " resolve as "
                                    + first + "/" + second
                                    + (legCount == 11 ? "/" + third : "") + ".",
                            allZigzags
                                    ? "Every actionary component is a zigzag; this is a double/triple zigzag, not a sideways combination."
                                    : "The corrective components satisfy the textbook combination limit of at most one zigzag.",
                            "Each X wave moves against the correction and is treated as corrective at the terminal observable degree.")));
    }

    private CorrectionComponentType correctionComponentType(
            List<Pivot> sequence, int offset, boolean rising) {
        if (offset + 3 >= sequence.size()) return CorrectionComponentType.NONE;
        Pivot a0 = sequence.get(offset);
        Pivot a = sequence.get(offset + 1);
        Pivot b = sequence.get(offset + 2);
        Pivot c = sequence.get(offset + 3);
        double waveA = Math.abs(a.price() - a0.price());
        double waveB = Math.abs(b.price() - a.price());
        double waveC = Math.abs(c.price() - b.price());
        double bRatio = safeRatio(waveB, waveA);
        double cRatio = safeRatio(waveC, waveA);
        boolean valid = directedMove(a0, a, rising)
                && directedMove(a, b, !rising)
                && directedMove(b, c, rising)
                && waveA > 0.0 && waveC > 0.0
                && bRatio >= .10 && bRatio <= detectionRules.waveBMaximumRecovery()
                && cRatio >= .25 && cRatio <= 3.0
                && waveCToARatioAllowed(cRatio);
        if (!valid) return CorrectionComponentType.NONE;
        if (bRatio < .90 && !directedMove(a, c, rising)) return CorrectionComponentType.NONE;
        return bRatio >= .90 ? CorrectionComponentType.FLAT : CorrectionComponentType.ZIGZAG;
    }

    boolean directedMove(Pivot from, Pivot to, boolean rising) {
        return rising ? to.price() > from.price() : to.price() < from.price();
    }

    private Pivot closestBoundaryPivot(List<EnrichedCandle> candles,
                                       double parentPrice,
                                       PivotType type,
                                       boolean preferEarlierOnTie) {
        var memo = boundaryPivots.get();
        if (memo == null) return computeBoundaryPivot(candles, parentPrice, type, preferEarlierOnTie);
        return memo.computeIfAbsent(new BoundaryKey(candles, parentPrice, type, preferEarlierOnTie),
                ignored -> java.util.Optional.ofNullable(computeBoundaryPivot(candles, parentPrice, type, preferEarlierOnTie))).orElse(null);
    }

    private Pivot computeBoundaryPivot(List<EnrichedCandle> candles, double parentPrice,
                                        PivotType type, boolean preferEarlierOnTie) {
        if (candles == null || candles.isEmpty() || !Double.isFinite(parentPrice)) return null;
        int bestIndex = -1;
        double bestPrice = Double.NaN;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int index = 0; index < candles.size(); index++) {
            EnrichedCandle candle = candles.get(index);
            double candidatePrice = type == PivotType.HIGH ? candle.high() : candle.low();
            if (!Double.isFinite(candidatePrice)) continue;
            // A crossing of the requested price in the middle of another leg is not a boundary pivot.
            if (index > 0 && (type == PivotType.HIGH
                    ? candidatePrice < candles.get(index - 1).high()
                    : candidatePrice > candles.get(index - 1).low())) continue;
            if (index + 1 < candles.size() && (type == PivotType.HIGH
                    ? candidatePrice < candles.get(index + 1).high()
                    : candidatePrice > candles.get(index + 1).low())) continue;
            double distance = Math.abs(candidatePrice - parentPrice);
            double tolerance = Math.max(1.0, Math.max(Math.abs(parentPrice), Math.abs(candidatePrice))) * 1.0e-10;
            boolean closer = distance + tolerance < bestDistance;
            boolean tied = Math.abs(distance - bestDistance) <= tolerance;
            if (closer || tied && (bestIndex < 0
                    || preferEarlierOnTie && index < bestIndex
                    || !preferEarlierOnTie && index > bestIndex)) {
                bestIndex = index;
                bestPrice = candidatePrice;
                bestDistance = distance;
            }
        }
        // Small feed rounding differences are acceptable; unrelated extrema are not.
        double boundaryTolerance = Math.max(1e-8, Math.abs(parentPrice) * .0075);
        return bestIndex < 0 || bestDistance > boundaryTolerance
                ? null : new Pivot(bestIndex, type, bestPrice);
    }

    void collectTriangleSubdivisionCandidates(List<EnrichedCandle> candles,
                                                       List<Pivot> detected,
                                                       double startPrice,
                                                       double endPrice,
                                                       List<SubdivisionCandidate> candidates) {
        boolean rising = endPrice > startPrice;
        PivotType startType = rising ? PivotType.LOW : PivotType.HIGH;
        PivotType[] interiorTypes = rising
                ? new PivotType[]{PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW}
                : new PivotType[]{PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH};
        Pivot start = closestBoundaryPivot(candles, startPrice, startType, true);
        Pivot end = closestBoundaryPivot(candles, endPrice, opposite(startType), false);
        if (start == null || end == null || start.index() >= end.index()) return;
        List<Pivot> interior = pivotsStrictlyBetween(detected, start, end);
        if (interior.size() != 4 || !matchesTypes(interior, interiorTypes)) return;
            List<Pivot> sequence = List.of(start, interior.get(0), interior.get(1),
                    interior.get(2), interior.get(3), end);
            SubdivisionKind triangle = triangleKind(sequence, rising);
            if (triangle == null) return;
            candidates.add(new SubdivisionCandidate(
                    triangle,
                    82,
                    sequence,
                    List.of(
                            "Five overlapping lower-degree legs form an A-B-C-D-E candidate.",
                            triangle.displayName + " boundary geometry is satisfied.",
                            "Every child pivot occurs inside the selected parent-wave boundary.")));
    }

    private boolean isTriangleSequence(List<Pivot> sequence, boolean rising) {
        return triangleKind(sequence, rising) != null;
    }

    private SubdivisionKind triangleKind(List<Pivot> sequence, boolean rising) {
        if (sequence.size() != 6) return null;
        if (minimumLegSpan(sequence, 5) < detectionRules.minimumLegSpanCandles()) return null;
        double sign = rising ? 1 : -1;
        double a = sequence.get(1).price() * sign, b = sequence.get(2).price() * sign;
        double c = sequence.get(3).price() * sign, d = sequence.get(4).price() * sign;
        double e = sequence.get(5).price() * sign;
        if (!(a > b && c > b && c > d && e > d)) return null;
        double tolerance = Math.abs(a - b) * .01;
        if (c > a + tolerance && d < b - tolerance && e > c + tolerance)
            return SubdivisionKind.EXPANDING_TRIANGLE;
        if (e < c && ((Math.abs(a - c) <= tolerance && d > b)
                || (c < a && Math.abs(d - b) <= tolerance))) return SubdivisionKind.BARRIER_TRIANGLE;
        boolean contracting = rising
                ? sequence.get(1).price() > sequence.get(3).price()
                && sequence.get(3).price() > sequence.get(5).price()
                && sequence.get(2).price() < sequence.get(4).price()
                : sequence.get(1).price() < sequence.get(3).price()
                && sequence.get(3).price() < sequence.get(5).price()
                && sequence.get(2).price() > sequence.get(4).price();
        return contracting
                && hasValidImpulseTiming(sequence.get(0), sequence.get(1), sequence.get(2),
                sequence.get(3), sequence.get(4))
                && sequence.get(5).index() - sequence.get(4).index()
                >= detectionRules.minimumLegSpanCandles() ? SubdivisionKind.TRIANGLE : null;
    }

    private boolean isDiagonalSubdivision(List<Pivot> sequence, boolean rising) {
        Pivot w0 = sequence.get(0);
        Pivot w1 = sequence.get(1);
        Pivot w2 = sequence.get(2);
        Pivot w3 = sequence.get(3);
        Pivot w4 = sequence.get(4);
        Pivot w5 = sequence.get(5);
        double one = Math.abs(w1.price() - w0.price());
        double three = Math.abs(w3.price() - w2.price());
        double five = Math.abs(w5.price() - w4.price());
        boolean directional = rising
                ? w1.price() > w0.price() && w2.price() > w0.price()
                && w3.price() > w1.price() && w4.price() > w2.price() && w5.price() > w4.price()
                : w1.price() < w0.price() && w2.price() < w0.price()
                && w3.price() < w1.price() && w4.price() < w2.price() && w5.price() < w4.price();
        boolean waveFourOverlapsWaveOne = rising
                ? w4.price() <= w1.price() : w4.price() >= w1.price();
        return directional
                && waveFourOverlapsWaveOne
                && diagonalShape(sequence)
                && hasValidImpulseTiming(w0, w1, w2, w3, w4)
                && actionaryWaveLengthsAllowed(one, three, five)
                && w5.index() - w4.index() >= detectionRules.minimumLegSpanCandles();
    }

    private boolean diagonalShape(List<Pivot> p) {
        double one = Math.abs(p.get(1).price() - p.get(0).price());
        double two = Math.abs(p.get(2).price() - p.get(1).price());
        double three = Math.abs(p.get(3).price() - p.get(2).price());
        double four = Math.abs(p.get(4).price() - p.get(3).price());
        double five = Math.abs(p.get(5).price() - p.get(4).price());
        double epsilon = Math.max(one, Math.max(three, five)) * 1e-9;
        boolean contracting = three <= one + epsilon && five < three - epsilon
                && four <= two + epsilon;
        boolean expanding = three > one + epsilon && five > three + epsilon && four > two + epsilon;
        double sign = p.get(1).type() == PivotType.HIGH ? 1 : -1;
        double upperSlope = sign * (p.get(3).price()-p.get(1).price()) / (p.get(3).index()-p.get(1).index());
        double lowerSlope = sign * (p.get(4).price()-p.get(2).price()) / (p.get(4).index()-p.get(2).index());
        double widthAtTwo = sign * (p.get(1).price()-p.get(2).price())
                + upperSlope*(p.get(2).index()-p.get(1).index());
        double widthAtFour = sign * (p.get(3).price()-p.get(4).price())
                + upperSlope*(p.get(4).index()-p.get(3).index());
        return widthAtTwo > 0 && widthAtFour > 0
                && (contracting && upperSlope < lowerSlope || expanding && upperSlope > lowerSlope);
    }

    private int motiveSubdivisionConfidence(List<Pivot> sequence, boolean rising, boolean diagonal) {
        double one = Math.abs(sequence.get(1).price() - sequence.get(0).price());
        double two = safeRatio(Math.abs(sequence.get(2).price() - sequence.get(1).price()), one);
        double three = Math.abs(sequence.get(3).price() - sequence.get(2).price());
        double four = safeRatio(Math.abs(sequence.get(4).price() - sequence.get(3).price()), three);
        double five = Math.abs(sequence.get(5).price() - sequence.get(4).price());
        int score = diagonal ? 61 : 72;
        if (between(two, detectionRules.waveTwoCommonMinRetracement(),
                detectionRules.waveTwoCommonMaxRetracement())) score += 6;
        if (between(four, detectionRules.waveFourCommonMinRetracement(),
                detectionRules.waveFourCommonMaxRetracement())) score += 6;
        if (safeRatio(three, one) >= 1.0) score += 5;
        if (three >= Math.min(one, five)) score += 4;
        boolean fifthExtends = rising
                ? sequence.get(5).price() > sequence.get(3).price()
                : sequence.get(5).price() < sequence.get(3).price();
        if (fifthExtends) score += 3;
        return Math.min(diagonal ? 76 : 96, score);
    }

    PivotType opposite(PivotType type) {
        return type == PivotType.HIGH ? PivotType.LOW : PivotType.HIGH;
    }

    String subdivisionKey(SubdivisionCandidate candidate) {
        return candidate.kind().name() + ':' + candidate.pivots().stream()
                .map(pivot -> pivot.type().name().charAt(0) + Integer.toString(pivot.index()))
                .collect(java.util.stream.Collectors.joining("-"));
    }

    List<ElliottWavePoint> subdivisionPoints(List<EnrichedCandle> candles,
                                                     SubdivisionCandidate candidate) {
        String[] labels = switch (candidate.kind()) {
            case ZIGZAG, FLAT -> new String[]{"", "a", "b", "c"};
            case DOUBLE_ZIGZAG ->
                    new String[]{"", "w.a", "w.b", "w.c", "x", "y.a", "y.b", "y.c"};
            case DOUBLE_THREE -> candidate.pivots().size() == 10
                    ? new String[]{"", "w.a", "w.b", "w.c", "x", "y.a", "y.b", "y.c", "y.d", "y.e"}
                    : new String[]{"", "w.a", "w.b", "w.c", "x", "y.a", "y.b", "y.c"};
            case TRIPLE_ZIGZAG -> new String[]{"", "w.a", "w.b", "w.c", "x1",
                    "y.a", "y.b", "y.c", "x2", "z.a", "z.b", "z.c"};
            case TRIPLE_THREE -> candidate.pivots().size() == 14
                    ? new String[]{"", "w.a", "w.b", "w.c", "x1", "y.a", "y.b", "y.c", "x2",
                    "z.a", "z.b", "z.c", "z.d", "z.e"}
                    : new String[]{"", "w.a", "w.b", "w.c", "x1",
                    "y.a", "y.b", "y.c", "x2", "z.a", "z.b", "z.c"};
            case TRIANGLE, BARRIER_TRIANGLE, EXPANDING_TRIANGLE -> new String[]{"", "a", "b", "c", "d", "e"};
            default -> new String[]{"", "i", "ii", "iii", "iv", "v"};
        };
        List<ElliottWavePoint> points = new ArrayList<>();
        for (int index = 0; index < candidate.pivots().size(); index++) {
            Pivot pivot = candidate.pivots().get(index);
            points.add(new ElliottWavePoint(
                    labels[index],
                    candles.get(pivot.index()).timestamp(),
                    pivot.price(),
                    pivot.type().name()));
        }
        return List.copyOf(points);
    }

    enum SubdivisionKind {
        MOTIVE("Motive 1-2-3-4-5"),
        DIAGONAL("Motive diagonal 1-2-3-4-5"),
        ZIGZAG("Corrective zigzag A-B-C"),
        FLAT("Corrective flat A-B-C"),
        DOUBLE_ZIGZAG("Double zigzag W-X-Y"),
        DOUBLE_THREE("Double-three combination W-X-Y"),
        TRIPLE_ZIGZAG("Triple zigzag W-X-Y-X-Z"),
        TRIPLE_THREE("Triple-three combination W-X-Y-X-Z"),
        TRIANGLE("Contracting triangle A-B-C-D-E"),
        BARRIER_TRIANGLE("Barrier triangle A-B-C-D-E"),
        EXPANDING_TRIANGLE("Expanding triangle A-B-C-D-E");

        final String displayName;

        SubdivisionKind(String displayName) {
            this.displayName = displayName;
        }
    }

    private enum CorrectionComponentType {
        NONE,
        ZIGZAG,
        FLAT
    }

    record SubdivisionCandidate(SubdivisionKind kind,
                                        int confidence,
                                        List<Pivot> pivots,
                                        List<String> evidence) {
    }
}
