package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.enums.ElliottSignalStage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chooses a wave's subdivision among the candidates, level by level, and checks that a count's waves subdivide as the rules require.
 */
abstract class ElliottSubdivisionSearch extends ElliottSubdivisionCandidates {
    private static final BoundedTtlCache<SharedSubdivisionKey, List<ElliottSubdivision>> sharedSubdivisions = new BoundedTtlCache<>(512, 600);
    private final ThreadLocal<Integer> grammarDepth = ThreadLocal.withInitial(() -> 0);
    final ThreadLocal<Map<SubdivisionMemoKey, List<ElliottSubdivision>>> subdivisionMemo = new ThreadLocal<>();
    private final ThreadLocal<java.util.IdentityHashMap<List<EnrichedCandle>, GrammarInput>> grammarInputs = new ThreadLocal<>();
    final ThreadLocal<Boolean> rankingOnly = ThreadLocal.withInitial(() -> false);

    ElliottSubdivisionSearch(int presentSignalLookbackCandles, ScoringModel scoringModel, DetectionRules detectionRules) {
        super(presentSignalLookbackCandles, scoringModel, detectionRules);
    }

    private record SharedSubdivisionKey(DetectionRules rules, ScoringModel scoring, int lookback,
                                        String parentLabel, SubdivisionMemoKey input) { }

    record SubdivisionMemoKey(List<EnrichedCandle> candles, String label, double start, double end, int depth, boolean bestPerLabel, String bestKind, boolean rankingOnly) {}

    record SubdivisionSelectionKey(String mode, String label, long startTime, double startPrice, long endTime, double endPrice) {}

    record GrammarLegKey(ElliottWavePoint from, ElliottWavePoint to, String requested, int depth) {}

    record GrammarInput(List<EnrichedCandle> candles, Map<GrammarLegKey, List<ElliottSubdivision>> options,
                                Map<Integer, Double> previewAtr) {}

    GrammarInput grammarInput(List<EnrichedCandle> input) {
        var memo = grammarInputs.get();
        if (memo != null && memo.containsKey(input)) return memo.get(input);
        Map<GrammarLegKey, List<ElliottSubdivision>> options = new LinkedHashMap<>(32, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<GrammarLegKey, List<ElliottSubdivision>> entry) {
                return size() > 8192;
            }
        };
        var result = new GrammarInput(ValidatedCandleWindow.latest(input), options, new java.util.HashMap<>());
        if (memo != null && memo.size() < 2048) memo.put(input, result);
        return result;
    }

    <T> T withSubdivisionMemo(java.util.function.Supplier<T> work) {
        if (subdivisionMemo.get() != null) return work.get();
        // Eviction only causes recomputation; it never excludes a count. Full candle values
        // and grammar depth keep corrected data and different observed depths independent.
        subdivisionMemo.set(new LinkedHashMap<>(256, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<SubdivisionMemoKey, List<ElliottSubdivision>> entry) {
                return size() > 16_384;
            }
        });
        grammarInputs.set(new java.util.IdentityHashMap<>());
        coherenceRanges.set(new java.util.IdentityHashMap<>());
        pivotTrajectories.set(new LinkedHashMap<>(32, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<PivotOrigin, PivotTrajectory> entry) { return size() > 256; }
        });
        boundaryPivots.set(new LinkedHashMap<>(256, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<BoundaryKey, java.util.Optional<Pivot>> entry) { return size() > 16384; }
        });
        pivotScans.set(new LinkedHashMap<>(256, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<PivotScanKey, List<Pivot>> entry) {
                return size() > 16_384;
            }
        });
        try { return work.get(); } finally { subdivisionMemo.remove(); grammarInputs.remove(); pivotScans.remove(); coherenceRanges.remove(); pivotTrajectories.remove(); boundaryPivots.remove(); }
    }

    /**
     * Everything besides its inputs that a detection depends on. Detectors are created per rule, so results
     * remembered within a check are keyed by this, not by the instance: followers with the same settings share them.
     */
    List<Object> settingsKey() {
        return List.of(detectionRules, scoringModel, presentSignalLookbackCandles, reuseCorrectionSuffixes(), rankingOnly.get());
    }

    int indexAtTimestamp(List<EnrichedCandle> candles, Long timestamp) {
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).timestamp().equals(timestamp)) {
                return index;
            }
        }
        return -1;
    }

    /**
     * Looks for one defensible Elliott degree inside a completed parent leg.
     * The supplied candles must already be limited to the parent leg and to the
     * historical as-of boundary. A missing result is intentional: Elliott
     * labels are not forced onto price action that does not satisfy the rules.
     */
    public java.util.Optional<ElliottSubdivision> findSubdivision(
            List<EnrichedCandle> parentCandles,
            String parentLabel,
            double parentStartPrice,
            double parentEndPrice) {
        if (parentCandles == null || parentLabel == null
                || !Double.isFinite(parentStartPrice) || !Double.isFinite(parentEndPrice)
                || Double.compare(parentStartPrice, parentEndPrice) == 0) {
            return java.util.Optional.empty();
        }
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(parentCandles);
        if (candles.size() < 6) {
            return java.util.Optional.empty();
        }

        String normalizedLabel = grammarLabel(parentLabel);
        boolean motiveExpected = java.util.Set.of("I", "III", "V", "1", "3", "5", "A", "C")
                .contains(normalizedLabel);
        boolean correctionExpected = java.util.Set.of("II", "IV", "2", "4", "A", "B", "C", "D", "E")
                .contains(normalizedLabel);
        List<ElliottSubdivision> options = findStrictSubdivisions(candles, normalizedLabel,
                parentStartPrice, parentEndPrice);
        if (options.isEmpty()) return bestEffortSubdivision(candles, normalizedLabel,
                motiveExpected, correctionExpected, parentStartPrice, parentEndPrice);
        ElliottSubdivision best = options.getFirst();
        List<ElliottSubdivisionAlternative> alternatives = options.stream().skip(1).limit(1)
                .map(o -> new ElliottSubdivisionAlternative(o.structureLabel(), o.confidence(), o.points())).toList();
        return java.util.Optional.of(new ElliottSubdivision(best.structureLabel(), best.confidence(), best.validated(),
                best.points(), best.evidence(), alternatives, best.observedDepth(), best.unresolvedLegs()));
    }

    /**
     * Returns only structurally valid lower-timeframe counts for top-down fractal mapping.
     * Unlike the interactive legacy drill-down, this method never manufactures a provisional
     * best-fit count: callers can reject the parent and try another pivot candidate instead.
     */
    public List<ElliottSubdivision> findStrictSubdivisions(
            List<EnrichedCandle> parentCandles,
            String parentLabel,
            double parentStartPrice,
            double parentEndPrice) {
        return findStrictSubdivisions(parentCandles, parentLabel, parentStartPrice, parentEndPrice, false);
    }

    private List<ElliottSubdivision> findStrictSubdivisions(List<EnrichedCandle> parentCandles,
            String parentLabel, double parentStartPrice, double parentEndPrice, boolean bestPerLabel) {
        return findStrictSubdivisions(parentCandles, parentLabel, parentStartPrice, parentEndPrice, bestPerLabel, null);
    }

    /** Package-private for ElliottSubdivisionEquivalenceTest, which checks every search mode. */
    List<ElliottSubdivision> findStrictSubdivisions(List<EnrichedCandle> parentCandles,
            String parentLabel, double parentStartPrice, double parentEndPrice, boolean bestPerLabel, String bestKind) {
        if (parentCandles == null || parentLabel == null
                || !Double.isFinite(parentStartPrice) || !Double.isFinite(parentEndPrice)
                || Double.compare(parentStartPrice, parentEndPrice) == 0) {
            return List.of();
        }
        return withSubdivisionMemo(() -> {
            var key = new SubdivisionMemoKey(ValidatedCandleWindow.latest(parentCandles), grammarLabel(parentLabel),
                    parentStartPrice, parentEndPrice, grammarDepth.get(), bestPerLabel, bestKind, rankingOnly.get());
            var memo = subdivisionMemo.get();
            // Threads of a parallel count work each search out once between them.
            if (memo instanceof SharedMemo<SubdivisionMemoKey, List<ElliottSubdivision>> shared) {
                return shared.once(key, () -> searchSubdivisions(key, parentLabel, parentStartPrice, parentEndPrice, bestPerLabel, bestKind));
            }
            var saved = memo.get(key);
            if (saved != null) return saved;
            var result = searchSubdivisions(key, parentLabel, parentStartPrice, parentEndPrice, bestPerLabel, bestKind);
            memo.put(key, result);
            return result;
        });
    }

    /** The search behind the per-count memo: from the cache shared by every count, or worked out and kept there. */
    private List<ElliottSubdivision> searchSubdivisions(SubdivisionMemoKey key, String parentLabel, double parentStartPrice,
            double parentEndPrice, boolean bestPerLabel, String bestKind) {
        SharedSubdivisionKey sharedKey = null;
        long now = java.time.Instant.now().getEpochSecond();
        if (bestPerLabel && key.depth() == 0 && key.candles().size() <= 2048) {
            sharedKey = new SharedSubdivisionKey(detectionRules, scoringModel, presentSignalLookbackCandles,
                    parentLabel, key);
            var saved = sharedSubdivisions.get(sharedKey, now);
            if (saved != null) return saved;
        }
        long started = System.nanoTime();
        var result = computeStrictSubdivisions(key.candles(), parentLabel, parentStartPrice, parentEndPrice, bestPerLabel, bestKind);
        if (sharedKey != null && System.nanoTime() - started >= 100000) {
            var retained = new SharedSubdivisionKey(detectionRules, scoringModel, presentSignalLookbackCandles,
                    parentLabel, new SubdivisionMemoKey(key.candles() instanceof ValidatedCandleWindow window
                            ? window.frozenCopy() : List.copyOf(key.candles()), key.label(), key.start(),
                    key.end(), key.depth(), key.bestPerLabel(), key.bestKind(), key.rankingOnly()));
            sharedSubdivisions.put(retained, List.copyOf(result), now);
        }
        return result;
    }

    private List<ElliottSubdivision> computeStrictSubdivisions(List<EnrichedCandle> parentCandles,
            String parentLabel, double parentStartPrice, double parentEndPrice, boolean bestPerLabel, String bestKind) {
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(parentCandles);
        String label = grammarLabel(parentLabel);
        boolean motive = java.util.Set.of("I", "III", "V", "1", "3", "5", "A", "C")
                .contains(label);
        boolean corrective = java.util.Set.of("II", "IV", "2", "4", "A", "B", "C", "D", "E")
                .contains(label);
        int minimumCandles = motive && !corrective ? 6 : 4;
        if ((!motive && !corrective) || candles.size() < minimumCandles) return List.of();

        List<SubdivisionCandidate> candidates = new ArrayList<>();
        for (double sensitivity : detectionRules.pivotSensitivities()) {
            JobLeaseGuard.checkActive();
            List<Pivot> pivots = findPivots(candles, sensitivity);
            if (motive && !"CORRECTIVE".equals(bestKind)) {
                collectStrictMotiveSubdivisionCandidates(
                        candles, pivots, parentStartPrice, parentEndPrice,
                        diagonalAllowedAt(label), candidates);
            }
            if (corrective && !"MOTIVE".equals(bestKind)) {
                collectCorrectionSubdivisionCandidates(
                        candles, pivots, parentStartPrice, parentEndPrice, candidates);
                collectComplexCorrectionSubdivisionCandidates(
                        candles, pivots, parentStartPrice, parentEndPrice, candidates);
                if (detectionRules.allowTriangles()
                        && java.util.Set.of("IV", "4", "B").contains(label)) {
                    collectTriangleSubdivisionCandidates(
                            candles, pivots, parentStartPrice, parentEndPrice, candidates);
                }
            }
        }
        List<SubdivisionCandidate> ranked = candidates.stream()
                .filter(candidate -> candidate.confidence() >= 60)
                .sorted(Comparator.comparingInt(SubdivisionCandidate::confidence).reversed()
                        .thenComparing(Comparator.comparingInt(
                                (SubdivisionCandidate candidate) -> candidate.pivots().getLast().index()
                                        - candidate.pivots().getFirst().index()).reversed()))
                .toList();
        var result = new ArrayList<ElliottSubdivision>();
        var retainedLabels = new java.util.HashSet<String>();
        // The first candidate of each key, in rank order; keys are built only up to the winner.
        var seenKeys = new java.util.HashSet<String>();
        for (var candidate : ranked) {
            if (!seenKeys.add(subdivisionKey(candidate))) continue;
            String candidateLabel = subdivisionLabel(candidate, label);
            if ("MOTIVE".equals(bestKind) && !candidateLabel.startsWith("Motive")
                    || "CORRECTIVE".equals(bestKind) && candidateLabel.startsWith("Motive")) continue;
            String retainedKey = "CATEGORIES".equals(bestKind)
                    ? (candidateLabel.startsWith("Motive") ? "MOTIVE" : "CORRECTIVE") : candidateLabel;
            if (bestPerLabel && retainedLabels.contains(retainedKey)) continue;
            var validated = validatedSubdivision(candles, candidate, label);
            if (validated != null) {
                result.add(validated); retainedLabels.add(retainedKey);
                // Confidence/span/encounter order already matches the caller's
                // max selector. Later alternatives cannot improve its winner.
                if (bestKind != null && (!bestKind.equals("CATEGORIES") || retainedLabels.size() == 2)) break;
            }
        }
        return List.copyOf(result);
    }

    private ElliottSubdivision validatedSubdivision(List<EnrichedCandle> candles,
                                                      SubdivisionCandidate candidate, String parentLabel) {
        String label = subdivisionLabel(candidate, parentLabel);
        List<ElliottWavePoint> points = subdivisionPoints(candles, candidate);
        // Non-leading structures cannot be rejected by assessGrammar: missing
        // inferred children are reported as unresolved, without changing rank.
        // Build that expensive drill-down only for retained winners. Leading
        // diagonals still need the full compatibility test before ranking.
        if (rankingOnly.get() && !label.toLowerCase(java.util.Locale.ROOT).contains("leading diagonal"))
            return new ElliottSubdivision(label, candidate.confidence(), true, points, candidate.evidence(), List.of());
        boolean ranking = rankingOnly.get();
        rankingOnly.set(false);
        GrammarAssessment assessment;
        try { assessment = assessGrammar(candles, label, points); }
        finally { rankingOnly.set(ranking); }
        if (!assessment.compatible()) return null;
        List<String> evidence = new ArrayList<>(candidate.evidence());
        evidence.add(assessment.description());
        return new ElliottSubdivision(label, candidate.confidence(), true, points,
                List.copyOf(evidence), List.of(), assessment.observedDepth(), assessment.unresolvedLegs());
    }

    /** Same bounded child-grammar check used for strict, historical and emitted counts. */
    public GrammarAssessment assessGrammar(List<EnrichedCandle> input, String structureLabel,
                                           List<ElliottWavePoint> points) {
        if (points == null || points.size() < 2) return new GrammarAssessment(false, 0, List.of("structure"));
        var grammarInput = grammarInput(input);
        List<EnrichedCandle> candles = grammarInput.candles();
        int depth = grammarDepth.get();
        if (depth >= 2) return new GrammarAssessment(true, 1,
                points.stream().skip(1).map(ElliottWavePoint::label).toList());
        String kind = structureLabel.toLowerCase(java.util.Locale.ROOT);
        List<String> unresolved = new ArrayList<>();
        int observed = 1;
        boolean leadingMotive = true, leadingCorrective = true;
        grammarDepth.set(depth + 1);
        try {
            for (int i = 1; i < points.size(); i++) {
                ElliottWavePoint from = points.get(i-1), to = points.get(i);
                if (from.timestamp() >= to.timestamp()) return new GrammarAssessment(false, observed, List.of(to.label()));
                String component = grammarLabel(to.label());
                boolean motive = java.util.Set.of("I", "III", "V", "1", "3", "5", "A", "C").contains(component);
                if (kind.contains("triangle") || kind.contains("ending diagonal")
                        || kind.contains("flat") && component.equals("A")) motive = false;
                String requested = motive ? (component.equals("III") || component.equals("3") ? "III" : "A")
                        : (component.equals("II") || component.equals("2") ? "II" : "B");
                var legKey = new GrammarLegKey(from, to, requested, depth);
                List<ElliottSubdivision> options = grammarInput.options().get(legKey);
                if (options == null) {
                    var window = (ValidatedCandleWindow) candles;
                    int end = window.lowerBound(to.timestamp());
                    List<EnrichedCandle> leg = window.subList(window.lowerBound(from.timestamp()),
                            end < window.size() && window.get(end).timestamp().equals(to.timestamp()) ? end + 1 : end);
                    if (leg.isEmpty() || leg.getFirst().timestamp() != from.timestamp()
                            || leg.getLast().timestamp() != to.timestamp()) {
                        return new GrammarAssessment(false, observed, List.of(to.label() + ": missing boundary candles"));
                    }
                    // Grammar uses the first compatible option in each category, never every geometry.
                    options = findStrictSubdivisions(leg, requested, from.price(), to.price(), true, "CATEGORIES");
                    grammarInput.options().put(legKey, options);
                }
                final boolean expectedMotive = motive;
                var matching = options.stream().filter(o -> expectedMotive == o.structureLabel().startsWith("Motive"))
                        .findFirst();
                if (kind.contains("leading diagonal") && motive) {
                    boolean hasMotive = options.stream().anyMatch(o -> o.structureLabel().startsWith("Motive"));
                    boolean hasCorrective = options.stream().anyMatch(o -> !o.structureLabel().startsWith("Motive"));
                    if (!options.isEmpty()) { leadingMotive &= hasMotive; leadingCorrective &= hasCorrective; }
                    if (matching.isEmpty() && hasCorrective) matching = options.stream()
                            .filter(o -> !o.structureLabel().startsWith("Motive")).findFirst();
                }
                if (matching.isEmpty()) {
                    // A different count at an inferred degree does not prove the requested child impossible.
                    // Keep the parent hypothesis, but never claim that this leg's grammar was established.
                    unresolved.add(to.label() + (options.isEmpty() ? "" : ": child degree/grammar unresolved"));
                } else {
                    ElliottSubdivision child = matching.get();
                    observed = Math.max(observed, 1 + child.observedDepth());
                    for (String path : child.unresolvedLegs()) unresolved.add(to.label() + "." + path);
                }
            }
        } finally {
            if (depth == 0) grammarDepth.remove(); else grammarDepth.set(depth);
        }
        return new GrammarAssessment(leadingMotive || leadingCorrective, observed, List.copyOf(unresolved));
    }

    /**
     * Standalone counts, including corrections that do not follow a detected impulse.
     * Legal parent positions remain explicit: endpoint geometry alone cannot establish context.
     */
    public List<ElliottPatternCandidate> findPatternCandidates(List<EnrichedCandle> input) {
        return findPatternCandidates(input, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    public List<ElliottPatternCandidate> findPatternCandidates(List<EnrichedCandle> input, long from, long to) {
        return withSubdivisionMemo(() -> PatternCandleIntegrity.enrichedSegments(input).stream()
                .flatMap(segment -> findSegmentPatternCandidates(segment, from, to).stream())
                .filter(candidate -> candidate.points().getLast().timestamp() >= from
                        && candidate.points().getFirst().timestamp() <= to).toList());
    }

    private List<ElliottPatternCandidate> findSegmentPatternCandidates(List<EnrichedCandle> input, long from, long to) {
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(input);
        if (candles.size() < 4) return List.of();
        Map<String, ElliottPatternCandidate> result = new LinkedHashMap<>();
        for (double sensitivity : detectionRules.pivotSensitivities()) {
            JobLeaseGuard.checkActive();
            List<Pivot> pivots = findPivots(candles, sensitivity);
            for (int size : new int[]{4, 6, 8, 10, 12, 14}) {
                for (int start = 0; start + size <= pivots.size(); start++) {
                    List<Pivot> sequence = pivots.subList(start, start + size);
                    Pivot first = sequence.getFirst(), last = sequence.getLast();
                    if (candles.get(last.index()).timestamp() < from || candles.get(first.index()).timestamp() > to) continue;
                    int confirmation = last.type() == PivotType.LOW
                            ? firstBullishReboundIndex(candles, last) : firstBearishRejectionIndex(candles, last);
                    if (confirmation < 0) continue;
                    List<EnrichedCandle> segment = candles.subList(first.index(), last.index() + 1);
                    List<Pivot> local = sequence.stream().map(p ->
                            new Pivot(p.index() - first.index(), p.type(), p.price())).toList();
                    List<SubdivisionCandidate> candidates = new ArrayList<>();
                    if (size == 4) collectCorrectionSubdivisionCandidates(segment, local,
                            first.price(), last.price(), candidates);
                    if (size == 6) {
                        collectStrictMotiveSubdivisionCandidates(segment, local, first.price(), last.price(), true, candidates);
                        if (detectionRules.allowTriangles()) collectTriangleSubdivisionCandidates(segment, local,
                                first.price(), last.price(), candidates);
                    }
                    if (size >= 8) collectComplexCorrectionSubdivisionCandidates(segment, local,
                            first.price(), last.price(), candidates);
                    for (SubdivisionCandidate c : candidates) {
                        List<ElliottWavePoint> points = subdivisionPoints(segment, c);
                        List<String> positions = switch(c.kind()) {
                            case DIAGONAL -> List.of("I or zigzag A: leading", "V or C: ending");
                            case TRIANGLE, BARRIER_TRIANGLE, EXPANDING_TRIANGLE -> List.of("IV", "B", "terminal combination component");
                            case MOTIVE -> List.of("I", "III", "V", "A", "C");
                            default -> List.of("II", "IV", "B", "corrective component");
                        };
                        ElliottPatternCandidate candidate = new ElliottPatternCandidate(c.kind().displayName,
                                last.price() > first.price() ? "RISING" : "FALLING", points,
                                candles.get(confirmation).timestamp(), c.confidence(), positions,
                                "OBSERVED_DEGREE_GEOMETRY", 1, points.stream().skip(1).map(ElliottWavePoint::label).toList(),
                                patternCandidateKey(c.kind(), points), c.evidence());
                        result.putIfAbsent(c.kind() + ":" + points, candidate);
                    }
                }
            }
        }
        return result.values().stream().sorted(Comparator.comparingLong(ElliottPatternCandidate::confirmationTimestamp)).toList();
    }

    /** Stable across viewport batches, so a chart link can locate the same count again. */
    private static String patternCandidateKey(SubdivisionKind kind, List<ElliottWavePoint> points) {
        return kind.name() + ":" + points.stream().map(point -> String.valueOf(point.timestamp()))
                .collect(java.util.stream.Collectors.joining("-"));
    }

    public record ElliottPatternCandidate(String structureLabel, String direction,
            List<ElliottWavePoint> points, long confirmationTimestamp, int qualityScore,
            List<String> legalParentPositions, String validationScope, int observedDepth,
            List<String> unresolvedLegs, String candidateKey, List<String> evidence) { }

    private String subdivisionLabel(SubdivisionCandidate candidate, String parentLabel) {
        if (candidate.kind() != SubdivisionKind.DIAGONAL) return candidate.kind().displayName;
        return java.util.Set.of("I", "1", "A").contains(parentLabel)
                ? "Motive leading diagonal 1-2-3-4-5"
                : "Motive ending diagonal 1-2-3-4-5";
    }

    private String grammarLabel(String parentLabel) {
        String normalized = parentLabel == null
                ? "" : parentLabel.trim().toUpperCase(java.util.Locale.ROOT);
        int separator = normalized.lastIndexOf('.');
        if (separator >= 0 && separator + 1 < normalized.length()) {
            normalized = normalized.substring(separator + 1);
        }
        if (normalized.equals("X") || normalized.matches("X[0-9]+")) return "B";
        return normalized;
    }

    /**
     * A memo of pure results several threads fill at once. A value is worked out once: a thread that needs one
     * another thread is working out waits for it (no lock is held meanwhile). Results only depend on smaller pieces
     * (a leg on the sub-legs inside it), so no two threads wait for each other; a thread that asks again for a value
     * it is itself working out works it out directly.
     */
    static final class SharedMemo<K, V> extends java.util.concurrent.ConcurrentHashMap<K, V> {
        private record Running<V>(Thread owner, java.util.concurrent.CompletableFuture<V> result) { }
        private final java.util.concurrent.ConcurrentHashMap<K, Running<V>> running = new java.util.concurrent.ConcurrentHashMap<>();

        SharedMemo(Map<K, V> initial) {
            if (initial != null) putAll(initial);
        }

        @Override
        public V computeIfAbsent(K key, java.util.function.Function<? super K, ? extends V> calculation) {
            V known = get(key);
            return known != null ? known : once(key, () -> calculation.apply(key));
        }

        V once(K key, java.util.function.Supplier<? extends V> calculation) {
            V known = get(key);
            if (known != null) return known;
            var mine = new Running<V>(Thread.currentThread(), new java.util.concurrent.CompletableFuture<>());
            var other = running.putIfAbsent(key, mine);
            if (other != null) {
                if (other.owner() != Thread.currentThread()) {
                    try {
                        V value = other.result().join();
                        if (value != null) return value;
                    } catch (java.util.concurrent.CompletionException | java.util.concurrent.CancellationException failed) {
                        // Worked out again below, so this thread reports the failure itself.
                    }
                }
                return calculation.get();
            }
            try {
                V value = get(key);
                if (value == null) {
                    value = calculation.get();
                    if (value != null) putIfAbsent(key, value);
                }
                mine.result().complete(value);
                return value;
            } catch (RuntimeException | Error failure) {
                mine.result().completeExceptionally(failure);
                throw failure;
            } finally {
                running.remove(key, mine);
            }
        }
    }

    boolean reuseCorrectionSuffixes() {
        return true;
    }

    ElliottSubdivision cachedStrictSubdivision(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            String label,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> cache) {
        var key = selectionKey("STRICT", label, candles, start, end);
        var known = cache.get(key);
        return known != null ? known.orElse(null) : selectedSubdivision(key, cache,
                () -> bestStrictSubdivision(candles, lowerDegreeCandles, start, end, label));
    }

    ElliottSubdivision cachedMotiveSubdivision(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            String label,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> cache) {
        var key = selectionKey("MOTIVE", label, candles, start, end);
        var known = cache.get(key);
        return known != null ? known.orElse(null) : selectedSubdivision(key, cache,
                () -> bestSubdivisionByMode(candles, lowerDegreeCandles, start, end, label, true, false));
    }

    ElliottSubdivision cachedCorrectiveSubdivision(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            String label,
            boolean triangleAllowed,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> cache) {
        var key = selectionKey("CORRECTIVE", triangleAllowed ? "B" : "II", candles, start, end);
        var known = cache.get(key);
        return known != null ? known.orElse(null) : selectedSubdivision(key, cache,
                () -> bestSubdivisionByMode(candles, lowerDegreeCandles, start, end, triangleAllowed ? "B" : "II", false, true));
    }

    private ElliottSubdivision bestSubdivisionByMode(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            String label,
            boolean motive,
            boolean corrective) {
        if (start == null || end == null || start.index() >= end.index()) return null;
        return findStrictSubdivisions(
                        subdivisionCandles(candles, lowerDegreeCandles, start, end),
                        label, start.price(), end.price(), true, motive ? "MOTIVE" : "CORRECTIVE").stream()
                .filter(option -> motive == option.structureLabel().startsWith("Motive")
                        || corrective && !option.structureLabel().startsWith("Motive"))
                .max(Comparator.comparingInt(ElliottSubdivision::confidence))
                .orElse(null);
    }

    ElliottSubdivision cachedWaveFourSubdivision(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            ElliottSubdivision waveTwo,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> cache) {
        var key = selectionKey("FOUR", waveTwo.structureLabel(), candles, start, end);
        var known = cache.get(key);
        return known != null ? known.orElse(null) : selectedSubdivision(key, cache,
                () -> bestWaveFourSubdivision(candles, lowerDegreeCandles, start, end, waveTwo));
    }

    /**
     * A selection's memo key. Callers look it up before building the calculation: these lookups run for every parent
     * hypothesis and nearly all of them find a result, so a hit allocates nothing but the key.
     */
    private SubdivisionSelectionKey selectionKey(String mode, String label, List<EnrichedCandle> candles, Pivot start, Pivot end) {
        return new SubdivisionSelectionKey(selectionMode(mode), label,
                candles.get(start.index()).timestamp(), start.price(), candles.get(end.index()).timestamp(), end.price());
    }

    private ElliottSubdivision selectedSubdivision(SubdivisionSelectionKey key,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> cache,
            java.util.function.Supplier<ElliottSubdivision> calculation) {
        return cache.computeIfAbsent(key, ignored -> java.util.Optional.ofNullable(calculation.get())).orElse(null);
    }

    private String selectionMode(String mode) {
        if (!rankingOnly.get()) return mode;
        // These keys are looked up for every parent hypothesis. Reuse the fixed
        // strings instead of allocating and hashing the same concatenation.
        return switch (mode) {
            case "STRICT" -> "RANK:STRICT";
            case "MOTIVE" -> "RANK:MOTIVE";
            case "CORRECTIVE" -> "RANK:CORRECTIVE";
            case "FOUR" -> "RANK:FOUR";
            default -> throw new IllegalArgumentException("Unknown subdivision mode: " + mode);
        };
    }

    private ElliottSubdivision bestStrictSubdivision(
            List<EnrichedCandle> candles, Pivot start, Pivot end, String label) {
        return bestStrictSubdivision(candles, List.of(), start, end, label);
    }

    private ElliottSubdivision bestStrictSubdivision(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            String label) {
        if (start == null || end == null || start.index() >= end.index()) return null;
        List<EnrichedCandle> leg = subdivisionCandles(
                candles, lowerDegreeCandles, start, end);
        return findStrictSubdivisions(leg, label, start.price(), end.price(), true, "ANY").stream()
                .max(Comparator.comparingInt(ElliottSubdivision::confidence))
                .orElse(null);
    }

    private ElliottSubdivision bestWaveFourSubdivision(
            List<EnrichedCandle> candles,
            Pivot start,
            Pivot end,
            ElliottSubdivision waveTwo) {
        return bestWaveFourSubdivision(candles, List.of(), start, end, waveTwo);
    }

    private ElliottSubdivision bestWaveFourSubdivision(
            List<EnrichedCandle> candles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end,
            ElliottSubdivision waveTwo) {
        if (start == null || end == null || start.index() >= end.index()) return null;
        List<ElliottSubdivision> options = findStrictSubdivisions(
                subdivisionCandles(candles, lowerDegreeCandles, start, end),
                "IV", start.price(), end.price(), true);
        ElliottSubdivision best = options.stream()
                .max(Comparator.comparingInt(option ->
                        option.confidence() + waveFourAlternationBonus(waveTwo, option)))
                .orElse(null);
        if (best == null) return null;
        int bonus = waveFourAlternationBonus(waveTwo, best);
        if (bonus == 0) return best;
        List<String> evidence = new ArrayList<>(best.evidence());
        evidence.add("Wave II/Wave IV alternation supports this corrective form (guideline, not a hard rule)." );
        return new ElliottSubdivision(
                best.structureLabel(), Math.min(100, best.confidence() + bonus), best.validated(),
                best.points(), List.copyOf(evidence), best.alternatives(), best.observedDepth(), best.unresolvedLegs());
    }

    private List<EnrichedCandle> subdivisionCandles(
            List<EnrichedCandle> parentCandles,
            List<EnrichedCandle> lowerDegreeCandles,
            Pivot start,
            Pivot end) {
        if (lowerDegreeCandles == null || lowerDegreeCandles.isEmpty()) {
            return parentCandles.subList(start.index(), end.index() + 1);
        }
        long startTimestamp = parentCandles.get(start.index()).timestamp();
        long endExclusive = end.index() + 1 < parentCandles.size()
                ? parentCandles.get(end.index() + 1).timestamp()
                : Long.MAX_VALUE;
        var children = ValidatedCandleWindow.latest(lowerDegreeCandles);
        return children.subList(children.lowerBound(startTimestamp), children.lowerBound(endExclusive));
    }

    private int waveFourAlternationBonus(ElliottSubdivision waveTwo, ElliottSubdivision waveFour) {
        if (waveTwo == null || waveFour == null) return 0;
        String two = waveTwo.structureLabel().toLowerCase(java.util.Locale.ROOT);
        String four = waveFour.structureLabel().toLowerCase(java.util.Locale.ROOT);
        boolean waveTwoSharp = two.contains("zigzag");
        boolean waveTwoSideways = two.contains("flat") || two.contains("combination")
                || two.contains("triangle");
        if (waveTwoSharp && (four.contains("triangle") || four.contains("flat")
                || four.contains("combination"))) return 12;
        if (waveTwoSideways && four.contains("zigzag")) return 8;
        return 0;
    }

    public java.util.Optional<DevelopingInvalidation> findActionaryStructureMismatch(
            List<EnrichedCandle> recentCandles,
            ElliottSignalStage currentStage,
            List<ElliottWavePoint> parentPoints) {
        if (recentCandles == null || parentPoints == null || parentPoints.size() < 3
                || currentStage != ElliottSignalStage.WAVE_II_END
                && currentStage != ElliottSignalStage.WAVE_IV_END) {
            return java.util.Optional.empty();
        }
        // Followers of the same count ask the same question within a check.
        return AnalysisComputationScope.memo(List.of("elliott-mismatch", settingsKey(), recentCandles, currentStage,
                List.copyOf(parentPoints)), () -> computeActionaryStructureMismatch(recentCandles, currentStage, parentPoints));
    }

    private java.util.Optional<DevelopingInvalidation> computeActionaryStructureMismatch(
            List<EnrichedCandle> recentCandles,
            ElliottSignalStage currentStage,
            List<ElliottWavePoint> parentPoints) {
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(recentCandles);
        ElliottWavePoint startPoint = parentPoints.getLast();
        int startIndex = indexAtTimestamp(candles, startPoint.timestamp());
        if (startIndex < 0) return java.util.Optional.empty();
        boolean bullish = parentPoints.get(1).price() > parentPoints.get(0).price();
        DevelopingInvalidation best = findCorrectionStructureMismatch(
                candles, currentStage, parentPoints, bullish).orElse(null);
        PivotType startType = bullish ? PivotType.LOW : PivotType.HIGH;
        PivotType endpointType = opposite(startType);
        Pivot start = new Pivot(startIndex, startType, startPoint.price());
        int waveOneSpan = Math.max(1,
                indexAtTimestamp(candles, parentPoints.get(1).timestamp())
                        - indexAtTimestamp(candles, parentPoints.get(0).timestamp()));
        int minimumComparableSpan = Math.max(3, waveOneSpan / 2);
        for (double sensitivity : detectionRules.pivotSensitivities()) {
            JobLeaseGuard.checkActive();
            for (Pivot endpoint : findPivots(candles, sensitivity)) {
                if (endpoint.type() != endpointType
                        || endpoint.index() - startIndex < minimumComparableSpan
                        || !(bullish ? endpoint.price() > start.price() : endpoint.price() < start.price())) {
                    continue;
                }
                if (currentStage == ElliottSignalStage.WAVE_II_END) {
                    double waveOnePrice = parentPoints.get(1).price();
                    if (bullish ? endpoint.price() <= waveOnePrice : endpoint.price() >= waveOnePrice) continue;
                }
                int confirmationIndex = endpoint.type() == PivotType.LOW
                        ? firstBullishReboundIndex(candles, endpoint)
                        : firstBearishRejectionIndex(candles, endpoint);
                if (!isTimelyConfirmation(endpoint, confirmationIndex)) continue;
                String motiveLabel = currentStage == ElliottSignalStage.WAVE_II_END ? "III" : "V";
                ElliottSubdivision motive = bestStrictSubdivision(candles, start, endpoint, motiveLabel);
                ElliottSubdivision corrective = bestStrictSubdivision(candles, start, endpoint, "II");
                if (motive != null || corrective == null) continue;
                String wave = currentStage == ElliottSignalStage.WAVE_II_END ? "Wave III" : "Wave V";
                DevelopingInvalidation mismatch = new DevelopingInvalidation(
                        candles.get(confirmationIndex).timestamp(), candles.get(confirmationIndex).close(),
                        wave + " resolved as " + corrective.structureLabel()
                                + " instead of a validated five-subwave motive structure.");
                if (best == null || mismatch.timestamp() < best.timestamp()) best = mismatch;
            }
        }
        return java.util.Optional.ofNullable(best);
    }

    private java.util.Optional<DevelopingInvalidation> findCorrectionStructureMismatch(
            List<EnrichedCandle> candles,
            ElliottSignalStage currentStage,
            List<ElliottWavePoint> parentPoints,
            boolean bullishParent) {
        int requiredPoints = currentStage == ElliottSignalStage.WAVE_II_END ? 3 : 5;
        if (parentPoints.size() < requiredPoints) return java.util.Optional.empty();
        ElliottWavePoint correctionStartPoint = parentPoints.get(parentPoints.size() - 2);
        ElliottWavePoint storedCorrectionEnd = parentPoints.getLast();
        int startIndex = indexAtTimestamp(candles, correctionStartPoint.timestamp());
        int storedEndIndex = indexAtTimestamp(candles, storedCorrectionEnd.timestamp());
        if (startIndex < 0 || storedEndIndex <= startIndex) return java.util.Optional.empty();

        boolean correctionRises = !bullishParent;
        PivotType startType = correctionRises ? PivotType.LOW : PivotType.HIGH;
        PivotType endpointType = opposite(startType);
        Pivot start = new Pivot(startIndex, startType, correctionStartPoint.price());
        DevelopingInvalidation best = null;
        String correctionLabel = currentStage == ElliottSignalStage.WAVE_II_END ? "II" : "IV";
        for (double sensitivity : detectionRules.pivotSensitivities()) {
            JobLeaseGuard.checkActive();
            for (Pivot endpoint : findPivots(candles, sensitivity)) {
                if (endpoint.type() != endpointType || endpoint.index() <= storedEndIndex
                        || !directedMove(start, endpoint, correctionRises)) continue;
                int confirmationIndex = endpoint.type() == PivotType.LOW
                        ? firstBullishReboundIndex(candles, endpoint)
                        : firstBearishRejectionIndex(candles, endpoint);
                if (!isTimelyConfirmation(endpoint, confirmationIndex)) continue;
                ElliottSubdivision motive = bestStrictSubdivision(candles, start, endpoint, "I");
                ElliottSubdivision corrective = bestStrictSubdivision(
                        candles, start, endpoint, correctionLabel);
                if (motive == null || corrective != null) continue;
                DevelopingInvalidation mismatch = new DevelopingInvalidation(
                        candles.get(confirmationIndex).timestamp(), candles.get(confirmationIndex).close(),
                        "Wave " + correctionLabel + " extended into " + motive.structureLabel()
                                + " instead of remaining a corrective structure.");
                if (best == null || mismatch.timestamp() < best.timestamp()) best = mismatch;
            }
        }
        return java.util.Optional.ofNullable(best);
    }

    List<ElliottWavePoint> parentPoints(List<EnrichedCandle> candles, List<Pivot> pivots) {
        List<ElliottWavePoint> points = new ArrayList<>();
        for (int index = 0; index < pivots.size(); index++) {
            Pivot pivot = pivots.get(index);
            points.add(new ElliottWavePoint(index == 0 ? "0" : parentLabel(index),
                    candles.get(pivot.index()).timestamp(), pivot.price(), pivot.type().name()));
        }
        return List.copyOf(points);
    }

    String parentLabel(int index) {
        return switch (index) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            case 6 -> "A";
            case 7 -> "B";
            case 8 -> "C";
            default -> Integer.toString(index);
        };
    }

    private java.util.Optional<ElliottSubdivision> bestEffortSubdivision(
            List<EnrichedCandle> candles,
            String parentLabel,
            boolean motiveExpected,
            boolean correctionExpected,
            double parentStartPrice,
            double parentEndPrice) {
        boolean motive = motiveExpected || !correctionExpected;
        PivotType startType = parentEndPrice > parentStartPrice ? PivotType.LOW : PivotType.HIGH;
        PivotType[] interiorTypes = motive
                ? alternatingInteriorTypes(startType, 4)
                : alternatingInteriorTypes(startType, 2);
        List<Integer> indexes = bestFitInteriorIndexes(
                candles, parentStartPrice, parentEndPrice, interiorTypes);
        if (indexes.size() != interiorTypes.length) {
            return java.util.Optional.empty();
        }
        List<Pivot> pivots = new ArrayList<>();
        pivots.add(new Pivot(0, startType, parentStartPrice));
        for (int index = 0; index < indexes.size(); index++) {
            int candleIndex = indexes.get(index);
            PivotType type = interiorTypes[index];
            EnrichedCandle candle = candles.get(candleIndex);
            pivots.add(new Pivot(candleIndex, type,
                    type == PivotType.HIGH ? candle.high() : candle.low()));
        }
        pivots.add(new Pivot(candles.size() - 1, opposite(startType), parentEndPrice));
        SubdivisionKind kind = motive ? SubdivisionKind.MOTIVE : SubdivisionKind.ZIGZAG;
        SubdivisionCandidate provisional = new SubdivisionCandidate(
                kind,
                45,
                List.copyOf(pivots),
                List.of(
                        motive
                                ? "Best-fit five-wave count shown because the strict impulse and diagonal rules did not produce a validated count."
                                : "Best-fit A-B-C count shown because the strict correction rules did not produce a validated count.",
                        "The dashed count is provisional and should be treated as an alternate interpretation, not a confirmed Elliott structure.",
                        "All selected turning points are chronological and remain inside Wave " + parentLabel + "."));
        return java.util.Optional.of(new ElliottSubdivision(
                motive ? "Provisional motive 1-2-3-4-5" : "Provisional corrective A-B-C",
                provisional.confidence(),
                false,
                subdivisionPoints(candles, provisional),
                provisional.evidence(),
                List.of()));
    }

    private List<Integer> bestFitInteriorIndexes(List<EnrichedCandle> candles,
                                                 double startPrice,
                                                 double endPrice,
                                                 PivotType[] interiorTypes) {
        int candleCount = candles.size();
        int interiorCount = interiorTypes.length;
        int gap = Math.max(1, (candleCount - 1) / 24);
        if (candleCount - 1 < (interiorCount + 1) * gap) {
            gap = 1;
        }
        double range = candles.stream()
                .mapToDouble(candle -> candle.high() - candle.low())
                .sum() / Math.max(1, candleCount);
        double fullRange = candles.stream().mapToDouble(EnrichedCandle::high).max().orElse(endPrice)
                - candles.stream().mapToDouble(EnrichedCandle::low).min().orElse(startPrice);
        double normalizer = Math.max(Math.max(range, fullRange), Math.abs(endPrice - startPrice) * 0.25);
        normalizer = Math.max(normalizer, 0.000001);

        double[][] scores = new double[interiorCount][candleCount];
        int[][] previous = new int[interiorCount][candleCount];
        for (int leg = 0; leg < interiorCount; leg++) {
            java.util.Arrays.fill(scores[leg], Double.NEGATIVE_INFINITY);
            java.util.Arrays.fill(previous[leg], -1);
        }
        for (int leg = 0; leg < interiorCount; leg++) {
            int minimumIndex = (leg + 1) * gap;
            int maximumIndex = candleCount - 1 - (interiorCount - leg) * gap;
            for (int index = minimumIndex; index <= maximumIndex; index++) {
                double price = pivotPrice(candles.get(index), interiorTypes[leg]);
                if (leg == 0) {
                    scores[leg][index] = directedLegScore(
                            startPrice, price, interiorTypes[leg], normalizer);
                    continue;
                }
                for (int prior = leg * gap; prior <= index - gap; prior++) {
                    if (!Double.isFinite(scores[leg - 1][prior])) continue;
                    double priorPrice = pivotPrice(candles.get(prior), interiorTypes[leg - 1]);
                    double candidate = scores[leg - 1][prior]
                            + directedLegScore(priorPrice, price, interiorTypes[leg], normalizer);
                    if (candidate > scores[leg][index]) {
                        scores[leg][index] = candidate;
                        previous[leg][index] = prior;
                    }
                }
            }
        }
        int lastLeg = interiorCount - 1;
        int bestIndex = -1;
        double bestScore = Double.NEGATIVE_INFINITY;
        PivotType endpointType = opposite(interiorTypes[interiorTypes.length - 1]);
        for (int index = interiorCount * gap; index <= candleCount - 1 - gap; index++) {
            if (!Double.isFinite(scores[lastLeg][index])) continue;
            double price = pivotPrice(candles.get(index), interiorTypes[lastLeg]);
            double score = scores[lastLeg][index]
                    + directedLegScore(price, endPrice, endpointType, normalizer);
            if (score > bestScore) {
                bestScore = score;
                bestIndex = index;
            }
        }
        if (bestIndex < 0) return List.of();
        int[] selected = new int[interiorCount];
        int current = bestIndex;
        for (int leg = lastLeg; leg >= 0; leg--) {
            selected[leg] = current;
            current = previous[leg][current];
        }
        return java.util.Arrays.stream(selected).boxed().toList();
    }

    private double pivotPrice(EnrichedCandle candle, PivotType type) {
        return type == PivotType.HIGH ? candle.high() : candle.low();
    }

    private double directedLegScore(double from, double to, PivotType endpointType, double normalizer) {
        double signedMove = endpointType == PivotType.HIGH ? to - from : from - to;
        return signedMove >= 0.0
                ? 1.0 + signedMove / normalizer * 2.0
                : -2.0 + signedMove / normalizer * 3.0;
    }
}
