package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.service.CandlePatternDetectionService.DetectedSignal;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ElliottWaveDetectionService extends ElliottDevelopingSearch {
    private static final int DEFAULT_PRESENT_SIGNAL_LOOKBACK_CANDLES = 1;

    public ElliottWaveDetectionService() {
        this(DEFAULT_PRESENT_SIGNAL_LOOKBACK_CANDLES, ScoringModel.V1, DetectionRules.factory());
    }

    ElliottWaveDetectionService(int presentSignalLookbackCandles) {
        this(presentSignalLookbackCandles, ScoringModel.V1, DetectionRules.factory());
    }

    ElliottWaveDetectionService(int presentSignalLookbackCandles, ScoringModel scoringModel) {
        this(presentSignalLookbackCandles, scoringModel, DetectionRules.factory());
    }

    private ElliottWaveDetectionService(int presentSignalLookbackCandles,
                                        ScoringModel scoringModel,
                                        DetectionRules detectionRules) {
        super(presentSignalLookbackCandles, scoringModel, detectionRules);
    }

    public ElliottWaveDetectionService configured(DetectionRules rules) {
        return new ElliottWaveDetectionService(presentSignalLookbackCandles, scoringModel, rules);
    }

    public List<DetectedSignal> detect(List<EnrichedCandle> recentCandles) {
        if (recentCandles == null || recentCandles.size() < detectionRules.minimumCandles()) {
            return List.of();
        }

        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(recentCandles);
        if (candles.size() < detectionRules.minimumCandles()) {
            return List.of();
        }

        EnrichedCandle current = candles.get(candles.size() - 1);
        Map<String, DetectedSignal> bestSignals = new LinkedHashMap<>();
        for (List<Pivot> pivots : findPivotSets(candles)) {
            if (pivots.size() < 5) {
                continue;
            }
            detectBullishImpulse(candles, pivots, current).ifPresent(signal -> mergeSignal(bestSignals, signal));
            detectBearishImpulse(candles, pivots, current).ifPresent(signal -> mergeSignal(bestSignals, signal));
            detectBullishWaveVEnd(candles, pivots, current).ifPresent(signal -> mergeSignal(bestSignals, signal));
            detectBearishWaveVEnd(candles, pivots, current).ifPresent(signal -> mergeSignal(bestSignals, signal));
            detectBullishCorrection(candles, pivots, current).ifPresent(signal -> mergeSignal(bestSignals, signal));
            detectBearishCorrection(candles, pivots, current).ifPresent(signal -> mergeSignal(bestSignals, signal));
        }
        return List.copyOf(bestSignals.values());
    }

    public List<DetectedSignal> detectAlertSignals(List<EnrichedCandle> recentCandles) {
        return detect(recentCandles).stream()
                .filter(signal -> signal.eligibilityScore() >= detectionRules.minimumSignalConfidence())
                .toList();
    }

    private void mergeSignal(Map<String, DetectedSignal> bestSignals, DetectedSignal candidate) {
        String patternName = candidate.pattern().name();
        String signalType = patternName.endsWith("WAVE_V_END")
                ? "ELLIOTT_WAVE_V_END"
                : patternName.endsWith("CORRECTION") ? "ELLIOTT_CORRECTION" : patternName;
        String key = signalType + ':' + candidate.tradeSignal().name();
        DetectedSignal existing = bestSignals.get(key);
        if (existing == null || candidate.eligibilityScore() > existing.eligibilityScore()) {
            bestSignals.put(key, candidate);
        }
    }

    public java.util.Optional<ElliottWaveStructure> findLatestWaveStructure(List<EnrichedCandle> recentCandles) {
        if (recentCandles == null || recentCandles.size() < detectionRules.minimumCandles()) {
            return java.util.Optional.empty();
        }
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(recentCandles);
        if (candles.size() < detectionRules.minimumCandles()) {
            return java.util.Optional.empty();
        }
        List<StructureCandidate> structures = new ArrayList<>();
        for (List<Pivot> pivots : findPivotSets(candles)) {
            addConfirmedStructures(candles, pivots, structures);
            addProvisionalBullishWaveVStructure(candles, pivots, structures);
            addProvisionalBearishWaveVStructure(candles, pivots, structures);
            addProvisionalBullishStructure(candles, pivots, structures);
            addProvisionalBearishStructure(candles, pivots, structures);
        }
        return structures.stream()
                .filter(candidate -> candidate.structure().qualityScore() >= detectionRules.minimumStructureQuality())
                .max(Comparator.comparingInt(StructureCandidate::completionIndex)
                        .thenComparingInt(candidate -> candidate.structure().qualityScore())
                        .thenComparingLong(candidate -> structureSpan(candidate.structure())))
                .map(StructureCandidate::structure);
    }

    public List<ElliottWaveStructure> findHistoricalWaveStructures(List<EnrichedCandle> historicalCandles) {
        return withSubdivisionMemo(() -> selectNonOverlappingStructures(PatternCandleIntegrity.enrichedSegments(historicalCandles).stream()
                .flatMap(segment -> collectHistoricalWaveStructures(segment).stream()).toList()));
    }

    /** All confirmed endpoint counts; scoring and display overlap limits are not recognition rules. */
    public List<ElliottWaveStructure> findAllWaveStructures(List<EnrichedCandle> input) {
        if (input == null) return List.of();
        // Every rule following a signal looks up its structure in the same candles.
        return AnalysisComputationScope.memo(List.of("elliott-all-structures", settingsKey(), input),
                () -> PatternCandleIntegrity.enrichedSegments(input).stream()
                        .flatMap(segment -> findAllSegmentStructures(segment).stream()).toList());
    }

    private List<ElliottWaveStructure> findAllSegmentStructures(List<EnrichedCandle> input) {
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(input);
        if (candles.size() < 6) return List.of();
        List<StructureCandidate> candidates = new ArrayList<>();
        for (List<Pivot> pivots : findPivotSets(candles)) addConfirmedStructures(candles, pivots, candidates, false);
        return candidates.stream().map(StructureCandidate::structure).distinct().toList();
    }

    /**
     * Returns the lifecycle identity shared by the motive and corrective stages
     * of one Elliott cycle. It intentionally excludes the revisable V/C endpoint.
     */
    public java.util.Optional<String> lifecycleCycleKey(ElliottWaveStructure structure) {
        return ElliottWaveSignalLifecyclePolicy.cycleKey(structure);
    }

    public ElliottScoreAssessment scoreHistoricalStructure(
            List<EnrichedCandle> historicalCandles,
            ElliottWaveStructure structure,
            ElliottSignalStage stage,
            Long confirmationTimestamp) {
        if (historicalCandles == null || structure == null || stage == null
                || confirmationTimestamp == null) {
            return new ElliottScoreAssessment(0, List.of());
        }
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(historicalCandles);
        int confirmationIndex = indexAtTimestamp(candles, confirmationTimestamp);
        if (confirmationIndex < 1) {
            return new ElliottScoreAssessment(0, List.of());
        }
        List<EnrichedCandle> detectionCandles = candles.subList(0, confirmationIndex + 1);
        boolean correctionEnd = stage == ElliottSignalStage.CORRECTION_END;
        CandlePattern pattern = historicalPattern(structure, correctionEnd);
        int productionWindowStart = Math.max(0, detectionCandles.size() - 100);
        java.util.Optional<DetectedSignal> reconstructedSignal = detect(
                detectionCandles.subList(productionWindowStart, detectionCandles.size())).stream()
                .filter(signal -> signal.pattern() == pattern)
                .filter(signal -> signal.candleTimestamp().equals(confirmationTimestamp))
                .findFirst();
        if (reconstructedSignal.isPresent()) {
            DetectedSignal signal = reconstructedSignal.orElseThrow();
            return new ElliottScoreAssessment(
                    signal.confidenceScore(),
                    signal.reasons().stream()
                            .filter(reason -> !reason.startsWith("V1 detection eligibility:"))
                            .toList());
        }
        List<Pivot> pivots = new ArrayList<>();
        for (ElliottWavePoint point : structure.points()) {
            int index = indexAtTimestamp(detectionCandles, point.timestamp());
            if (index < 0) {
                return new ElliottScoreAssessment(0, List.of());
            }
            pivots.add(new Pivot(index, "HIGH".equalsIgnoreCase(point.pivotType())
                    ? PivotType.HIGH : PivotType.LOW, point.price()));
        }
        if (pivots.size() < (correctionEnd ? 9 : 6)) {
            return new ElliottScoreAssessment(0, List.of());
        }
        TradeSignal tradeSignal = correctionEnd
                ? ("BULLISH".equals(structure.direction()) ? TradeSignal.BUY : TradeSignal.SELL)
                : ("BULLISH".equals(structure.direction()) ? TradeSignal.SELL : TradeSignal.BUY);
        CorrectionMetrics correction = correctionEnd
                ? new CorrectionMetrics(structure.correctionRetracement(), structure.waveCToARatio(),
                structure.correctionVariant())
                : null;
        V2Score score = v2Score(pattern, tradeSignal, detectionCandles, pivots, correction,
                structure.qualityScore());
        return new ElliottScoreAssessment(score.score(), score.reasons());
    }

    private CandlePattern historicalPattern(ElliottWaveStructure structure, boolean correctionEnd) {
        boolean bullish = "BULLISH".equals(structure.direction());
        if (correctionEnd) {
            return bullish ? bullishCorrectionPattern(structure.correctionVariant())
                    : bearishCorrectionPattern(structure.correctionVariant());
        }
        if (structure.impulseVariant() == ImpulseVariant.TRUNCATED_FIFTH) {
            return bullish ? CandlePattern.ELLIOTT_BULLISH_TRUNCATED_WAVE_V_END
                    : CandlePattern.ELLIOTT_BEARISH_TRUNCATED_WAVE_V_END;
        }
        return bullish ? CandlePattern.ELLIOTT_BULLISH_WAVE_V_END
                : CandlePattern.ELLIOTT_BEARISH_WAVE_V_END;
    }

    public java.util.Optional<ElliottWaveStructure> findLatestStructureForCycle(
            List<EnrichedCandle> historicalCandles,
            String cycleKey,
            ElliottSignalStage stage) {
        if (cycleKey == null || cycleKey.isBlank() || stage == null) {
            return java.util.Optional.empty();
        }
        return collectHistoricalWaveStructures(historicalCandles).stream()
                .filter(structure -> ElliottWaveSignalLifecyclePolicy.cycleKey(structure)
                        .filter(cycleKey::equals)
                        .isPresent())
                .filter(structure -> structure.correctionComplete()
                        == (stage == ElliottSignalStage.CORRECTION_END))
                .max(Comparator.comparingLong(this::terminalPointTimestamp)
                        .thenComparingLong(structure -> structure.confirmationTimestamp() == null
                                ? Long.MIN_VALUE
                                : structure.confirmationTimestamp())
                        .thenComparingInt(ElliottWaveStructure::qualityScore));
    }

    private List<ElliottWaveStructure> collectHistoricalWaveStructures(
            List<EnrichedCandle> historicalCandles) {
        if (historicalCandles == null || historicalCandles.size() < detectionRules.minimumCandles()) {
            return List.of();
        }
        // Each open Elliott signal of the stock looks up its cycle in the same structures.
        return AnalysisComputationScope.memo(List.of("elliott-historical-structures", settingsKey(), historicalCandles),
                () -> List.copyOf(computeHistoricalWaveStructures(historicalCandles)));
    }

    private List<ElliottWaveStructure> computeHistoricalWaveStructures(List<EnrichedCandle> historicalCandles) {
        List<EnrichedCandle> candles = ValidatedCandleWindow.latest(historicalCandles);
        if (candles.size() < detectionRules.minimumCandles()) {
            return List.of();
        }
        Map<String, ElliottWaveStructure> structuresByCycle = new LinkedHashMap<>();
        for (List<Pivot> pivots : findPivotSets(candles)) {
            List<StructureCandidate> candidates = new ArrayList<>();
            addConfirmedStructures(candles, pivots, candidates);
            addProvisionalBullishWaveVStructure(candles, pivots, candidates);
            addProvisionalBearishWaveVStructure(candles, pivots, candidates);
            addProvisionalBullishStructure(candles, pivots, candidates);
            addProvisionalBearishStructure(candles, pivots, candidates);
            candidates.stream()
                    .map(StructureCandidate::structure)
                    .filter(structure -> structure.qualityScore() >= detectionRules.minimumStructureQuality())
                    .forEach(structure -> mergeHistoricalStructure(structuresByCycle, structure));
        }
        return new ArrayList<>(structuresByCycle.values());
    }

    private long terminalPointTimestamp(ElliottWaveStructure structure) {
        if (structure == null || structure.points() == null || structure.points().isEmpty()
                || structure.points().getLast().timestamp() == null) {
            return Long.MIN_VALUE;
        }
        return structure.points().getLast().timestamp();
    }

    public java.util.Optional<ElliottWaveStructure> findStructureForSignal(
            List<EnrichedCandle> historicalCandles,
            CandlePattern pattern,
            Long signalTimestamp) {
        if (historicalCandles == null || pattern == null || signalTimestamp == null
                || !pattern.name().startsWith("ELLIOTT_")) {
            return java.util.Optional.empty();
        }
        List<EnrichedCandle> detectionHistory = ValidatedCandleWindow.latest(historicalCandles).stream()
                .filter(candle -> candle.timestamp() <= signalTimestamp)
                .sorted(Comparator.comparing(EnrichedCandle::timestamp))
                .toList();
        return findAllWaveStructures(detectionHistory).stream()
                .filter(structure -> matchesRecordedPattern(pattern, structure))
                .filter(structure -> structure.confirmationTimestamp() != null
                        && structure.confirmationTimestamp() <= signalTimestamp)
                .max(Comparator.comparingLong(ElliottWaveStructure::confirmationTimestamp)
                        .thenComparingInt(ElliottWaveStructure::qualityScore)
                        .thenComparingLong(structure -> structureSpan(structure)));
    }

    private boolean matchesRecordedPattern(CandlePattern pattern, ElliottWaveStructure structure) {
        String patternName = pattern.name();
        String expectedDirection = patternName.contains("BEARISH") ? "BEARISH" : "BULLISH";
        boolean expectedCorrection = patternName.endsWith("CORRECTION");
        if (!expectedDirection.equals(structure.direction())
                || expectedCorrection != structure.correctionComplete()) {
            return false;
        }
        if (patternName.contains("TRUNCATED")) {
            return structure.impulseVariant() == ImpulseVariant.TRUNCATED_FIFTH;
        }
        if (patternName.contains("EXPANDED_FLAT")) {
            return structure.correctionVariant() == CorrectionVariant.EXPANDED_FLAT;
        }
        if (patternName.contains("RUNNING_FLAT")) {
            return structure.correctionVariant() == CorrectionVariant.RUNNING_FLAT;
        }
        if (expectedCorrection) {
            return structure.correctionVariant() == CorrectionVariant.STANDARD;
        }
        return structure.impulseVariant() == ImpulseVariant.STANDARD;
    }

    private void mergeHistoricalStructure(Map<String, ElliottWaveStructure> structuresByCycle,
                                          ElliottWaveStructure structure) {
        ElliottWavePoint endpoint = structure.points().getLast();
        String key = structure.direction() + ':' + endpoint.label() + ':' + endpoint.timestamp();
        ElliottWaveStructure existing = structuresByCycle.get(key);
        if (existing == null
                || structure.qualityScore() > existing.qualityScore()
                || structure.qualityScore() == existing.qualityScore()
                && structureSpan(structure) > structureSpan(existing)) {
            structuresByCycle.put(key, structure);
        }
    }

    private void addConfirmedStructures(List<EnrichedCandle> candles,
                                        List<Pivot> pivots,
                                        List<StructureCandidate> structures) {
        addConfirmedStructures(candles, pivots, structures, true);
    }

    private void addConfirmedStructures(List<EnrichedCandle> candles, List<Pivot> pivots,
                                         List<StructureCandidate> structures, boolean requireTimely) {
        for (int start = 0; start + 8 < pivots.size(); start++) {
            List<Pivot> sequence = List.copyOf(pivots.subList(start, start + 9));
            if (matchesTypes(sequence, PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                    PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW)
                    && isBullishCorrectionComplete(sequence)) {
                addConfirmedStructure(candles, sequence, "BULLISH", true,
                        firstBullishReboundIndex(candles, sequence.get(8)), structures, requireTimely);
            }
            if (matchesTypes(sequence, PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                    PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH)
                    && isBearishCorrectionComplete(sequence)) {
                addConfirmedStructure(candles, sequence, "BEARISH", true,
                        firstBearishRejectionIndex(candles, sequence.get(8)), structures, requireTimely);
            }
        }
        for (int start = 0; start + 5 < pivots.size(); start++) {
            List<Pivot> sequence = List.copyOf(pivots.subList(start, start + 6));
            if (matchesTypes(sequence, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                    PivotType.HIGH, PivotType.LOW, PivotType.HIGH)
                    && isBullishImpulseComplete(sequence.get(0), sequence.get(1), sequence.get(2),
                    sequence.get(3), sequence.get(4), sequence.get(5))) {
                addConfirmedStructure(candles, sequence, "BULLISH", false,
                        firstBearishRejectionIndex(candles, sequence.get(5)), structures, requireTimely);
            }
            if (matchesTypes(sequence, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                    PivotType.LOW, PivotType.HIGH, PivotType.LOW)
                    && isBearishImpulseComplete(sequence.get(0), sequence.get(1), sequence.get(2),
                    sequence.get(3), sequence.get(4), sequence.get(5))) {
                addConfirmedStructure(candles, sequence, "BEARISH", false,
                        firstBullishReboundIndex(candles, sequence.get(5)), structures, requireTimely);
            }
        }
    }

    private void addConfirmedStructure(List<EnrichedCandle> candles,
                                       List<Pivot> sequence,
                                       String direction,
                                       boolean correctionComplete,
                                       int confirmationIndex,
                                       List<StructureCandidate> structures, boolean requireTimely) {
        Pivot endpoint = sequence.getLast();
        if (confirmationIndex < 0 || requireTimely && !isTimelyConfirmation(endpoint, confirmationIndex)) {
            return;
        }
        if (!assessCycleGrammar(candles, sequence).compatible()) return;
        int quality = structureQuality(candles, sequence, direction, correctionComplete);
        structures.add(new StructureCandidate(confirmationIndex,
                toStructure(direction, correctionComplete, candles, sequence, confirmationIndex, quality)));
    }

    private java.util.Optional<DetectedSignal> detectBullishImpulse(List<EnrichedCandle> candles,
                                                                    List<Pivot> pivots,
                                                                    EnrichedCandle current) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                PivotType.HIGH, PivotType.LOW);
        if (sequence.isEmpty()) {
            return java.util.Optional.empty();
        }

        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);

        if (!isBullishImpulseBase(wave0, wave1, wave2, wave3, wave4)) {
            return java.util.Optional.empty();
        }
        EnrichedCandle previous = candles.get(candles.size() - 2);
        double breakoutLevel = wave3.price() * (1.0 + detectionRules.breakoutBufferFraction());
        if (!isCurrentBullishBreakout(candles, wave4, breakoutLevel)) {
            return java.util.Optional.empty();
        }

        WaveEvidence evidence = bullishImpulseEvidence(candles, current, wave0, wave1, wave2, wave3, wave4);
        addPreliminaryImpulseTimingQuality(evidence, wave0, wave4);
        if (previous.close() > breakoutLevel) {
            evidence.reasons().add("breakout remains active on the latest candle with bullish follow-through");
        }
        return java.util.Optional.ofNullable(signal(
                CandlePattern.ELLIOTT_BULLISH_IMPULSE,
                TradeSignal.BUY,
                current,
                evidence,
                candles,
                sequence,
                null
        ));
    }

    private java.util.Optional<DetectedSignal> detectBearishImpulse(List<EnrichedCandle> candles,
                                                                    List<Pivot> pivots,
                                                                    EnrichedCandle current) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                PivotType.LOW, PivotType.HIGH);
        if (sequence.isEmpty()) {
            return java.util.Optional.empty();
        }

        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);

        if (!isBearishImpulseBase(wave0, wave1, wave2, wave3, wave4)) {
            return java.util.Optional.empty();
        }
        EnrichedCandle previous = candles.get(candles.size() - 2);
        double breakdownLevel = wave3.price() / (1.0 + detectionRules.breakoutBufferFraction());
        if (!isCurrentBearishBreakdown(candles, wave4, breakdownLevel)) {
            return java.util.Optional.empty();
        }

        WaveEvidence evidence = bearishImpulseEvidence(candles, current, wave0, wave1, wave2, wave3, wave4);
        addPreliminaryImpulseTimingQuality(evidence, wave0, wave4);
        if (previous.close() < breakdownLevel) {
            evidence.reasons().add("breakdown remains active on the latest candle with bearish follow-through");
        }
        return java.util.Optional.ofNullable(signal(
                CandlePattern.ELLIOTT_BEARISH_IMPULSE,
                TradeSignal.SELL,
                current,
                evidence,
                candles,
                sequence,
                null
        ));
    }

    private java.util.Optional<DetectedSignal> detectBullishWaveVEnd(List<EnrichedCandle> candles,
                                                                     List<Pivot> pivots,
                                                                     EnrichedCandle current) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                PivotType.HIGH, PivotType.LOW);
        if (sequence.isEmpty()) {
            return java.util.Optional.empty();
        }
        Pivot wave5 = highestPivotAfter(candles, sequence.get(4), candles.size() - 1);
        if (wave5 == null || !isBullishImpulseComplete(
                sequence.get(0), sequence.get(1), sequence.get(2), sequence.get(3), sequence.get(4), wave5)
                || !isCurrentBearishRejection(candles, wave5)) {
            return java.util.Optional.empty();
        }
        WaveEvidence evidence = bullishImpulseEvidence(
                candles, current, sequence.get(0), sequence.get(1), sequence.get(2), sequence.get(3), sequence.get(4));
        addCompletedImpulseQuality(evidence, sequence.get(0), sequence.get(3), wave5);
        boolean truncated = isTruncatedWaveFive(sequence.get(3), wave5);
        evidence.reasons().add(truncated
                ? "truncated bullish wave V ended below wave III with a current bearish reversal"
                : "bullish wave V ended with a current bearish reversal below the previous candle low");
        return java.util.Optional.ofNullable(signal(
                truncated ? CandlePattern.ELLIOTT_BULLISH_TRUNCATED_WAVE_V_END
                        : CandlePattern.ELLIOTT_BULLISH_WAVE_V_END,
                TradeSignal.SELL,
                current,
                evidence,
                candles,
                withPivot(sequence, wave5),
                null
        ));
    }

    private java.util.Optional<DetectedSignal> detectBearishWaveVEnd(List<EnrichedCandle> candles,
                                                                     List<Pivot> pivots,
                                                                     EnrichedCandle current) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                PivotType.LOW, PivotType.HIGH);
        if (sequence.isEmpty()) {
            return java.util.Optional.empty();
        }
        Pivot wave5 = lowestPivotAfter(candles, sequence.get(4), candles.size() - 1);
        if (wave5 == null || !isBearishImpulseComplete(
                sequence.get(0), sequence.get(1), sequence.get(2), sequence.get(3), sequence.get(4), wave5)
                || !isCurrentBullishRebound(candles, wave5)) {
            return java.util.Optional.empty();
        }
        WaveEvidence evidence = bearishImpulseEvidence(
                candles, current, sequence.get(0), sequence.get(1), sequence.get(2), sequence.get(3), sequence.get(4));
        addCompletedImpulseQuality(evidence, sequence.get(0), sequence.get(3), wave5);
        boolean truncated = isTruncatedWaveFive(sequence.get(3), wave5);
        evidence.reasons().add(truncated
                ? "truncated bearish wave V ended above wave III with a current bullish reversal"
                : "bearish wave V ended with a current bullish reversal above the previous candle high");
        return java.util.Optional.ofNullable(signal(
                truncated ? CandlePattern.ELLIOTT_BEARISH_TRUNCATED_WAVE_V_END
                        : CandlePattern.ELLIOTT_BEARISH_WAVE_V_END,
                TradeSignal.BUY,
                current,
                evidence,
                candles,
                withPivot(sequence, wave5),
                null
        ));
    }

    private java.util.Optional<DetectedSignal> detectBullishCorrection(List<EnrichedCandle> candles,
                                                                       List<Pivot> pivots,
                                                                       EnrichedCandle current) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH);
        if (sequence.isEmpty()) {
            return java.util.Optional.empty();
        }

        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);
        Pivot wave5 = sequence.get(5);
        Pivot waveA = sequence.get(6);
        Pivot waveB = sequence.get(7);
        Pivot waveC = lowestPivotAfter(candles, waveB, candles.size() - 1);

        if (waveC == null || !isBullishCorrectionComplete(List.of(
                wave0, wave1, wave2, wave3, wave4, wave5, waveA, waveB, waveC))) {
            return java.util.Optional.empty();
        }
        List<Pivot> complete = List.of(wave0, wave1, wave2, wave3, wave4, wave5, waveA, waveB, waveC);
        CorrectionMetrics correction = correctionMetrics(complete, "BULLISH");

        if (!isCurrentBullishRebound(candles, waveC)) {
            return java.util.Optional.empty();
        }

        WaveEvidence evidence = correctionEvidence(current, true, correction);
        addCompletedImpulseCautions(evidence, wave0, wave1, wave2, wave3, wave4, wave5);
        evidence.reasons().add("bullish five-wave structure completed before distinct A, B and C correction legs");
        evidence.reasons().add("wave C ended with a current close back above the previous candle high");
        return java.util.Optional.ofNullable(signal(
                bullishCorrectionPattern(correction.variant()),
                TradeSignal.BUY,
                current,
                evidence,
                candles,
                complete,
                correction
        ));
    }

    private java.util.Optional<DetectedSignal> detectBearishCorrection(List<EnrichedCandle> candles,
                                                                       List<Pivot> pivots,
                                                                       EnrichedCandle current) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW);
        if (sequence.isEmpty()) {
            return java.util.Optional.empty();
        }

        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);
        Pivot wave5 = sequence.get(5);
        Pivot waveA = sequence.get(6);
        Pivot waveB = sequence.get(7);
        Pivot waveC = highestPivotAfter(candles, waveB, candles.size() - 1);

        if (waveC == null || !isBearishCorrectionComplete(List.of(
                wave0, wave1, wave2, wave3, wave4, wave5, waveA, waveB, waveC))) {
            return java.util.Optional.empty();
        }
        List<Pivot> complete = List.of(wave0, wave1, wave2, wave3, wave4, wave5, waveA, waveB, waveC);
        CorrectionMetrics correction = correctionMetrics(complete, "BEARISH");

        if (!isCurrentBearishRejection(candles, waveC)) {
            return java.util.Optional.empty();
        }

        WaveEvidence evidence = correctionEvidence(current, false, correction);
        addCompletedImpulseCautions(evidence, wave0, wave1, wave2, wave3, wave4, wave5);
        evidence.reasons().add("bearish five-wave structure completed before distinct A, B and C correction legs");
        evidence.reasons().add("wave C ended with a current close back below the previous candle low");
        return java.util.Optional.ofNullable(signal(
                bearishCorrectionPattern(correction.variant()),
                TradeSignal.SELL,
                current,
                evidence,
                candles,
                complete,
                correction
        ));
    }

    private boolean isCurrentBullishBreakout(List<EnrichedCandle> candles, Pivot wave4, double breakoutLevel) {
        int currentIndex = candles.size() - 1;
        int breakoutIndex = firstCandleIndexAfterPivot(candles, wave4, candle -> candle.close() > breakoutLevel);
        if (!isPresentSignalIndex(currentIndex, breakoutIndex)) {
            return false;
        }
        if (breakoutIndex == currentIndex) {
            return true;
        }
        EnrichedCandle current = candles.get(currentIndex);
        EnrichedCandle previous = candles.get(currentIndex - 1);
        return current.close() > breakoutLevel
                && (current.close() >= previous.close() || current.high() > previous.high());
    }

    private boolean isCurrentBearishBreakdown(List<EnrichedCandle> candles, Pivot wave4, double breakdownLevel) {
        int currentIndex = candles.size() - 1;
        int breakdownIndex = firstCandleIndexAfterPivot(candles, wave4, candle -> candle.close() < breakdownLevel);
        if (!isPresentSignalIndex(currentIndex, breakdownIndex)) {
            return false;
        }
        if (breakdownIndex == currentIndex) {
            return true;
        }
        EnrichedCandle current = candles.get(currentIndex);
        EnrichedCandle previous = candles.get(currentIndex - 1);
        return current.close() < breakdownLevel
                && (current.close() <= previous.close() || current.low() < previous.low());
    }

    private boolean isCurrentBullishRebound(List<EnrichedCandle> candles, Pivot correctionLow) {
        int currentIndex = candles.size() - 1;
        int reboundIndex = firstBullishReboundIndex(candles, correctionLow);
        if (!isTimelyConfirmation(correctionLow, reboundIndex)) return false;
        if (!isPresentSignalIndex(currentIndex, reboundIndex)) {
            return false;
        }
        if (reboundIndex == currentIndex) {
            return true;
        }
        EnrichedCandle current = candles.get(currentIndex);
        EnrichedCandle previous = candles.get(currentIndex - 1);
        return current.close() >= previous.close() || current.high() > previous.high();
    }

    private boolean isCurrentBearishRejection(List<EnrichedCandle> candles, Pivot correctionHigh) {
        int currentIndex = candles.size() - 1;
        int rejectionIndex = firstBearishRejectionIndex(candles, correctionHigh);
        if (!isTimelyConfirmation(correctionHigh, rejectionIndex)) return false;
        if (!isPresentSignalIndex(currentIndex, rejectionIndex)) {
            return false;
        }
        if (rejectionIndex == currentIndex) {
            return true;
        }
        EnrichedCandle current = candles.get(currentIndex);
        EnrichedCandle previous = candles.get(currentIndex - 1);
        return current.close() <= previous.close() || current.low() < previous.low();
    }

    private boolean isPresentSignalIndex(int currentIndex, int signalIndex) {
        return signalIndex >= 0
                && currentIndex - signalIndex <= presentSignalLookbackCandles;
    }

    private void addProvisionalBullishStructure(List<EnrichedCandle> candles,
                                                List<Pivot> pivots,
                                                List<StructureCandidate> structures) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH);
        if (sequence.isEmpty()) {
            return;
        }
        Pivot waveC = lowestPivotAfter(candles, sequence.get(7), candles.size() - 1);
        if (waveC == null) {
            return;
        }
        List<Pivot> complete = new ArrayList<>(sequence);
        complete.add(waveC);
        int confirmationIndex = firstBullishReboundIndex(candles, waveC);
        if (isBullishCorrectionComplete(complete) && hasTimelyBullishRebound(candles, waveC)) {
            int quality = structureQuality(candles, complete, "BULLISH", true);
            structures.add(new StructureCandidate(confirmationIndex,
                    toStructure("BULLISH", true, candles, complete, confirmationIndex, quality)));
        }
    }

    private void addProvisionalBearishStructure(List<EnrichedCandle> candles,
                                                List<Pivot> pivots,
                                                List<StructureCandidate> structures) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                PivotType.LOW, PivotType.HIGH, PivotType.LOW, PivotType.HIGH, PivotType.LOW);
        if (sequence.isEmpty()) {
            return;
        }
        Pivot waveC = highestPivotAfter(candles, sequence.get(7), candles.size() - 1);
        if (waveC == null) {
            return;
        }
        List<Pivot> complete = new ArrayList<>(sequence);
        complete.add(waveC);
        int confirmationIndex = firstBearishRejectionIndex(candles, waveC);
        if (isBearishCorrectionComplete(complete) && hasTimelyBearishRejection(candles, waveC)) {
            int quality = structureQuality(candles, complete, "BEARISH", true);
            structures.add(new StructureCandidate(confirmationIndex,
                    toStructure("BEARISH", true, candles, complete, confirmationIndex, quality)));
        }
    }

    private void addProvisionalBullishWaveVStructure(List<EnrichedCandle> candles,
                                                      List<Pivot> pivots,
                                                      List<StructureCandidate> structures) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.LOW, PivotType.HIGH, PivotType.LOW,
                PivotType.HIGH, PivotType.LOW);
        if (sequence.isEmpty()) {
            return;
        }
        Pivot wave5 = highestPivotAfter(candles, sequence.get(4), candles.size() - 1);
        if (wave5 == null || !isBullishImpulseComplete(
                sequence.get(0), sequence.get(1), sequence.get(2), sequence.get(3), sequence.get(4), wave5)
                || !hasTimelyBearishRejection(candles, wave5)) {
            return;
        }
        List<Pivot> complete = new ArrayList<>(sequence);
        complete.add(wave5);
        int confirmationIndex = firstBearishRejectionIndex(candles, wave5);
        int quality = structureQuality(candles, complete, "BULLISH", false);
        structures.add(new StructureCandidate(confirmationIndex,
                toStructure("BULLISH", false, candles, complete, confirmationIndex, quality)));
    }

    private void addProvisionalBearishWaveVStructure(List<EnrichedCandle> candles,
                                                      List<Pivot> pivots,
                                                      List<StructureCandidate> structures) {
        List<Pivot> sequence = lastAlternating(pivots, PivotType.HIGH, PivotType.LOW, PivotType.HIGH,
                PivotType.LOW, PivotType.HIGH);
        if (sequence.isEmpty()) {
            return;
        }
        Pivot wave5 = lowestPivotAfter(candles, sequence.get(4), candles.size() - 1);
        if (wave5 == null || !isBearishImpulseComplete(
                sequence.get(0), sequence.get(1), sequence.get(2), sequence.get(3), sequence.get(4), wave5)
                || !hasTimelyBullishRebound(candles, wave5)) {
            return;
        }
        List<Pivot> complete = new ArrayList<>(sequence);
        complete.add(wave5);
        int confirmationIndex = firstBullishReboundIndex(candles, wave5);
        int quality = structureQuality(candles, complete, "BEARISH", false);
        structures.add(new StructureCandidate(confirmationIndex,
                toStructure("BEARISH", false, candles, complete, confirmationIndex, quality)));
    }

    private List<ElliottWaveStructure> selectNonOverlappingStructures(List<ElliottWaveStructure> structures) {
        List<ElliottWaveStructure> ranked = structures.stream()
                .sorted(Comparator.comparingInt(ElliottWaveStructure::qualityScore).reversed()
                        .thenComparing(ElliottWaveStructure::correctionComplete, Comparator.reverseOrder())
                        .thenComparing(Comparator.comparingLong(this::structureSpan).reversed()))
                .toList();
        List<ElliottWaveStructure> selected = new ArrayList<>();
        for (ElliottWaveStructure candidate : ranked) {
            boolean materiallyOverlaps = selected.stream()
                    .anyMatch(existing -> overlapRatio(candidate, existing)
                            > detectionRules.maximumStructureOverlapFraction());
            if (!materiallyOverlaps) {
                selected.add(candidate);
            }
        }
        return selected.stream()
                .sorted(Comparator.comparing(structure -> structure.points().getFirst().timestamp()))
                .toList();
    }

    private double overlapRatio(ElliottWaveStructure first, ElliottWaveStructure second) {
        long firstStart = first.points().getFirst().timestamp();
        long firstEnd = first.points().getLast().timestamp();
        long secondStart = second.points().getFirst().timestamp();
        long secondEnd = second.points().getLast().timestamp();
        long overlap = Math.max(0L, Math.min(firstEnd, secondEnd) - Math.max(firstStart, secondStart));
        long shorterSpan = Math.max(1L, Math.min(firstEnd - firstStart, secondEnd - secondStart));
        return overlap / (double) shorterSpan;
    }

    private long structureSpan(ElliottWaveStructure structure) {
        return Math.max(0L,
                structure.points().getLast().timestamp() - structure.points().getFirst().timestamp());
    }

    private record StructureCandidate(int completionIndex, ElliottWaveStructure structure) {
    }
}
