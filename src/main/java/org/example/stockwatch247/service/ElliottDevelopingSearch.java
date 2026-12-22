package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.TradeSignal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Counts waves that are still forming: every starting point, the count each one leads to and how those rank.
 */
abstract class ElliottDevelopingSearch extends ElliottWaveScoring {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ElliottWaveDetectionService.class);
    private static final BoundedTtlCache<Object, List<DevelopingImpulse>> completedPrimaryScans = new BoundedTtlCache<>(16, 600);
    private static final BoundedTtlCache<Object, Map<String, DevelopingImpulse>> completedDevelopmentScans = new BoundedTtlCache<>(16, 600);
    private static final BoundedTtlCache<String, List<DevelopingObservation>> confluenceObservations = new BoundedTtlCache<>(512, 600);
    private static final BoundedTtlCache<String, Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>>>
            resumedSubdivisions = new BoundedTtlCache<>(4, 3600);
    private final ThreadLocal<java.util.function.Consumer<DevelopingObservation>> observationSink = new ThreadLocal<>();
    private final ThreadLocal<ObservationDelta> observationDelta = new ThreadLocal<>();

    ElliottDevelopingSearch(int presentSignalLookbackCandles, ScoringModel scoringModel, DetectionRules detectionRules) {
        super(presentSignalLookbackCandles, scoringModel, detectionRules);
    }

    private record Seed(Pivot origin, Pivot one) { }

    private record ObservationDelta(int earliestEndpoint, long previousTimestamp,
                                    Map<Pivot, PivotSupport> previousSupport, java.util.Set<Seed> previousSeeds) {
        boolean contains(DevelopingImpulse candidate, List<Pivot> path) {
            return candidate.confirmationTimestamp() <= previousTimestamp
                    && previousSeeds.contains(new Seed(path.get(0), path.get(1)))
                    && !sharedScales(path, previousSupport).isEmpty();
        }
    }

    private static final class DevelopingHypotheses {
        final boolean primaryOnly;
        int pathCount;
        final Map<String, RankedDevelopingImpulse> paths = new LinkedHashMap<>();
        RankedDevelopingImpulse best;
        List<Pivot> bestParent;
        DevelopingHypotheses(boolean primaryOnly) { this.primaryOnly = primaryOnly; }
    }

    /**
     * Finds the best current parent-degree impulse count from Wave II onward.
     * Every completed parent leg must have a validated lower-degree structure;
     * provisional best-fit drill-down counts are deliberately excluded.
     */
    public List<DevelopingImpulse> findDevelopingImpulses(List<EnrichedCandle> recentCandles) {
        return findDevelopingImpulses(recentCandles, null);
    }

    /**
     * Finds developing parent counts while validating every completed parent leg on the
     * supplied next-lower timeframe. The parent series still owns 0/I/II/III/IV/V; the
     * child series is used only for subdivision grammar inside those boundaries.
     */
    public List<DevelopingImpulse> findDevelopingImpulses(
            List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles) {
        return findDevelopingImpulses(recentCandles, lowerDegreeCandles, sharedScanContext());
    }

    /**
     * The leg context the scans of one symbol job share (a new one outside a job). Counts as of neighbouring
     * candles reuse the lower-degree validation of the legs they have in common, in either order.
     */
    public DevelopingScanContext sharedScanContext() {
        return AnalysisComputationScope.memo(
                List.of("elliott-leg-context", detectionRules, scoringModel, presentSignalLookbackCandles),
                DevelopingScanContext::new);
    }

    /**
     * Historical scanners may retain the context across adjacent as-of windows. Completed
     * leg boundaries are immutable, so their lower-degree validation can be reused without
     * changing confirmation timing or exposing future candles.
     */
    public List<DevelopingImpulse> findDevelopingImpulses(
            List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles,
            DevelopingScanContext scanContext) {
        Object key = List.of("elliott-primary", detectionRules, scoringModel, presentSignalLookbackCandles, reuseCorrectionSuffixes(),
                recentCandles == null ? List.of() : new ArrayList<>(recentCandles),
                lowerDegreeCandles == null ? List.of() : new ArrayList<>(lowerDegreeCandles));
        return AnalysisComputationScope.memo(key, () -> {
            var work = AnalysisWork.current();
            if (work != null) return checkpointedPrimaryScan(key, work, recentCandles, lowerDegreeCandles, scanContext);
            java.util.function.Supplier<List<DevelopingImpulse>> scan =
                    () -> primaryScan(recentCandles, lowerDegreeCandles, scanContext);
            if (recentCandles != null && recentCandles.size() > 2000
                    || lowerDegreeCandles != null && lowerDegreeCandles.size() > 12000) return scan.get();
            // Computed once across threads: a check and a page asking for the same count share one scan.
            return completedPrimaryScans.getOrCompute(key, scan, results -> results.size() <= 1000);
        });
    }

    /**
     * What the primary count shows for the given developments (each named by its origin and Wave I), exactly as the
     * full count would, by development key: each starting point owns its developments, so only theirs are extended.
     * A development the full count has nothing for is absent.
     */
    public Map<String, DevelopingImpulse> findDevelopments(List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles, java.util.Set<String> developmentKeys) {
        return findDevelopments(recentCandles, lowerDegreeCandles, developmentKeys, sharedScanContext());
    }

    /** As above, reusing the legs {@code scanContext} has validated (a neighbouring candle's count, say). */
    public Map<String, DevelopingImpulse> findDevelopments(List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles, java.util.Set<String> developmentKeys, DevelopingScanContext scanContext) {
        if (developmentKeys.isEmpty()) return Map.of();
        if (AnalysisWork.current() != null) {
            // Checkpointed scans file their state under the whole count, so they count everything.
            return byDevelopment(findDevelopingImpulses(recentCandles, lowerDegreeCandles), developmentKeys);
        }
        var wanted = java.util.Set.copyOf(developmentKeys);
        Object key = List.of("elliott-developments", detectionRules, scoringModel, presentSignalLookbackCandles,
                reuseCorrectionSuffixes(), recentCandles == null ? List.of() : new ArrayList<>(recentCandles),
                lowerDegreeCandles == null ? List.of() : new ArrayList<>(lowerDegreeCandles), wanted);
        return AnalysisComputationScope.memo(key, () -> {
            java.util.function.Supplier<Map<String, DevelopingImpulse>> scan = () -> {
                CheckTimings.count("Elliott development scans");
                return byDevelopment(withSubdivisionMemo(() -> computeDevelopingImpulseHypotheses(
                        recentCandles, lowerDegreeCandles, scanContext, true, wanted)), wanted);
            };
            if (recentCandles != null && recentCandles.size() > 2000
                    || lowerDegreeCandles != null && lowerDegreeCandles.size() > 12000) return scan.get();
            // Computed once across threads, as the primary scans are: a check starts it ahead on the pool.
            return completedDevelopmentScans.getOrCompute(key, scan);
        });
    }

    private static Map<String, DevelopingImpulse> byDevelopment(List<DevelopingImpulse> found, java.util.Set<String> wanted) {
        Map<String, DevelopingImpulse> byKey = new LinkedHashMap<>();
        for (DevelopingImpulse candidate : found) {
            if (wanted.contains(candidate.developmentKey())) byKey.putIfAbsent(candidate.developmentKey(), candidate);
        }
        return java.util.Collections.unmodifiableMap(byKey);
    }

    /** The primary count itself, without the shared cache (package-private for ElliottParallelSeedsTest). */
    List<DevelopingImpulse> primaryScan(List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles, DevelopingScanContext scanContext) {
        CheckTimings.count("Elliott scans");
        return withSubdivisionMemo(() -> computeDevelopingImpulseHypotheses(
                recentCandles, lowerDegreeCandles, scanContext, true)).stream()
                .sorted(Comparator.comparingLong(DevelopingImpulse::confirmationTimestamp)
                        .thenComparingInt(candidate -> candidate.stage().progressionOrder()))
                .toList();
    }

    /** A scan inside checkpointed work: its result is read from and written to the checkpoint store. */
    private List<DevelopingImpulse> checkpointedPrimaryScan(Object key, AnalysisWork work, List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles, DevelopingScanContext scanContext) {
        long now = java.time.Instant.now().getEpochSecond();
        String durableKey = AnalysisWork.key(List.of("ELLIOTT_COMPLETED_V1", key));
        var reused = work.runsContinuously() ? completedPrimaryScans.get(key, now) : null;
        if (reused != null) {
            work.store.write(durableKey, new CompletedScan(reused), 1);
            return reused;
        }
        CompletedScan completed = work.store.read(durableKey, CompletedScan.class);
        if (completed != null) return completed.results();
        var results = primaryScan(recentCandles, lowerDegreeCandles, scanContext);
        work.store.write(durableKey, new CompletedScan(results), 1);
        if (results.size() <= 1000 && (recentCandles == null || recentCandles.size() <= 2000)
                && (lowerDegreeCandles == null || lowerDegreeCandles.size() <= 12000)) {
            completedPrimaryScans.put(key, results, now);
        }
        return results;
    }

    private record CompletedScan(List<DevelopingImpulse> results) { }

    private DevelopingImpulse withHypothesisEvidence(DevelopingImpulse primary, int hypothesisCount) {
        List<String> evidence = new ArrayList<>(primary.evidence());
        evidence.add(hypothesisCount == 1
                ? "One parent-degree hypothesis satisfies the implemented observed-geometry rules; unresolved child legs remain explicit."
                : hypothesisCount + " admissible parent-degree counts remain; this is the highest-ranked scale-coherent count.");
        return new DevelopingImpulse(
                primary.developmentKey(), primary.direction(), primary.stage(), primary.pattern(),
                primary.expectedMove(), primary.confirmationTimestamp(), primary.confirmationClose(),
                primary.endpointPrice(), primary.stopLossPrice(), primary.targetPrice(),
                primary.forecastLabel(), primary.correctionType(), primary.confidenceScore(),
                primary.points(), List.copyOf(evidence), primary.completedStructure());
    }

    /**
     * Returns the admissible parent-degree counts retained for each developing
     * cycle, ordered with the primary count first. Keeping alternatives is
     * essential while corrective structures are still unfolding: several
     * counts can satisfy the observed-degree rules until later price action resolves
     * their degree.
     */
    public List<DevelopingImpulse> findDevelopingImpulseHypotheses(List<EnrichedCandle> recentCandles) {
        return findDevelopingImpulseHypotheses(recentCandles, null);
    }

    /** Confluence needs geometry and availability, not a trade preview for every alternative. */
    List<DevelopingObservation> findDevelopingObservations(List<EnrichedCandle> candles) {
        List<DevelopingObservation> observations = new ArrayList<>();
        forEachDevelopingObservation(candles, observations::add);
        return List.copyOf(observations);
    }

    /** Enumerate all observable paths without retaining/ranking their full result graphs. */
    void forEachDevelopingObservation(List<EnrichedCandle> candles,
                                     java.util.function.Consumer<DevelopingObservation> sink) {
        forEachDevelopingObservation(candles, new DevelopingScanContext(), sink);
    }

    void forEachDevelopingObservation(List<EnrichedCandle> candles, DevelopingScanContext context,
                                     java.util.function.Consumer<DevelopingObservation> sink) {
        var previous = observationSink.get();
        observationSink.set(java.util.Objects.requireNonNull(sink));
        try {
            withSubdivisionMemo(() -> computeDevelopingImpulseHypotheses(
                    candles, null, context, false));
        } finally {
            if (previous == null) observationSink.remove(); else observationSink.set(previous);
        }
    }

    /** Exact adjacent-prefix difference without storing millions of unchanged paths. */
    void forEachNewDevelopingObservation(List<EnrichedCandle> input, List<EnrichedCandle> preceding,
                                         DevelopingScanContext context,
                                         java.util.function.Consumer<DevelopingObservation> sink) {
        var current = ValidatedCandleWindow.latest(input);
        var previous = ValidatedCandleWindow.latest(preceding);
        if (current.equals(previous) || current.size() < detectionRules.minimumCandles()) return;
        if (previous.isEmpty() || current.size() != previous.size() + 1
                || !current.subList(0, previous.size()).equals(previous)) {
            var old = new java.util.HashSet<ObservationIdentity>();
            forEachDevelopingObservation(previous, candidate -> old.add(new ObservationIdentity(candidate.pattern(), candidate.points())));
            forEachDevelopingObservation(current, context, candidate -> {
                if (!old.contains(new ObservationIdentity(candidate.pattern(), candidate.points()))) sink.accept(candidate);
            });
            return;
        }
        withSubdivisionMemo(() -> {
            var oldSets = findDevelopmentPivotSets(previous);
            var oldSupport = pivotSupport(oldSets);
            var oldSeeds = new java.util.HashSet<Seed>();
            for (var set : oldSets) for (int i = 0; i + 1 < set.pivots().size(); i++) {
                oldSeeds.add(new Seed(set.pivots().get(i), set.pivots().get(i + 1)));
            }
            var newSets = findDevelopmentPivotSets(current);
            var newSupport = pivotSupport(newSets);
            int earliest = Integer.MAX_VALUE;
            for (var entry : newSupport.entrySet()) {
                var old = oldSupport.get(entry.getKey());
                Pivot pivot = entry.getKey();
                int confirmation = pivot.type() == PivotType.LOW ? firstBullishReboundIndex(current, pivot)
                        : firstBearishRejectionIndex(current, pivot);
                if (old == null || !old.scaleRanks().equals(entry.getValue().scaleRanks())
                        || confirmation == current.size() - 1 && isTimelyConfirmation(pivot, confirmation)) {
                    earliest = Math.min(earliest, pivot.index());
                }
            }
            for (var set : newSets) for (int i = 0; i + 1 < set.pivots().size(); i++) {
                if (!oldSeeds.contains(new Seed(set.pivots().get(i), set.pivots().get(i + 1)))) {
                    earliest = Math.min(earliest, set.pivots().get(i).index());
                }
            }
            if (earliest == Integer.MAX_VALUE) return null;
            var saved = observationDelta.get();
            observationDelta.set(new ObservationDelta(earliest, previous.getLast().timestamp(), oldSupport, oldSeeds));
            try { forEachDevelopingObservation(current, context, sink); }
            finally { if (saved == null) observationDelta.remove(); else observationDelta.set(saved); }
            return null;
        });
    }

    private record ObservationIdentity(CandlePattern pattern, List<ElliottWavePoint> points) { }

    private Map<Pivot, PivotSupport> pivotSupport(List<DevelopmentPivotSet> sets) {
        Map<Pivot, PivotSupport> result = new LinkedHashMap<>();
        for (var set : sets) for (var pivot : set.pivots()) {
            result.computeIfAbsent(pivot, ignored -> new PivotSupport(pivot, new java.util.TreeSet<>()))
                    .scaleRanks().add(set.scaleRank());
        }
        return result;
    }

    public List<DevelopingImpulse> findDevelopingImpulseHypotheses(
            List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles) {
        return findDevelopingImpulseHypotheses(
                recentCandles, lowerDegreeCandles, new DevelopingScanContext());
    }

    public List<DevelopingImpulse> findDevelopingImpulseHypotheses(
            List<EnrichedCandle> recentCandles,
            List<EnrichedCandle> lowerDegreeCandles,
            DevelopingScanContext scanContext) {
        return withSubdivisionMemo(() -> computeDevelopingImpulseHypotheses(recentCandles, lowerDegreeCandles, scanContext, false));
    }

    private List<DevelopingImpulse> computeDevelopingImpulseHypotheses(
            List<EnrichedCandle> recentCandles, List<EnrichedCandle> lowerDegreeCandles, DevelopingScanContext scanContext,
            boolean primaryOnly) {
        return computeDevelopingImpulseHypotheses(recentCandles, lowerDegreeCandles, scanContext, primaryOnly, null);
    }

    private List<DevelopingImpulse> computeDevelopingImpulseHypotheses(
            List<EnrichedCandle> recentCandles, List<EnrichedCandle> lowerDegreeCandles, DevelopingScanContext scanContext,
            boolean primaryOnly, java.util.Set<String> requiredDevelopmentKeys) {
        if (recentCandles == null || recentCandles.size() < detectionRules.minimumCandles()) {
            return List.of();
        }
        DevelopingScanContext context = scanContext == null
                ? new DevelopingScanContext() : scanContext;
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(recentCandles);
        if (candles.size() < detectionRules.minimumCandles()) return List.of();
        // Reserve the shared parent input before recursive child inputs fill the memo.
        grammarInput(candles);
        List<EnrichedCandle> childCandles = lowerDegreeCandles == null
                ? List.of()
                : ValidatedCandleWindow.latest(lowerDegreeCandles);

        context.prepare(candles, childCandles, detectionRules);
        Map<String, DevelopingHypotheses> hypothesesByDevelopment = new LinkedHashMap<>();
        List<DevelopmentPivotSet> pivotSets = findDevelopmentPivotSets(candles);
        Map<Pivot, PivotSupport> supportByPivot = new LinkedHashMap<>();
        for (DevelopmentPivotSet pivotSet : pivotSets) {
            for (Pivot pivot : pivotSet.pivots()) {
                Pivot key = pivot;
                PivotSupport support = supportByPivot.computeIfAbsent(
                        key, ignored -> new PivotSupport(pivot, new java.util.TreeSet<>()));
                support.scaleRanks().add(pivotSet.scaleRank());
            }
        }
        List<Pivot> allPivots = supportByPivot.values().stream()
                .map(PivotSupport::pivot).sorted(Comparator.comparingInt(Pivot::index)).toList();
        PivotExpansionIndex expansion = new PivotExpansionIndex(allPivots, supportByPivot);
        long searchStarted = System.nanoTime();
        String checkpointScan = AnalysisWork.current() == null ? null : AnalysisWork.key(List.of(
                "ELLIOTT_CHECKPOINT_V2", candles, childCandles, detectionRules, scoringModel,
                presentSignalLookbackCandles, primaryOnly, reuseCorrectionSuffixes(),
                confluenceCheckpoint.get() == null ? "primary" : confluenceCheckpoint.get()));
        java.util.Set<String> seededPairs = new java.util.HashSet<>();
        Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisionCache =
                context.subdivisionCache;
        if (checkpointScan != null && !AnalysisWork.current().runsContinuously()) {
            synchronized (resumedSubdivisions) {
                long now = java.time.Instant.now().getEpochSecond();
                subdivisionCache = resumedSubdivisions.get(checkpointScan, now);
                if (subdivisionCache == null) {
                    subdivisionCache = java.util.Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
                        @Override protected boolean removeEldestEntry(Map.Entry<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> entry) {
                            return size() > 8192;
                        }
                    });
                    resumedSubdivisions.put(checkpointScan, subdivisionCache, now);
                }
            }
        }
        boolean priorRanking = rankingOnly.get();
        rankingOnly.set(primaryOnly || observationSink.get() != null);
        try {
        List<List<Pivot>> seeds = new ArrayList<>();
        for (DevelopmentPivotSet pivotSet : pivotSets) {
            List<Pivot> pivots = pivotSet.pivots();
            for (int index = 0; index + 1 < pivots.size(); index++) {
                Pivot origin = pivots.get(index);
                Pivot waveOne = pivots.get(index + 1);
                String pairKey = origin.type() + ":" + origin.index() + ':' + waveOne.index();
                if (!seededPairs.add(pairKey)) continue;
                if (requiredDevelopmentKeys != null && !requiredDevelopmentKeys.contains(
                        (origin.type() == PivotType.LOW ? "BULLISH" : "BEARISH") + ':'
                                + candles.get(origin.index()).timestamp() + ':' + candles.get(waveOne.index()).timestamp())) continue;
                seeds.add(List.of(origin, waveOne));
            }
        }
        var executor = seedExecutor;
        // A count of a few chosen developments is spread even over a handful of starting points: they are the ones
        // still alive, each a deep search, so each gets a thread of its own.
        boolean chosen = requiredDevelopmentKeys != null;
        int helpers = executor == null ? 0
                : Math.min(seedHelpers.getAsInt(), chosen ? seeds.size() - 1 : seeds.size() / 2);
        if (helpers > 0 && primaryOnly && observationSink.get() == null && observationDelta.get() == null
                && checkpointScan == null && seeds.size() >= (chosen ? 2 : PARALLEL_SEEDS)) {
            extendSeedsInParallel(executor, helpers, candles, seeds, allPivots, supportByPivot, hypothesesByDevelopment, childCandles,
                    subdivisionCache);
        } else {
            for (List<Pivot> seed : seeds) {
                extendDevelopingImpulse(candles, new ArrayList<>(seed), allPivots,
                        supportByPivot, hypothesesByDevelopment, childCandles, subdivisionCache, primaryOnly, checkpointScan, expansion);
            }
        }
        } finally { rankingOnly.set(priorRanking); }
        log.debug("Elliott search primary={} bars={} prefixes={} correctionPrefixes={} correctionStates={} suffixReuses={} searchMs={}",
                primaryOnly, candles.size(), expansion.prefixes, expansion.correctionPrefixes,
                expansion.corrections.size() + expansion.observationCorrections.size(), expansion.suffixReuses,
                (System.nanoTime() - searchStarted) / 1_000_000);
        final var materializationCache = subdivisionCache;
        if (primaryOnly) return hypothesesByDevelopment.values().stream()
                .sorted((left, right) -> rankedDevelopingComparator().compare(left.best, right.best))
                .map(group -> withHypothesisEvidence(developingImpulse(candles, group.bestParent, 0,
                        childCandles, materializationCache, false, true).orElseThrow(), group.pathCount)).toList();
        return hypothesesByDevelopment.values().stream()
                .flatMap(group -> group.paths.values().stream())
                .sorted(rankedDevelopingComparator())
                .map(RankedDevelopingImpulse::candidate)
                .toList();
    }

    /** Threads a count's starting points are spread over (see {@link #runSeedsOn}); null: the calling thread only. */
    private static volatile java.util.concurrent.Executor seedExecutor;

    /** Fewer starting points than this are not worth handing out. */
    private static final int PARALLEL_SEEDS = 16;

    /** How many helper threads one count may use now; by default all but one of the machine's. */
    private static volatile java.util.function.IntSupplier seedHelpers = () -> Runtime.getRuntime().availableProcessors() - 1;

    /** Lets primary counts spread their starting points over {@code executor} (the analysis pool). */
    static void runSeedsOn(java.util.concurrent.Executor executor) {
        seedExecutor = executor;
    }

    /**
     * Lets primary counts spread over {@code executor}, each with as many helpers as {@code helpers} allows at the
     * time (the analysis pool shares its threads among the checks running).
     */
    static void runSeedsOn(java.util.concurrent.Executor executor, java.util.function.IntSupplier helpers) {
        seedHelpers = helpers;
        seedExecutor = executor;
    }

    static java.util.concurrent.Executor seedsRunOn() {
        return seedExecutor;
    }

    /** Stops spreading starting points over {@code executor}, if it is still the one in use. */
    static synchronized void stopRunningSeedsOn(java.util.concurrent.Executor executor) {
        if (seedExecutor == executor) seedExecutor = null;
    }

    /**
     * Extends a primary count's starting points (0/I seeds) on several threads: this one and helpers from
     * {@code executor} take the next seed until none is left. Seeds are independent: each owns its development keys
     * and fills its own groups, which are merged in seed order afterwards, exactly as one thread would have added
     * them, so ranking and tie-breaking are unchanged. All threads share the validated legs and the pure memos of one count (sub-wave
     * searches, pivot scans, leg boundaries), so each is worked out once for all of them, as on one thread; the
     * rest of a thread's memos are its own. A helper the pool starts after the seeds are gone does nothing, and this
     * thread never waits for one that has not started, so a busy pool cannot hold it up.
     */
    private void extendSeedsInParallel(java.util.concurrent.Executor executor, int helpers, List<EnrichedCandle> candles,
            List<List<Pivot>> seeds, List<Pivot> allPivots, Map<Pivot, PivotSupport> support,
            Map<String, DevelopingHypotheses> combined, List<EnrichedCandle> children,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> shared) {
        var groupsBySeed = new java.util.concurrent.atomic.AtomicReferenceArray<Map<String, DevelopingHypotheses>>(seeds.size());
        var nextSeed = new java.util.concurrent.atomic.AtomicInteger();
        var legs = new SharedMemo<>(shared);
        var callerMemos = new CountMemos(subdivisionMemo.get(), pivotScans.get(), boundaryPivots.get());
        var memos = new CountMemos(new SharedMemo<>(callerMemos.subdivisions()), new SharedMemo<>(callerMemos.pivots()),
                new SharedMemo<>(callerMemos.boundaries()));
        var session = new SeedSession();
        Runnable takeSeeds = () -> {
            var expansion = new PivotExpansionIndex(allPivots, support);
            for (int seed; (seed = nextSeed.getAndIncrement()) < seeds.size(); ) {
                Map<String, DevelopingHypotheses> groups = new LinkedHashMap<>();
                extendDevelopingImpulse(candles, new ArrayList<>(seeds.get(seed)), allPivots, support, groups, children,
                        legs, true, null, expansion);
                groupsBySeed.set(seed, groups);
            }
        };
        Runnable helper = () -> {
            if (!session.join()) return;
            try {
                withSubdivisionMemo(() -> {
                    boolean prior = rankingOnly.get();
                    rankingOnly.set(true);
                    memos.install(this);
                    try {
                        grammarInput(candles);
                        takeSeeds.run();
                    } finally {
                        rankingOnly.set(prior);
                    }
                    return null;
                });
            } catch (RuntimeException failure) {
                // The seed it was on is extended again below, on the calling thread.
            } finally {
                session.leave();
            }
        };
        try {
            for (int started = 0; started < helpers; started++) executor.execute(helper);
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            // The pool is shutting down: the remaining seeds run here.
        }
        memos.install(this);
        try {
            takeSeeds.run();
        } finally {
            // If this thread stopped early (the check cancelled the count), the helpers take no further seeds.
            nextSeed.set(seeds.size());
            session.closeAndAwait();
            callerMemos.install(this);
            callerMemos.add(memos);
        }
        legs.forEach(shared::putIfAbsent);
        for (int seed = 0; seed < seeds.size(); seed++) {
            Map<String, DevelopingHypotheses> groups = groupsBySeed.get(seed);
            if (groups == null) {
                groups = new LinkedHashMap<>();
                extendDevelopingImpulse(candles, new ArrayList<>(seeds.get(seed)), allPivots, support, groups, children,
                        shared, true, null, new PivotExpansionIndex(allPivots, support));
            }
            combined.putAll(groups);
        }
    }

    /** The pure memos of one count, as a parallel count's threads share them. */
    private record CountMemos(Map<SubdivisionMemoKey, List<ElliottSubdivision>> subdivisions,
                              Map<PivotScanKey, List<Pivot>> pivots, Map<BoundaryKey, java.util.Optional<Pivot>> boundaries) {
        void install(ElliottDevelopingSearch detector) {
            detector.subdivisionMemo.set(subdivisions);
            detector.pivotScans.set(pivots);
            detector.boundaryPivots.set(boundaries);
        }

        /** Keeps what {@code shared} worked out for this thread's later use. */
        void add(CountMemos shared) {
            if (subdivisions != null) shared.subdivisions().forEach(subdivisions::putIfAbsent);
            if (pivots != null) shared.pivots().forEach(pivots::putIfAbsent);
            if (boundaries != null) shared.boundaries().forEach(boundaries::putIfAbsent);
        }
    }

    /** Helpers taking part in one parallel count; after it closes, a helper that starts late does nothing. */
    private static final class SeedSession {
        private int active;
        private boolean closed;

        synchronized boolean join() {
            if (closed) return false;
            active++;
            return true;
        }

        synchronized void leave() {
            active--;
            notifyAll();
        }

        /** Waits, even when interrupted, for the helpers that joined: they read state that is merged next. */
        synchronized void closeAndAwait() {
            closed = true;
            boolean interrupted = false;
            while (active > 0) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private final ThreadLocal<String> confluenceCheckpoint = new ThreadLocal<>();

    List<DevelopingObservation> newConfluenceObservations(List<EnrichedCandle> current,
            List<EnrichedCandle> previous, DevelopingScanContext context) {
        return newConfluenceObservations(current, previous, context, AnalysisWork.key(List.of(current, previous)));
    }

    /**
     * As above, with {@code inputKey} naming the two prefixes exactly (a caller that cuts both from one candle list
     * names them by that list and their ends, instead of spelling out every candle of both).
     */
    List<DevelopingObservation> newConfluenceObservations(List<EnrichedCandle> current,
            List<EnrichedCandle> previous, DevelopingScanContext context, String inputKey) {
        String observationKey = AnalysisWork.key(List.of(inputKey, detectionRules, scoringModel,
                presentSignalLookbackCandles, reuseCorrectionSuffixes()));
        var work = AnalysisWork.current();
        // Computed once across threads, as the primary scans are.
        if (work == null) return confluenceObservations.getOrCompute(observationKey,
                () -> computeConfluenceObservations(current, previous, context, inputKey));
        long now = java.time.Instant.now().getEpochSecond();
        String durableKey = AnalysisWork.key(List.of("ELLIOTT_CONFLUENCE_RESULT_V1", observationKey));
        var reused = work.runsContinuously() ? confluenceObservations.get(observationKey, now) : null;
        if (reused != null) {
            work.store.write(durableKey, new CompletedObservations(reused), 1);
            return reused;
        }
        CompletedObservations completed = work.store.read(durableKey, CompletedObservations.class);
        if (completed != null) {
            confluenceObservations.put(observationKey, completed.observations(), now);
            return completed.observations();
        }
        var observations = computeConfluenceObservations(current, previous, context, inputKey);
        work.store.write(durableKey, new CompletedObservations(observations), 1);
        confluenceObservations.put(observationKey, observations, now);
        return observations;
    }

    private List<DevelopingObservation> computeConfluenceObservations(List<EnrichedCandle> current,
            List<EnrichedCandle> previous, DevelopingScanContext context, String inputKey) {
        String saved = confluenceCheckpoint.get();
        boolean append = previous.isEmpty() || current.size() == previous.size() + 1
                && current.subList(0, previous.size()).equals(previous);
        if (append) confluenceCheckpoint.set(inputKey);
        else confluenceCheckpoint.remove(); // Full geometry difference is required for corrections/rewinds.
        try {
            Map<String, DevelopingObservation> result = new LinkedHashMap<>();
            forEachNewDevelopingObservation(current, previous, context,
                    candidate -> result.putIfAbsent(candidate.pattern() + ":" + candidate.expectedMove(), candidate));
            return List.copyOf(result.values());
        } finally { if (saved == null) confluenceCheckpoint.remove(); else confluenceCheckpoint.set(saved); }
    }

    private record HypothesisCheckpoint(String key, int count, RankedDevelopingImpulse best, List<Pivot> parent) { }

    private record ScanCheckpoint(List<List<Pivot>> pending, List<HypothesisCheckpoint> hypotheses,
                                  List<DevelopingObservation> observations, long visited) { }

    private void extendDevelopingImpulse(List<EnrichedCandle> candles, List<Pivot> initial,
            List<Pivot> allPivots, Map<Pivot, PivotSupport> support,
            Map<String, DevelopingHypotheses> combined, List<EnrichedCandle> children,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisions,
            boolean primaryOnly, String scanKey, PivotExpansionIndex expansion) {
        var work = AnalysisWork.current();
        boolean compact = confluenceCheckpoint.get() != null && observationSink.get() != null;
        boolean durable = work != null && (primaryOnly || compact);
        String key = durable ? AnalysisWork.key(List.of(scanKey, initial)) : null;
        ScanCheckpoint checkpoint = durable ? work.store.read(key, ScanCheckpoint.class) : null;
        var pending = new java.util.ArrayDeque<List<Pivot>>();
        Map<String, DevelopingHypotheses> groups = new LinkedHashMap<>();
        Map<String, DevelopingObservation> observations = new LinkedHashMap<>();
        long visited = checkpoint == null ? 0 : checkpoint.visited();
        if (checkpoint == null) pending.push(List.copyOf(initial));
        else {
            pending.addAll(checkpoint.pending());
            for (var item : checkpoint.hypotheses()) {
                var group = new DevelopingHypotheses(true);
                group.pathCount = item.count(); group.best = item.best(); group.bestParent = item.parent();
                groups.put(item.key(), group);
            }
            for (var item : checkpoint.observations()) observations.put(item.pattern() + ":" + item.expectedMove(), item);
        }
        var originalSink = observationSink.get();
        if (compact) observationSink.set(candidate -> observations.putIfAbsent(
                candidate.pattern() + ":" + candidate.expectedMove(), candidate));
        try {
            while (!pending.isEmpty()) {
                JobLeaseGuard.checkActive();
                if (durable && work.checkpointDue()) {
                    work.store.write(key, snapshot(pending, groups, observations, visited), visited);
                    if (!work.continueAfterCheckpoint())
                        throw new AnalysisDeferredException("Calculation slice complete; durable Elliott checkpoint saved.");
                }
                List<Pivot> prefix = pending.pop();
                expansion.prefixes++;
                var extensions = new ArrayList<List<Pivot>>();
                evaluateDevelopingPrefix(candles, prefix, allPivots, support, groups, children, subdivisions,
                        primaryOnly, expansion, next -> { var path = new ArrayList<>(prefix); path.add(next); extensions.add(path); });
                // Match the recursive traversal order exactly, including ranking ties.
                for (int index = extensions.size() - 1; index >= 0; index--) pending.push(extensions.get(index));
                visited++;
            }
            if (durable && (checkpoint == null || !checkpoint.pending().isEmpty()))
                work.store.write(key, snapshot(pending, groups, observations, visited), visited);
            combined.putAll(groups); // A unique 0/I seed owns each development key.
        } finally {
            if (compact) observationSink.set(originalSink);
        }
        if (compact) observations.values().forEach(originalSink);
    }

    private ScanCheckpoint snapshot(java.util.ArrayDeque<List<Pivot>> pending,
            Map<String, DevelopingHypotheses> groups, Map<String, DevelopingObservation> observations, long visited) {
        return new ScanCheckpoint(List.copyOf(pending), groups.entrySet().stream().map(entry ->
                new HypothesisCheckpoint(entry.getKey(), entry.getValue().pathCount,
                        entry.getValue().best, entry.getValue().bestParent)).toList(), List.copyOf(observations.values()), visited);
    }

    private void evaluateDevelopingPrefix(
            List<EnrichedCandle> candles,
            List<Pivot> prefix,
            List<Pivot> allPivots,
            Map<Pivot, PivotSupport> supportByPivot,
            Map<String, DevelopingHypotheses> hypothesesByDevelopment,
            List<EnrichedCandle> lowerDegreeCandles,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisionCache, boolean primaryOnly,
            PivotExpansionIndex expansion, java.util.function.Consumer<Pivot> extension) {
        JobLeaseGuard.checkActive();
        var delta = observationDelta.get();
        boolean observableEndpoint = delta == null || prefix.getLast().index() >= delta.earliestEndpoint();
        if (prefix.size() == 9 && !observableEndpoint) return;
        if (prefix.size() >= 3 && prefix.size() <= 6) {
            DevelopingImpulse candidate = developingImpulse(
                    candles, prefix, 0, lowerDegreeCandles, subdivisionCache, false, !primaryOnly && observableEndpoint).orElse(null);
            if (candidate == null || candidate.stage().progressionOrder() != prefix.size() - 1) return;
            Pivot endpoint = prefix.getLast();
            int confirmation = endpoint.type() == PivotType.LOW
                    ? firstBullishReboundIndex(candles, endpoint) : firstBearishRejectionIndex(candles, endpoint);
            if (observableEndpoint && isTimelyConfirmation(endpoint, confirmation)) {
                retainDevelopingHypothesis(candidate, prefix, supportByPivot, hypothesesByDevelopment, primaryOnly);
            }
        } else if (prefix.size() > 6) {
            // Reaching here already required a valid Wave V at prefix size six.
            // Check each finished correction leg before expanding the remaining ones.
            boolean bullish = prefix.getFirst().type() == PivotType.LOW;
            Pivot origin = prefix.getFirst(), five = prefix.get(5), a = prefix.get(6);
            double aLength = bullish ? five.price() - a.price() : a.price() - five.price();
            if (aLength <= 0 || a.index() - five.index() < detectionRules.minimumLegSpanCandles()
                    || detectionRules.requireWaveAWithinOrigin()
                    && (bullish ? a.price() <= origin.price() : a.price() >= origin.price())) return;
            if (prefix.size() == 7
                    && cachedMotiveSubdivision(candles, lowerDegreeCandles, five, a, "A", subdivisionCache) == null
                    && cachedCorrectiveSubdivision(candles, lowerDegreeCandles, five, a, "A", false, subdivisionCache) == null) return;
            if (prefix.size() >= 8) {
                Pivot b = prefix.get(7);
                double recovery = bullish ? b.price() - a.price() : a.price() - b.price();
                if (recovery <= 0 || safeRatio(recovery, aLength) > detectionRules.waveBMaximumRecovery()
                        || b.index() - a.index() < detectionRules.minimumLegSpanCandles()) return;
                if (prefix.size() == 8) {
                    var first = safeRatio(recovery, aLength) >= .90
                            ? cachedCorrectiveSubdivision(candles, lowerDegreeCandles, five, a, "A", false, subdivisionCache)
                            : cachedMotiveSubdivision(candles, lowerDegreeCandles, five, a, "A", subdivisionCache);
                    if (first == null || cachedCorrectiveSubdivision(candles, lowerDegreeCandles, a, b,
                            "B", true, subdivisionCache) == null) return;
                }
            }
            // A missed earlier trade trigger must not invalidate a later structural stage.
            if (prefix.size() == 9) {
                if (!(bullish ? isBullishCorrectionComplete(prefix) : isBearishCorrectionComplete(prefix))) return;
                if (primaryOnly && expansion.correctionRanking != null) {
                    retainCorrectionRanking(candles, prefix, supportByPivot, lowerDegreeCandles,
                            subdivisionCache, expansion.correctionRanking);
                    return;
                }
                DevelopingImpulse correction = developingImpulse(
                        candles, prefix, 0, lowerDegreeCandles, subdivisionCache, true, !primaryOnly).orElse(null);
                if (correction != null && correction.stage() == ElliottSignalStage.CORRECTION_END) {
                    retainDevelopingHypothesis(
                            correction, prefix, supportByPivot, hypothesesByDevelopment, primaryOnly);
                }
                return;
            }
        }
        if (prefix.size() >= 9) return;
        if (prefix.size() == 6 && confluenceCheckpoint.get() != null && observationSink.get() != null
                && reuseCorrectionSuffixes()) {
            retainCorrectionObservations(candles, prefix, allPivots, supportByPivot,
                    lowerDegreeCandles, subdivisionCache, expansion);
            return;
        }
        if (prefix.size() == 6 && primaryOnly && observationSink.get() == null
                && reuseCorrectionSuffixes()) {
            retainCorrectionSuffix(candles, prefix, allPivots, supportByPivot,
                    hypothesesByDevelopment, lowerDegreeCandles, subdivisionCache, expansion);
            return;
        }
        Pivot last = prefix.getLast();
        PivotType required = opposite(last.type());
        java.util.NavigableSet<Integer> commonScales = commonScaleRanks(prefix, supportByPivot);
        if (commonScales.isEmpty()) return;
        for (Pivot next : expansion.following(required, commonScales, last.index())) {
            if (prefix.size() == 8 && delta != null && next.index() < delta.earliestEndpoint()) continue;
            if (!parentExtensionCanComplete(prefix, next)) continue;
            PivotSupport nextSupport = supportByPivot.get(next);
            if (nextSupport == null || java.util.Collections.disjoint(
                    commonScales, nextSupport.scaleRanks())) continue;
            extension.accept(next);
        }
    }

    private record CompletedObservations(List<DevelopingObservation> observations) { }

    private record CorrectionSuffixKey(Pivot origin, Pivot five, List<Integer> scales) { }

    private record CorrectionSuffix(int count, List<List<Pivot>> best) { }

    private record CorrectionChoice(List<Pivot> suffix, int guideline, int coherence,
                                    int confidence, long confirmation) { }

    private static final class CorrectionRanking {
        int count;
        final CorrectionChoice[] best = new CorrectionChoice[8];

        void accept(List<Pivot> path, boolean triangle, int coherence, int confidenceSum, long confirmation) {
            count++;
            int guideline = triangle ? 1 : 0;
            List<Pivot> suffix = null;
            for (int remainder = 0; remainder < best.length; remainder++) {
                int confidence = (int) Math.round((confidenceSum + remainder) / 8.0);
                var previous = best[remainder];
                if (previous != null && !(guideline > previous.guideline()
                        || guideline == previous.guideline() && (coherence > previous.coherence()
                        || coherence == previous.coherence() && (confidence > previous.confidence()
                        || confidence == previous.confidence() && confirmation < previous.confirmation())))) continue;
                if (suffix == null) suffix = List.copyOf(path.subList(6, 9));
                best[remainder] = new CorrectionChoice(suffix, guideline, coherence, confidence, confirmation);
            }
        }

        CorrectionSuffix result() {
            return new CorrectionSuffix(count, count == 0 ? List.of()
                    : java.util.Arrays.stream(best).map(CorrectionChoice::suffix).toList());
        }
    }

    private void retainCorrectionRanking(List<EnrichedCandle> candles, List<Pivot> path,
            Map<Pivot, PivotSupport> support, List<EnrichedCandle> children,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisions,
            CorrectionRanking ranking) {
        Pivot endpoint = path.get(8);
        int confirmation = endpoint.type() == PivotType.LOW
                ? firstBullishReboundIndex(candles, endpoint) : firstBearishRejectionIndex(candles, endpoint);
        if (!isTimelyConfirmation(endpoint, confirmation)) return;
        Pivot five = path.get(5), waveA = path.get(6), waveB = path.get(7);
        boolean flat = safeRatio(Math.abs(waveB.price() - waveA.price()), Math.abs(five.price() - waveA.price())) >= .90;
        var first = flat ? cachedCorrectiveSubdivision(candles, children, five, waveA, "A", false, subdivisions)
                : cachedMotiveSubdivision(candles, children, five, waveA, "A", subdivisions);
        var second = cachedCorrectiveSubdivision(candles, children, waveA, waveB, "B", true, subdivisions);
        var third = cachedMotiveSubdivision(candles, children, waveB, endpoint, "C", subdivisions);
        if (first == null || second == null || third == null) return;
        ranking.accept(path, second.structureLabel().toLowerCase(java.util.Locale.ROOT).contains("triangle"),
                degreeCoherence(path, support), first.confidence() + second.confidence() + third.confidence(),
                candles.get(confirmation).timestamp());
    }

    private record ObservationSuffixKey(Pivot origin, Pivot five, List<Integer> scales,
                                        List<Integer> previousScales) { }

    private void retainCorrectionObservations(List<EnrichedCandle> candles, List<Pivot> prefix,
            List<Pivot> allPivots, Map<Pivot, PivotSupport> support, List<EnrichedCandle> children,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisions,
            PivotExpansionIndex expansion) {
        var scales = commonScaleRanks(prefix, support);
        if (scales.isEmpty()) return;
        var delta = observationDelta.get();
        List<Integer> previousScales = delta != null
                && delta.previousSeeds().contains(new Seed(prefix.get(0), prefix.get(1)))
                ? List.copyOf(sharedScales(prefix, delta.previousSupport())) : List.of();
        var key = new ObservationSuffixKey(prefix.getFirst(), prefix.getLast(), List.copyOf(scales), previousScales);
        var suffixes = expansion.observationCorrections.get(key);
        var sink = observationSink.get();
        if (suffixes == null) {
            Map<String, DevelopingObservation> found = new LinkedHashMap<>();
            observationSink.set(candidate -> found.putIfAbsent(candidate.pattern() + ":" + candidate.expectedMove(),
                    new DevelopingObservation(candidate.pattern(), candidate.expectedMove(), candidate.confirmationTimestamp(),
                            List.copyOf(candidate.points().subList(6, 9)))));
            try {
                scanCorrectionSuffix(candles, prefix, allPivots, support, children, subdivisions,
                        expansion, scales, new LinkedHashMap<>(), false);
            } finally { observationSink.set(sink); }
            suffixes = List.copyOf(found.values());
            expansion.observationCorrections.put(key, suffixes);
        } else expansion.suffixReuses++;
        for (var suffix : suffixes) {
            var points = new ArrayList<>(parentPoints(candles, prefix));
            points.addAll(suffix.points());
            sink.accept(new DevelopingObservation(suffix.pattern(), suffix.expectedMove(),
                    suffix.confirmationTimestamp(), List.copyOf(points)));
        }
    }

    private void retainCorrectionSuffix(List<EnrichedCandle> candles, List<Pivot> prefix,
            List<Pivot> allPivots, Map<Pivot, PivotSupport> support,
            Map<String, DevelopingHypotheses> groups, List<EnrichedCandle> children,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisions,
            PivotExpansionIndex expansion) {
        var scales = commonScaleRanks(prefix, support);
        if (scales.isEmpty()) return;
        var waveTwo = cachedStrictSubdivision(candles, children, prefix.get(1), prefix.get(2), "II", subdivisions);
        int confidenceSum = cachedStrictSubdivision(candles, children, prefix.get(0), prefix.get(1), "I", subdivisions).confidence()
                + waveTwo.confidence()
                + cachedStrictSubdivision(candles, children, prefix.get(2), prefix.get(3), "III", subdivisions).confidence()
                + cachedWaveFourSubdivision(candles, children, prefix.get(3), prefix.get(4), waveTwo, subdivisions).confidence()
                + cachedStrictSubdivision(candles, children, prefix.get(4), prefix.get(5), "V", subdivisions).confidence();
        var key = new CorrectionSuffixKey(prefix.getFirst(), prefix.getLast(), List.copyOf(scales));
        var suffix = expansion.corrections.get(key);
        if (suffix == null) {
            var ranking = new CorrectionRanking();
            expansion.correctionRanking = ranking;
            try {
                scanCorrectionSuffix(candles, prefix, allPivots, support, children, subdivisions,
                        expansion, scales, new LinkedHashMap<>(), true);
            } finally { expansion.correctionRanking = null; }
            suffix = ranking.result();
            expansion.corrections.put(key, suffix);
        } else expansion.suffixReuses++;
        if (suffix.count() == 0) return;
        var parent = new ArrayList<>(prefix);
        parent.addAll(suffix.best().get(confidenceSum % 8));
        var candidate = developingImpulse(candles, parent, 0, children, subdivisions, true, false).orElseThrow();
        retainDevelopingHypothesis(candidate, parent, support, groups, true);
        groups.get(candidate.developmentKey()).pathCount += suffix.count() - 1;
    }

    private void scanCorrectionSuffix(List<EnrichedCandle> candles, List<Pivot> prefix,
            List<Pivot> allPivots, Map<Pivot, PivotSupport> support, List<EnrichedCandle> children,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisions,
            PivotExpansionIndex expansion, java.util.NavigableSet<Integer> scales,
            Map<String, DevelopingHypotheses> corrections, boolean primaryOnly) {
        var pending = new java.util.ArrayDeque<List<Pivot>>();
        var starts = expansion.following(opposite(prefix.getLast().type()), scales, prefix.getLast().index());
        for (int index = starts.size() - 1; index >= 0; index--) {
            var next = starts.get(index);
            if (!parentExtensionCanComplete(prefix, next)) continue;
            var path = new ArrayList<>(prefix);
            path.add(next);
            pending.push(path);
        }
        while (!pending.isEmpty()) {
            JobLeaseGuard.checkActive();
            var path = pending.pop();
            expansion.correctionPrefixes++;
            var extensions = new ArrayList<List<Pivot>>();
            evaluateDevelopingPrefix(candles, path, allPivots, support, corrections, children,
                    subdivisions, primaryOnly, expansion, next -> {
                        var extended = new ArrayList<>(path);
                        extended.add(next);
                        extensions.add(extended);
                    });
            for (int index = extensions.size() - 1; index >= 0; index--) pending.push(extensions.get(index));
        }
    }

    /** Necessary endpoint rules already enforced by evaluation. Check them before
     * allocating a continuation for every later pivot, especially historical C legs. */
    private boolean parentExtensionCanComplete(List<Pivot> prefix, Pivot next) {
        boolean bullish = prefix.getFirst().type() == PivotType.LOW;
        Pivot origin = prefix.getFirst(), one = prefix.get(1);
        if (prefix.size() == 2) return bullish
                ? one.price() > origin.price() && next.price() > origin.price() && next.price() < one.price()
                : one.price() < origin.price() && next.price() < origin.price() && next.price() > one.price();
        if (prefix.size() == 3) return bullish ? next.price() > one.price() : next.price() < one.price();
        if (prefix.size() == 4) return !detectionRules.requireWaveFourNoOverlap()
                || (bullish ? next.price() > one.price() : next.price() < one.price());
        if (prefix.size() == 5) return bullish
                ? isBullishImpulseComplete(origin, one, prefix.get(2), prefix.get(3), prefix.get(4), next)
                : isBearishImpulseComplete(origin, one, prefix.get(2), prefix.get(3), prefix.get(4), next);
        Pivot five = prefix.get(5);
        if (prefix.size() == 6) return next.index() - five.index() >= detectionRules.minimumLegSpanCandles()
                && (bullish ? next.price() < five.price() : next.price() > five.price())
                && (!detectionRules.requireWaveAWithinOrigin()
                    || (bullish ? next.price() > origin.price() : next.price() < origin.price()));
        Pivot a = prefix.get(6);
        double aLength = bullish ? five.price() - a.price() : a.price() - five.price();
        if (prefix.size() == 7) {
            double recovery = bullish ? next.price() - a.price() : a.price() - next.price();
            return recovery > 0 && safeRatio(recovery, aLength) <= detectionRules.waveBMaximumRecovery()
                    && next.index() - a.index() >= detectionRules.minimumLegSpanCandles();
        }
        Pivot b = prefix.get(7);
        double retracement = safeRatio(bullish ? five.price() - next.price() : next.price() - five.price(),
                Math.abs(five.price() - origin.price()));
        double cRatio = safeRatio(Math.abs(b.price() - next.price()), Math.abs(five.price() - a.price()));
        return (bullish ? next.price() < b.price() : next.price() > b.price())
                && retracement > 0 && retracement < detectionRules.correctionMaximumRetracement()
                && cRatio > 0 && waveCToARatioAllowed(cRatio)
                && next.index() - b.index() >= detectionRules.minimumLegSpanCandles();
    }

    /** Exact indexed equivalent of scanning every pivot at every node. Preserves encounter order. */
    private static final class PivotExpansionIndex {
        private record Key(PivotType type, List<Integer> scales) { }
        private final List<Pivot> pivots;
        private final Map<Pivot, PivotSupport> support;
        private final Map<Key, List<Pivot>> lists = new java.util.HashMap<>();
        private final Map<CorrectionSuffixKey, CorrectionSuffix> corrections = suffixCache();
        private final Map<ObservationSuffixKey, List<DevelopingObservation>> observationCorrections = suffixCache();
        private long prefixes;
        private long correctionPrefixes;
        private long suffixReuses;
        private CorrectionRanking correctionRanking;
        private static <Key, Value> Map<Key, Value> suffixCache() {
            return new LinkedHashMap<>(128, .75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Key, Value> entry) {
                    return size() > 8192;
                }
            };
        }
        PivotExpansionIndex(List<Pivot> pivots, Map<Pivot, PivotSupport> support) {
            this.pivots = pivots; this.support = support;
        }
        List<Pivot> following(PivotType type, java.util.NavigableSet<Integer> scales, int after) {
            var key = new Key(type, List.copyOf(scales));
            var candidates = lists.computeIfAbsent(key, ignored -> pivots.stream()
                    .filter(p -> p.type() == type && !java.util.Collections.disjoint(scales, support.get(p).scaleRanks())).toList());
            int low = 0, high = candidates.size();
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (candidates.get(middle).index() <= after) low = middle + 1; else high = middle;
            }
            return candidates.subList(low, candidates.size());
        }
    }

    private java.util.NavigableSet<Integer> commonScaleRanks(
            List<Pivot> pivots,
            Map<Pivot, PivotSupport> supportByPivot) {
        return sharedScales(pivots, supportByPivot);
    }

    private static java.util.NavigableSet<Integer> sharedScales(
            List<Pivot> pivots, Map<Pivot, PivotSupport> supportByPivot) {
        java.util.NavigableSet<Integer> common = null;
        for (Pivot pivot : pivots) {
            PivotSupport support = supportByPivot.get(pivot);
            if (support == null) return new java.util.TreeSet<>();
            if (common == null) common = new java.util.TreeSet<>(support.scaleRanks());
            else common.retainAll(support.scaleRanks());
            if (common.isEmpty()) return common;
        }
        return common == null ? new java.util.TreeSet<>() : common;
    }

    private void retainDevelopingHypothesis(
            DevelopingImpulse candidate,
            List<Pivot> parent,
            Map<Pivot, PivotSupport> supportByPivot,
            Map<String, DevelopingHypotheses> hypothesesByDevelopment, boolean primaryOnly) {
        var sink = observationSink.get();
        if (sink != null) {
            var delta = observationDelta.get();
            if (delta != null && delta.contains(candidate, parent)) return;
            sink.accept(new DevelopingObservation(candidate.pattern(), candidate.expectedMove(),
                    candidate.confirmationTimestamp(), candidate.points()));
            return;
        }
        DevelopingHypotheses group = hypothesesByDevelopment.computeIfAbsent(
                candidate.developmentKey(), ignored -> new DevelopingHypotheses(primaryOnly));
        if (group.primaryOnly) {
            // Each seed pair is visited once, and its tree contains each chronological
            // pivot path exactly once. Count paths without storing their string encodings.
            group.pathCount++;
            if (group.best != null) {
                int stageOrder = Integer.compare(candidate.stage().progressionOrder(),
                        group.best.candidate().stage().progressionOrder());
                if (stageOrder < 0 || stageOrder == 0 && structuralGuidelineScore(candidate)
                        < structuralGuidelineScore(group.best.candidate())) return;
            }
            RankedDevelopingImpulse ranked = new RankedDevelopingImpulse(
                    candidate, degreeCoherence(parent, supportByPivot), null);
            if (group.best == null || rankedDevelopingComparator().compare(ranked, group.best) < 0) {
                group.best = ranked;
                group.bestParent = List.copyOf(parent);
            }
            return;
        }
        RankedDevelopingImpulse ranked = new RankedDevelopingImpulse(
                candidate, degreeCoherence(parent, supportByPivot), parentPath(parent));
        group.paths.merge(ranked.parentPath(), ranked,
                (old, replacement) -> rankedDevelopingComparator().compare(replacement, old) < 0 ? replacement : old);
        // Preserve structurally different hypotheses; presentation chooses its own limit.
    }

    private Comparator<RankedDevelopingImpulse> rankedDevelopingComparator() {
        return Comparator.comparingInt(
                        (RankedDevelopingImpulse ranked) -> ranked.candidate().stage().progressionOrder()).reversed()
                .thenComparing(Comparator.comparingInt(
                        (RankedDevelopingImpulse ranked) ->
                                structuralGuidelineScore(ranked.candidate())).reversed())
                .thenComparing(Comparator.comparingInt(
                        RankedDevelopingImpulse::degreeCoherence).reversed())
                .thenComparing(Comparator.comparingInt(
                        (RankedDevelopingImpulse ranked) -> ranked.candidate().confidenceScore()).reversed())
                .thenComparing(ranked -> ranked.candidate().confirmationTimestamp());
    }

    private int structuralGuidelineScore(DevelopingImpulse candidate) {
        boolean triangle = candidate.correctionType() != null
                && candidate.correctionType().toLowerCase(java.util.Locale.ROOT).contains("triangle");
        boolean alternation = candidate.evidence().stream()
                .anyMatch(reason -> reason.contains("alternation supports"));
        return triangle || alternation ? 1 : 0;
    }

    private int degreeCoherence(List<Pivot> parent, Map<Pivot, PivotSupport> supportByPivot) {
        java.util.Set<Integer> common = null;
        int persistence = 0;
        Map<Integer, Integer> coverage = new java.util.HashMap<>();
        for (Pivot pivot : parent) {
            PivotSupport support = supportByPivot.get(pivot);
            if (support == null) continue;
            persistence += support.scaleRanks().size();
            for (int rank : support.scaleRanks()) coverage.merge(rank, 1, Integer::sum);
            if (common == null) common = new java.util.HashSet<>(support.scaleRanks());
            else common.retainAll(support.scaleRanks());
        }
        if (common != null && !common.isEmpty()) {
            int coarsestCommonScale = common.stream().mapToInt(Integer::intValue).max().orElse(0);
            return 1_000 + coarsestCommonScale * 25 + persistence;
        }
        int bestCoverage = coverage.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        return bestCoverage * 100 + persistence;
    }

    private String parentPath(List<Pivot> parent) {
        return parent.stream().map(this::pivotKey)
                .collect(java.util.stream.Collectors.joining("-"));
    }

    private String pivotKey(Pivot pivot) {
        return pivot.type() + ":" + pivot.index();
    }

    private java.util.Optional<DevelopingImpulse> developingImpulse(
            List<EnrichedCandle> candles, List<Pivot> pivots, int start) {
        return developingImpulse(candles, pivots, start, List.of(), new java.util.HashMap<>());
    }

    private java.util.Optional<DevelopingImpulse> developingImpulse(
            List<EnrichedCandle> candles,
            List<Pivot> pivots,
            int start,
            List<EnrichedCandle> lowerDegreeCandles,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisionCache) {
        return developingImpulse(candles, pivots, start, lowerDegreeCandles, subdivisionCache, true);
    }

    private java.util.Optional<DevelopingImpulse> developingImpulse(
            List<EnrichedCandle> candles, List<Pivot> pivots, int start,
            List<EnrichedCandle> lowerDegreeCandles,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisionCache,
            boolean requireConfirmation) {
        return developingImpulse(candles, pivots, start, lowerDegreeCandles, subdivisionCache,
                requireConfirmation, true);
    }

    private java.util.Optional<DevelopingImpulse> developingImpulse(
            List<EnrichedCandle> candles, List<Pivot> pivots, int start,
            List<EnrichedCandle> lowerDegreeCandles,
            Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisionCache,
            boolean requireConfirmation, boolean materialize) {
        Pivot wave0 = pivots.get(start);
        Pivot wave1 = pivots.get(start + 1);
        Pivot wave2 = pivots.get(start + 2);
        boolean bullish = matchesTypes(List.of(wave0, wave1, wave2),
                PivotType.LOW, PivotType.HIGH, PivotType.LOW);
        boolean bearish = matchesTypes(List.of(wave0, wave1, wave2),
                PivotType.HIGH, PivotType.LOW, PivotType.HIGH);
        if (!bullish && !bearish) return java.util.Optional.empty();
        if (bullish
                ? !(wave1.price() > wave0.price() && wave2.price() > wave0.price() && wave2.price() < wave1.price())
                : !(wave1.price() < wave0.price() && wave2.price() < wave0.price() && wave2.price() > wave1.price())) {
            return java.util.Optional.empty();
        }

        // The caller requests this exact stage. Reject its fixed parent geometry
        // before searching any child degree, including long daily windows.
        if (start + 3 < pivots.size() && !(bullish
                ? pivots.get(start + 3).price() > wave1.price()
                : pivots.get(start + 3).price() < wave1.price())) return java.util.Optional.empty();
        if (start + 4 < pivots.size() && detectionRules.requireWaveFourNoOverlap() && !(bullish
                ? pivots.get(start + 4).price() > wave1.price()
                : pivots.get(start + 4).price() < wave1.price())) return java.util.Optional.empty();
        if (start + 5 < pivots.size() && !(bullish
                ? isBullishImpulseComplete(wave0, wave1, wave2, pivots.get(start + 3), pivots.get(start + 4), pivots.get(start + 5))
                : isBearishImpulseComplete(wave0, wave1, wave2, pivots.get(start + 3), pivots.get(start + 4), pivots.get(start + 5)))) {
            return java.util.Optional.empty();
        }

        ElliottSubdivision waveOne = cachedStrictSubdivision(
                candles, lowerDegreeCandles, wave0, wave1, "I", subdivisionCache);
        ElliottSubdivision waveTwo = cachedStrictSubdivision(
                candles, lowerDegreeCandles, wave1, wave2, "II", subdivisionCache);
        if (waveOne == null || waveTwo == null) return java.util.Optional.empty();

        ElliottSignalStage stage = ElliottSignalStage.WAVE_II_END;
        int endpointOffset = 2;
        List<ElliottSubdivision> subdivisions = new ArrayList<>(List.of(waveOne, waveTwo));
        if (start + 3 < pivots.size()) {
            Pivot wave3 = pivots.get(start + 3);
            boolean parentProgresses = bullish ? wave3.price() > wave1.price() : wave3.price() < wave1.price();
            ElliottSubdivision third = parentProgresses
                    ? cachedStrictSubdivision(candles, lowerDegreeCandles, wave2, wave3,
                    "III", subdivisionCache) : null;
            if (third != null) {
                stage = ElliottSignalStage.WAVE_III_END;
                endpointOffset = 3;
                subdivisions.add(third);
                if (start + 4 < pivots.size()) {
                    Pivot wave4 = pivots.get(start + 4);
                    boolean noOverlap = !detectionRules.requireWaveFourNoOverlap()
                            || (bullish ? wave4.price() > wave1.price() : wave4.price() < wave1.price());
                    ElliottSubdivision fourth = noOverlap
                            ? cachedWaveFourSubdivision(candles, lowerDegreeCandles,
                            wave3, wave4, waveTwo, subdivisionCache) : null;
                    if (fourth != null) {
                        stage = ElliottSignalStage.WAVE_IV_END;
                        endpointOffset = 4;
                        subdivisions.add(fourth);
                        if (start + 5 < pivots.size()) {
                            Pivot wave5 = pivots.get(start + 5);
                            ElliottSubdivision fifth = cachedStrictSubdivision(
                                    candles, lowerDegreeCandles, wave4, wave5,
                                    "V", subdivisionCache);
                            boolean complete = fifth != null && (bullish
                                    ? isBullishImpulseComplete(wave0, wave1, wave2, wave3, wave4, wave5)
                                    : isBearishImpulseComplete(wave0, wave1, wave2, wave3, wave4, wave5));
                            if (complete) {
                                stage = ElliottSignalStage.WAVE_V_END;
                                endpointOffset = 5;
                                subdivisions.add(fifth);
                                if (start + 8 < pivots.size()) {
                                    Pivot waveA = pivots.get(start + 6);
                                    Pivot waveB = pivots.get(start + 7);
                                    Pivot waveC = pivots.get(start + 8);
                                    List<Pivot> completeCorrection = List.of(
                                            wave0, wave1, wave2, wave3, wave4, wave5,
                                            waveA, waveB, waveC);
                                    boolean correctionGeometry = bullish
                                            ? isBullishCorrectionComplete(completeCorrection)
                                            : isBearishCorrectionComplete(completeCorrection);
                                    if (correctionGeometry) {
                                        double waveALength = Math.abs(wave5.price() - waveA.price());
                                        double waveBRetracement = safeRatio(
                                                Math.abs(waveB.price() - waveA.price()), waveALength);
                                        boolean flat = waveBRetracement >= .90;
                                        ElliottSubdivision first = flat
                                                ? cachedCorrectiveSubdivision(
                                                candles, lowerDegreeCandles, wave5, waveA,
                                                "A", false, subdivisionCache)
                                                : cachedMotiveSubdivision(
                                                candles, lowerDegreeCandles, wave5, waveA,
                                                "A", subdivisionCache);
                                        ElliottSubdivision second = cachedCorrectiveSubdivision(
                                                candles, lowerDegreeCandles, waveA, waveB,
                                                "B", true, subdivisionCache);
                                        ElliottSubdivision thirdCorrection = cachedMotiveSubdivision(
                                                candles, lowerDegreeCandles, waveB, waveC,
                                                "C", subdivisionCache);
                                        if (first != null && second != null && thirdCorrection != null) {
                                            stage = ElliottSignalStage.CORRECTION_END;
                                            endpointOffset = 8;
                                            subdivisions.add(first);
                                            subdivisions.add(second);
                                            subdivisions.add(thirdCorrection);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Enumeration only consumes the requested stage. Do not construct and validate
        // an earlier-stage result that its caller will immediately discard.
        if (endpointOffset != pivots.size() - start - 1) return java.util.Optional.empty();
        Pivot endpoint = pivots.get(start + endpointOffset);
        int confirmationIndex = endpoint.type() == PivotType.LOW
                ? firstBullishReboundIndex(candles, endpoint)
                : firstBearishRejectionIndex(candles, endpoint);
        if (requireConfirmation && !isTimelyConfirmation(endpoint, confirmationIndex)) return java.util.Optional.empty();
        if (confirmationIndex < 0) confirmationIndex = endpoint.index();

        int confidence = (int) Math.round(subdivisions.stream()
                .mapToInt(ElliottSubdivision::confidence).average().orElse(0.0));
        // Ranking and alert gates must see the same score, so apply this before any early return.
        double waveFourRoom = stage == ElliottSignalStage.WAVE_III_END
                ? ElliottTargetRules.waveFourRoom(wave1.price(), wave2.price(), pivots.get(start + 3).price())
                : Double.NaN;
        int compressedWaveFourPenalty = compressedWaveFourPenalty(waveFourRoom);
        confidence = Math.max(0, confidence - compressedWaveFourPenalty);
        if (!materialize) {
            // Enumeration needs only the ranking fields; public results are fully built
            // after the winner is known. This does not omit any admissible path.
            boolean triangle = stage == ElliottSignalStage.CORRECTION_END
                    ? subdivisions.get(6).structureLabel().toLowerCase(java.util.Locale.ROOT).contains("triangle")
                    : subdivisions.stream().anyMatch(s -> s.structureLabel().toLowerCase(java.util.Locale.ROOT).contains("triangle"));
            String key = (bullish ? "BULLISH" : "BEARISH") + ':'
                    + candles.get(wave0.index()).timestamp() + ':' + candles.get(wave1.index()).timestamp();
            return java.util.Optional.of(new DevelopingImpulse(key, bullish ? "BULLISH" : "BEARISH",
                    stage, null, null, candles.get(confirmationIndex).timestamp(),
                    candles.get(confirmationIndex).close(), endpoint.price(), null, null, null,
                    triangle ? "triangle" : null, confidence, List.of(), List.of(), null));
        }
        List<Pivot> parent = List.copyOf(pivots.subList(start, start + endpointOffset + 1));
        String forecast;
        TradeSignal expectedMove;
        CandlePattern pattern;
        switch (stage) {
            case WAVE_II_END -> {
                expectedMove = bullish ? TradeSignal.BUY : TradeSignal.SELL;
                pattern = bullish ? CandlePattern.ELLIOTT_BULLISH_WAVE_II_END
                        : CandlePattern.ELLIOTT_BEARISH_WAVE_II_END;
                forecast = "Projected Wave III (1.618x Wave I from Wave II)";
            }
            case WAVE_III_END -> {
                Pivot wave3 = parent.get(3);
                expectedMove = bullish ? TradeSignal.SELL : TradeSignal.BUY;
                pattern = bullish ? CandlePattern.ELLIOTT_BULLISH_WAVE_III_END
                        : CandlePattern.ELLIOTT_BEARISH_WAVE_III_END;
                forecast = compressedWaveFourPenalty > 0
                        ? "Projected compressed Wave IV (must stay outside Wave I territory)"
                        : "Projected Wave IV (38.2% retracement of Wave III)";
            }
            case WAVE_IV_END -> {
                Pivot wave4 = parent.get(4);
                expectedMove = bullish ? TradeSignal.BUY : TradeSignal.SELL;
                pattern = bullish ? CandlePattern.ELLIOTT_BULLISH_WAVE_IV_END
                        : CandlePattern.ELLIOTT_BEARISH_WAVE_IV_END;
                forecast = "Projected Wave V (Wave I equality from Wave IV)";
            }
            case WAVE_V_END -> {
                Pivot wave5 = parent.get(5);
                expectedMove = bullish ? TradeSignal.SELL : TradeSignal.BUY;
                pattern = bullish ? CandlePattern.ELLIOTT_BULLISH_WAVE_V_END
                        : CandlePattern.ELLIOTT_BEARISH_WAVE_V_END;
                forecast = "Projected correction (38.2% retracement of the impulse)";
            }
            case CORRECTION_END -> {
                Pivot wave5 = parent.get(5);
                Pivot waveA = parent.get(6);
                Pivot waveB = parent.get(7);
                Pivot waveC = parent.get(8);
                expectedMove = bullish ? TradeSignal.BUY : TradeSignal.SELL;
                CorrectionMetrics correction = correctionMetrics(parent, bullish ? "BULLISH" : "BEARISH");
                pattern = bullish ? bullishCorrectionPattern(correction.variant())
                        : bearishCorrectionPattern(correction.variant());
                double bRetracement = safeRatio(
                        Math.abs(waveB.price() - waveA.price()),
                        Math.abs(wave5.price() - waveA.price()));
                boolean flat = bRetracement >= .90;
                String bMode = subdivisions.get(6).structureLabel().toLowerCase(java.util.Locale.ROOT)
                        .contains("triangle") ? " with a triangular Wave B" : "";
                forecast = "Completed " + (flat ? "flat 3-3-5" : "zigzag 5-3-5")
                        + bMode + "; projected primary-trend resumption toward Wave V";
            }
            default -> throw new IllegalStateException("Unsupported developing Elliott stage: " + stage);
        }
        String developmentKey = (bullish ? "BULLISH" : "BEARISH")
                + ':' + candles.get(wave0.index()).timestamp()
                + ':' + candles.get(wave1.index()).timestamp();
        List<ElliottWavePoint> points = parentPoints(candles, parent);
        if (observationSink.get() != null) {
            if (stage == ElliottSignalStage.WAVE_V_END && isTruncatedWaveFive(parent.get(3), parent.get(5))) {
                pattern = bullish ? CandlePattern.ELLIOTT_BULLISH_TRUNCATED_WAVE_V_END
                        : CandlePattern.ELLIOTT_BEARISH_TRUNCATED_WAVE_V_END;
            }
            return java.util.Optional.of(new DevelopingImpulse(developmentKey,
                    bullish ? "BULLISH" : "BEARISH", stage, pattern, expectedMove,
                    candles.get(confirmationIndex).timestamp(), candles.get(confirmationIndex).close(),
                    endpoint.price(), null, null, null, null, confidence, points, List.of(), null));
        }
        String correctionType = subdivisions.stream()
                .filter(subdivision -> subdivision.structureLabel().contains("Correct")
                        || subdivision.structureLabel().contains("triangle")
                        || subdivision.structureLabel().contains("W-X")
                        || subdivision.structureLabel().contains("zigzag")
                        || subdivision.structureLabel().contains("combination"))
                .map(ElliottSubdivision::structureLabel)
                .distinct().collect(java.util.stream.Collectors.joining("; "));
        if (stage == ElliottSignalStage.CORRECTION_END) {
            Pivot wave5 = parent.get(5);
            Pivot waveA = parent.get(6);
            Pivot waveB = parent.get(7);
            double bRetracement = safeRatio(
                    Math.abs(waveB.price() - waveA.price()),
                    Math.abs(wave5.price() - waveA.price()));
            boolean triangularB = subdivisions.get(6).structureLabel()
                    .toLowerCase(java.util.Locale.ROOT).contains("triangle");
            correctionType = (bRetracement >= .90 ? "Flat 3-3-5" : "Zigzag 5-3-5")
                    + (triangularB ? " with triangular Wave B (3-3-3-3-3)" : "");
        }
        List<String> evidence = new ArrayList<>();
        evidence.add("Every completed parent wave has a validated lower-degree subdivision.");
        for (int index = 0; index < subdivisions.size(); index++) {
            evidence.add("Wave " + parentLabel(index + 1) + ": "
                    + subdivisions.get(index).structureLabel() + " ("
                    + subdivisions.get(index).confidence() + "/100).");
        }
        if (compressedWaveFourPenalty > 0) {
            evidence.add("Compressed Wave IV: only " + formatPercentage(waveFourRoom)
                    + " of Wave III remains before Wave I territory at "
                    + ElliottTargetRules.formatPrice(wave1.price()) + ", less than the "
                    + formatPercentage(detectionRules.waveFourCommonMinRetracement())
                    + " common retracement. The count stays valid until Wave I is overlapped; "
                    + "confidence reduced by " + compressedWaveFourPenalty + " points.");
        }
        // Ranking uses stage, guideline evidence, confidence and confirmation time.
        // Build the expensive structure and trade preview only for the winning path.
        ElliottWaveStructure completedStructure = materialize
                && (stage == ElliottSignalStage.WAVE_V_END
                || stage == ElliottSignalStage.CORRECTION_END)
                ? toStructure(bullish ? "BULLISH" : "BEARISH",
                        stage == ElliottSignalStage.CORRECTION_END, candles, parent,
                        confirmationIndex, structureQuality(
                                candles, parent, bullish ? "BULLISH" : "BEARISH",
                                stage == ElliottSignalStage.CORRECTION_END))
                : null;
        if (stage == ElliottSignalStage.WAVE_V_END && isTruncatedWaveFive(parent.get(3), parent.get(5))) {
            pattern = bullish ? CandlePattern.ELLIOTT_BULLISH_TRUNCATED_WAVE_V_END
                    : CandlePattern.ELLIOTT_BEARISH_TRUNCATED_WAVE_V_END;
        }
        // Preview and persisted plans share structural/target rules. Actual interval risk qualification
        // is repeated at publication using the completed candle cache for that interval.
        var preview = !materialize
                ? java.util.Optional.<ElliottTradePlanPolicy.TradePlan>empty()
                : ElliottTradePlanPolicy.calculate(stage, bullish ? "BULLISH" : "BEARISH", expectedMove,
                candles.get(confirmationIndex).close(), points, developingPreviewAtr(candles, confirmationIndex),
                org.example.stockwatch247.model.enums.TimeInterval.DAILY);
        Double previewStop = preview.map(ElliottTradePlanPolicy.TradePlan::stopLossPrice).orElse(null);
        Double previewTarget = preview.map(ElliottTradePlanPolicy.TradePlan::targetTriggerPrice).orElse(null);
        return java.util.Optional.of(new DevelopingImpulse(
                developmentKey, bullish ? "BULLISH" : "BEARISH", stage, pattern, expectedMove,
                candles.get(confirmationIndex).timestamp(), candles.get(confirmationIndex).close(),
                endpoint.price(), previewStop, previewTarget, forecast,
                correctionType.isBlank() ? null : correctionType,
                confidence, points, List.copyOf(evidence), completedStructure));
    }

    private double developingPreviewAtr(List<EnrichedCandle> candles, int index) {
        return grammarInput(candles).previewAtr().computeIfAbsent(index, end -> TradeRiskPolicy.atr(
                candles.subList(0, end + 1).stream().map(c -> new org.example.stockwatch247.model.Candle(
                        "PREVIEW", "1d", c.timestamp(), c.open(), c.high(), c.low(), c.close(), (long) c.volume())).toList(),
                end, 14));
    }

    /**
     * A developing cycle is invalidated only after every admissible count for
     * its stable 0/I key has failed. Replacing the primary count with another
     * rule-valid degree interpretation is a revision, not an Elliott-rule
     * invalidation.
     */
    public boolean hasViableDevelopingHypothesis(
            List<EnrichedCandle> recentCandles,
            String developmentKey,
            ElliottSignalStage currentStage) {
        if (developmentKey == null || currentStage == null) return false;
        if (recentCandles == null) return computeViableDevelopingHypothesis(null, developmentKey, currentStage);
        // Every follower's signal on the same count asks the same question within a check.
        return AnalysisComputationScope.memo(List.of("elliott-viable", settingsKey(), recentCandles, developmentKey, currentStage),
                () -> computeViableDevelopingHypothesis(recentCandles, developmentKey, currentStage));
    }

    private boolean computeViableDevelopingHypothesis(
            List<EnrichedCandle> recentCandles,
            String developmentKey,
            ElliottSignalStage currentStage) {
        // The primary result is itself an admissible hypothesis. Usually it proves
        // viability without materializing every alternative again for each open event.
        for (DevelopingImpulse hypothesis : findDevelopingImpulses(recentCandles)) {
            if (developmentKey.equals(hypothesis.developmentKey())
                    && viableAtStage(recentCandles, hypothesis, currentStage)) return true;
        }
        for (DevelopingImpulse hypothesis : withSubdivisionMemo(() -> computeDevelopingImpulseHypotheses(
                recentCandles, null, new DevelopingScanContext(), false, java.util.Set.of(developmentKey)))) {
            if (viableAtStage(recentCandles, hypothesis, currentStage)) return true;
        }
        return false;
    }

    private boolean viableAtStage(List<EnrichedCandle> candles, DevelopingImpulse hypothesis,
                                  ElliottSignalStage currentStage) {
        if (hypothesis.stage().progressionOrder() < currentStage.progressionOrder()) return false;
        return hypothesis.stage().progressionOrder() > currentStage.progressionOrder()
                || currentStage != ElliottSignalStage.WAVE_II_END && currentStage != ElliottSignalStage.WAVE_IV_END
                || findActionaryStructureMismatch(candles, currentStage, hypothesis.points()).isEmpty();
    }

    private record PivotSupport(Pivot pivot, java.util.NavigableSet<Integer> scaleRanks) {
    }

    private record RankedDevelopingImpulse(DevelopingImpulse candidate,
                                           int degreeCoherence,
                                           String parentPath) {
    }

    public static final class DevelopingScanContext {
        private List<EnrichedCandle> parents = List.of(), children = List.of();
        private DetectionRules rules;
        private void prepare(List<EnrichedCandle> parentInput, List<EnrichedCandle> childInput, DetectionRules currentRules) {
            if (!parents.equals(parentInput) || !children.equals(childInput) || !java.util.Objects.equals(rules, currentRules)) {
                // Without child data each cached leg depends only on its inclusive
                // endpoint range. Appending unchanged parent history cannot change
                // it. Unchanged rewinds retain only safe endpoint ranges;
                // corrected history and changed rules invalidate the whole context.
                boolean sameHistory = java.util.Objects.equals(rules, currentRules)
                        && samePrefix(parents, parentInput) && samePrefix(children, childInput)
                        && children.isEmpty() == childInput.isEmpty();
                if (!sameHistory) subdivisionCache.clear();
                else if (!parents.isEmpty() && !parentInput.isEmpty()) {
                    long cutoff = Math.min(parents.getLast().timestamp(), parentInput.getLast().timestamp());
                    if (!children.isEmpty()) {
                        long childCutoff = Math.min(children.getLast().timestamp(), childInput.getLast().timestamp());
                        // Child legs include the entire endpoint's parent candle.
                        // Retain only ranges whose exclusive next-parent boundary
                        // already existed in both child histories.
                        long safe = Long.MIN_VALUE;
                        for (int i=0;i+1<parentInput.size();i++)
                            if (parentInput.get(i+1).timestamp() <= childCutoff) safe = parentInput.get(i).timestamp();
                        cutoff = Math.min(cutoff, safe);
                    }
                    final long retainedThrough = cutoff;
                    subdivisionCache.keySet().removeIf(key -> key.endTime() >= retainedThrough);
                }
                parents = List.copyOf(parentInput);
                children = List.copyOf(childInput);
                rules = currentRules;
            }
        }
        private final Map<SubdivisionSelectionKey, java.util.Optional<ElliottSubdivision>> subdivisionCache =
                new java.util.HashMap<>();

        private static boolean samePrefix(List<EnrichedCandle> left, List<EnrichedCandle> right) {
            int size = Math.min(left.size(), right.size());
            return left.subList(0, size).equals(right.subList(0, size));
        }

        public int cachedLegCount() {
            return subdivisionCache.size();
        }

        public void clear() {
            subdivisionCache.clear();
        }
    }
}
