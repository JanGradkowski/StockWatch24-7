package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.service.CandlePatternDetectionService.DetectedSignal;

import java.util.ArrayList;
import java.util.List;

/**
 * Scores a count and turns pivots into the structures and signals the detector reports.
 */
abstract class ElliottWaveScoring extends ElliottSubdivisionSearch {
    ElliottWaveScoring(int presentSignalLookbackCandles, ScoringModel scoringModel, DetectionRules detectionRules) {
        super(presentSignalLookbackCandles, scoringModel, detectionRules);
    }

    ElliottWaveStructure toStructure(String direction,
                                              boolean correctionComplete,
                                              List<EnrichedCandle> candles,
                                              List<Pivot> pivots,
                                              int confirmationIndex,
                                              int qualityScore) {
        String[] labels = {"", "I", "II", "III", "IV", "V", "A", "B", "C"};
        List<ElliottWavePoint> points = new ArrayList<>();
        for (int index = 0; index < pivots.size(); index++) {
            Pivot pivot = pivots.get(index);
            points.add(new ElliottWavePoint(
                    labels[index],
                    candles.get(pivot.index()).timestamp(),
                    pivot.price(),
                    pivot.type().name()));
        }
        Long confirmationTimestamp = confirmationIndex >= 0 && confirmationIndex < candles.size()
                ? candles.get(confirmationIndex).timestamp()
                : null;
        double waveTwoRetracement = safeRatio(
                Math.abs(pivots.get(1).price() - pivots.get(2).price()),
                Math.abs(pivots.get(1).price() - pivots.get(0).price()));
        double waveThreeToOneRatio = safeRatio(
                Math.abs(pivots.get(3).price() - pivots.get(2).price()),
                Math.abs(pivots.get(1).price() - pivots.get(0).price()));
        double waveFourRetracement = safeRatio(
                Math.abs(pivots.get(3).price() - pivots.get(4).price()),
                Math.abs(pivots.get(3).price() - pivots.get(2).price()));
        ImpulseVariant impulseVariant = isTruncatedWaveFive(pivots.get(3), pivots.get(5))
                ? ImpulseVariant.TRUNCATED_FIFTH
                : ImpulseVariant.STANDARD;
        CorrectionMetrics correction = correctionComplete
                ? correctionMetrics(pivots, direction)
                : new CorrectionMetrics(0.0, 0.0, CorrectionVariant.NONE);
        List<String> qualityWarnings = new ArrayList<>(structureQualityWarnings(
                pivots, waveTwoRetracement, waveThreeToOneRatio, waveFourRetracement, correction));
        return new ElliottWaveStructure(direction, correctionComplete, List.copyOf(points),
                confirmationTimestamp, qualityScore, waveTwoRetracement, isDeepWaveTwo(waveTwoRetracement),
                waveThreeToOneRatio, waveFourRetracement, impulseVariant, correction.variant(),
                correction.retracement(), correction.waveCToARatio(), qualityWarnings, assessCycleGrammar(candles, pivots));
    }

    GrammarAssessment assessCycleGrammar(List<EnrichedCandle> candles, List<Pivot> pivots) {
        String[] labels = {"", "I", "II", "III", "IV", "V", "A", "B", "C"};
        List<ElliottWavePoint> points = new ArrayList<>();
        for(int i=0;i<pivots.size();i++) {
            Pivot p = pivots.get(i);
            points.add(new ElliottWavePoint(labels[i], candles.get(p.index()).timestamp(), p.price(), p.type().name()));
        }
        boolean flat = pivots.size() == 9 && Math.abs(pivots.get(7).price()-pivots.get(6).price())
                >= .9 * Math.abs(pivots.get(6).price()-pivots.get(5).price());
        return assessGrammar(candles, flat ? "Impulse with flat" : "Impulse with zigzag", points);
    }

    DetectedSignal signal(CandlePattern pattern,
                                  TradeSignal tradeSignal,
                                  EnrichedCandle current,
                                  WaveEvidence evidence,
                                  List<EnrichedCandle> candles,
                                  List<Pivot> pivots,
                                  CorrectionMetrics correction) {
        GrammarAssessment grammar = assessCycleGrammar(candles, pivots);
        if (!grammar.compatible()) return null;
        int eligibilityScore = clampScore(evidence.score());
        boolean actionableEnding = pattern.name().endsWith("WAVE_V_END")
                || pattern.name().endsWith("CORRECTION");
        V2Score categoryBreakdown = actionableEnding
                ? v2Score(pattern, tradeSignal, candles, pivots, correction, eligibilityScore)
                : null;
        V2Score v2 = categoryBreakdown != null && scoringModel == ScoringModel.V2
                ? categoryBreakdown
                : new V2Score(eligibilityScore, List.copyOf(evidence.reasons()));
        List<String> reasons = new ArrayList<>(v2.reasons());
        reasons.add(grammar.description());
        if (scoringModel == ScoringModel.V2) {
            reasons.add("V1 detection eligibility: " + eligibilityScore
                    + "/100 (audit only; it selected and qualified the wave but is not part of the V2 total)");
        } else if (categoryBreakdown != null) {
            // Keep V1 as the detector/audit score while persisting category totals that
            // the account-level display profile can safely reweight later.
            reasons.addAll(categoryBreakdown.reasons());
        }

        return new DetectedSignal(
                pattern,
                tradeSignal,
                classifyStrength(v2.score()),
                v2.score(),
                reasons,
                current.timestamp(),
                current.close(),
                eligibilityScore,
                candles.get(pivots.getFirst().index()).timestamp()
        );
    }

    List<Pivot> withPivot(List<Pivot> pivots, Pivot pivot) {
        List<Pivot> result = new ArrayList<>(pivots);
        result.add(pivot);
        return List.copyOf(result);
    }

    V2Score v2Score(CandlePattern pattern,
                            TradeSignal tradeSignal,
                            List<EnrichedCandle> candles,
                            List<Pivot> pivots,
                            CorrectionMetrics correction,
                            int eligibilityScore) {
        boolean correctionEnd = pattern.name().endsWith("CORRECTION");
        boolean waveVEnd = pattern.name().endsWith("WAVE_V_END");
        boolean bullishImpulse = pivots.getFirst().type() == PivotType.LOW;
        List<String> reasons = new ArrayList<>();

        CategoryScore structure = structuralV2(pivots, correctionEnd, pattern, eligibilityScore);
        reasons.add(structure.reason("Structural / pivot quality"));
        CategoryScore proportions = proportionV2(pivots, correctionEnd, correction);
        reasons.add(proportions.reason("Fibonacci / proportion / alternation"));
        CategoryScore momentum = momentumV2(candles, pivots, tradeSignal, waveVEnd, bullishImpulse);
        reasons.add(momentum.reason("Momentum / divergence"));
        CategoryScore confirmation = confirmationV2(candles, tradeSignal);
        reasons.add(confirmation.reason("Stage-specific confirmation"));
        CategoryScore levels = levelsV2(candles, pivots, tradeSignal, waveVEnd);
        reasons.add(levels.reason("Support / resistance / trend context"));
        CategoryScore volume = volumeV2(candles, pivots, waveVEnd);
        reasons.add(volume.reason("Volume confirmation"));
        CategoryScore timing = timingV2(pivots, correctionEnd);
        reasons.add(timing.reason("Timing / count stability"));

        int score = structure.earned() + proportions.earned() + momentum.earned()
                + confirmation.earned() + levels.earned() + volume.earned() + timing.earned();
        return new V2Score(clampScore(score), List.copyOf(reasons));
    }

    private CategoryScore structuralV2(List<Pivot> pivots,
                                       boolean correctionEnd,
                                       CandlePattern pattern,
                                       int eligibilityScore) {
        int points = correctionEnd ? 6 : 18;
        List<String> details = new ArrayList<>();
        details.add("all mandatory endpoint rules passed (+" + (correctionEnd ? 6 : 18)
                + "/" + (correctionEnd ? 6 : 18) + ")");
        double wave1 = Math.abs(pivots.get(1).price() - pivots.get(0).price());
        double wave3 = Math.abs(pivots.get(3).price() - pivots.get(2).price());
        if (correctionEnd) {
            int prior = Math.max(0, Math.min(16,
                    (int) Math.round((eligibilityScore - detectionRules.minimumSignalConfidence())
                            * 16.0 / 25.0)));
            points += prior;
            details.add("frozen V1 qualification retained as a structural prior (+" + prior + "/16)");
            if (wave3 >= wave1) {
                points += 2;
                details.add("wave III is at least as long as wave I (+2)");
            }
            points += 3;
            details.add("distinct A, B and C pivots completed (+3)");
            if (!pattern.name().contains("EXPANDED_FLAT") && !pattern.name().contains("RUNNING_FLAT")) {
                points += 1;
                details.add("standard correction geometry (+1)");
            }
            if (pivots.get(5).index() - pivots.get(0).index()
                    >= detectionRules.minimumImpulseSpanCandles()) {
                points += 2;
                details.add("motive structure has sufficient span (+2)");
            }
        } else {
            if (wave3 >= wave1) {
                points += 5;
                details.add("wave III is at least as long as wave I (+5)");
            }
            if (!pattern.name().contains("TRUNCATED")) {
                points += 3;
                details.add("wave V exceeded wave III (+3)");
            }
            if (pivots.get(5).index() - pivots.get(0).index()
                    >= detectionRules.minimumImpulseSpanCandles()) {
                points += 2;
                details.add("five-wave structure has sufficient span (+2)");
            }
            if (minimumLegSpan(pivots, 5) >= detectionRules.minimumLegSpanCandles()) {
                points += 2;
                details.add("every motive leg has stable spacing (+2)");
            }
        }
        return new CategoryScore(Math.min(30, points), 30, String.join("; ", details));
    }

    private CategoryScore proportionV2(List<Pivot> pivots,
                                       boolean correctionEnd,
                                       CorrectionMetrics correction) {
        double wave1 = Math.abs(pivots.get(1).price() - pivots.get(0).price());
        double wave3 = Math.abs(pivots.get(3).price() - pivots.get(2).price());
        double wave2 = safeRatio(Math.abs(pivots.get(1).price() - pivots.get(2).price()), wave1);
        double wave4 = safeRatio(Math.abs(pivots.get(3).price() - pivots.get(4).price()), wave3);
        int points = 0;
        List<String> details = new ArrayList<>();
        if (correctionEnd) {
            points += zonePoints(correction.retracement(), detectionRules.correctionCommonMinRetracement(),
                    detectionRules.correctionCommonMaxRetracement(),
                    detectionRules.correctionPreferredMinRetracement(),
                    detectionRules.correctionPreferredMaxRetracement(), 6, 4, "ABC retracement", details);
            points += zonePoints(correction.waveCToARatio(), detectionRules.waveCCommonMinRatio(),
                    detectionRules.waveCCommonMaxRatio(), detectionRules.waveCPreferredMinRatio(),
                    detectionRules.waveCPreferredMaxRatio(), 6, 4, "wave C versus A", details);
            points += zonePoints(wave2, detectionRules.waveTwoCommonMinRetracement(),
                    detectionRules.waveTwoCommonMaxRetracement(),
                    detectionRules.waveTwoPreferredMinRetracement(),
                    detectionRules.waveTwoPreferredMaxRetracement(),
                    3, 2, "wave II", details);
            points += zonePoints(wave4, detectionRules.waveFourCommonMinRetracement(),
                    detectionRules.waveFourCommonMaxRetracement(),
                    detectionRules.waveFourPreferredMinRetracement(),
                    detectionRules.waveFourPreferredMaxRetracement(),
                    3, 2, "wave IV", details);
            if (Math.abs(wave2 - wave4) >= 0.12) {
                points += 2;
                details.add("waves II and IV show alternation (+2)");
            }
        } else {
            points += zonePoints(wave2, detectionRules.waveTwoCommonMinRetracement(),
                    detectionRules.waveTwoCommonMaxRetracement(),
                    detectionRules.waveTwoPreferredMinRetracement(),
                    detectionRules.waveTwoPreferredMaxRetracement(),
                    5, 3, "wave II", details);
            points += zonePoints(wave4, detectionRules.waveFourCommonMinRetracement(),
                    detectionRules.waveFourCommonMaxRetracement(),
                    detectionRules.waveFourPreferredMinRetracement(),
                    detectionRules.waveFourPreferredMaxRetracement(),
                    5, 3, "wave IV", details);
            if (Math.abs(wave2 - wave4) >= 0.12) {
                points += 4;
                details.add("waves II and IV show alternation (+4)");
            } else {
                points += 2;
                details.add("waves II and IV have limited alternation (+2)");
            }
            double waveThreeRatio = safeRatio(wave3, wave1);
            if (between(waveThreeRatio, 1.0, 2.618)) {
                points += 3;
                details.add("wave III proportion is typical (+3)");
            }
            double wave5 = Math.abs(pivots.get(5).price() - pivots.get(4).price());
            if (between(safeRatio(wave5, wave1), 0.382, 2.618)) {
                points += 3;
                details.add("wave V proportion is plausible (+3)");
            }
        }
        return new CategoryScore(Math.min(20, points), 20,
                details.isEmpty() ? "no common proportion zones were met" : String.join("; ", details));
    }

    private int zonePoints(double value,
                           double commonMin,
                           double commonMax,
                           double normalMin,
                           double normalMax,
                           int commonPoints,
                           int normalPoints,
                           String label,
                           List<String> details) {
        if (between(value, commonMin, commonMax)) {
            details.add(label + " is in its common zone (+" + commonPoints + ")");
            return commonPoints;
        }
        if (between(value, normalMin, normalMax)) {
            details.add(label + " is within normal bounds (+" + normalPoints + ")");
            return normalPoints;
        }
        return 0;
    }

    private CategoryScore momentumV2(List<EnrichedCandle> candles,
                                     List<Pivot> pivots,
                                     TradeSignal tradeSignal,
                                     boolean waveVEnd,
                                     boolean bullishImpulse) {
        int points = 0;
        List<String> details = new ArrayList<>();
        Pivot comparison = waveVEnd ? pivots.get(3) : pivots.get(6);
        Pivot terminal = pivots.getLast();
        EnrichedCandle earlier = candles.get(comparison.index());
        EnrichedCandle later = candles.get(terminal.index());
        boolean terminalIsHigh = terminal.type() == PivotType.HIGH;
        if (diverges(earlier.rsi(), later.rsi(), terminalIsHigh)) {
            points += waveVEnd ? 6 : 5;
            details.add("RSI divergence appears at the terminal pivot (+" + (waveVEnd ? 6 : 5) + ")");
        }
        if (diverges(earlier.macdHistogram(), later.macdHistogram(), terminalIsHigh)) {
            points += waveVEnd ? 5 : 4;
            details.add("MACD histogram divergence appears at the terminal pivot (+" + (waveVEnd ? 5 : 4) + ")");
        }
        EnrichedCandle current = candles.getLast();
        EnrichedCandle previous = candles.get(candles.size() - 2);
        if (movesWithSignal(previous.rsi(), current.rsi(), tradeSignal)) {
            points += 2;
            details.add("RSI turned with the signal (+2)");
        }
        if (movesWithSignal(previous.macdHistogram(), current.macdHistogram(), tradeSignal)) {
            points += 2;
            details.add("MACD histogram turned with the signal (+2)");
        }
        if (!waveVEnd && isAvailable(current.rsi())
                && (tradeSignal == TradeSignal.BUY ? current.rsi() < 70 : current.rsi() > 30)) {
            points += 2;
            details.add("reversal is not momentum-exhausted (+2)");
        }
        return new CategoryScore(Math.min(15, points), 15,
                details.isEmpty() ? "no momentum divergence or turn was confirmed" : String.join("; ", details));
    }

    private boolean diverges(double earlier, double later, boolean terminalIsHigh) {
        return isAvailable(earlier) && isAvailable(later)
                && (terminalIsHigh ? later < earlier : later > earlier);
    }

    private boolean movesWithSignal(double previous, double current, TradeSignal signal) {
        return isAvailable(previous) && isAvailable(current)
                && (signal == TradeSignal.BUY ? current > previous : current < previous);
    }

    private CategoryScore confirmationV2(List<EnrichedCandle> candles, TradeSignal signal) {
        EnrichedCandle current = candles.getLast();
        EnrichedCandle previous = candles.get(candles.size() - 2);
        int points = 7;
        List<String> details = new ArrayList<>();
        details.add("close broke the prior candle extreme (+7)");
        if (signal == TradeSignal.BUY ? current.close() > current.open() : current.close() < current.open()) {
            points += 3;
            details.add("confirmation candle closed in the signal direction (+3)");
        }
        double range = current.high() - current.low();
        if (range > 0.0) {
            double closeLocation = (current.close() - current.low()) / range;
            if (signal == TradeSignal.BUY ? closeLocation >= 0.65 : closeLocation <= 0.35) {
                points += 3;
                details.add("close finished decisively within its range (+3)");
            }
        }
        if (isAvailable(current.fastEma())
                && (signal == TradeSignal.BUY ? current.close() > current.fastEma() : current.close() < current.fastEma())) {
            points += 2;
            details.add("close confirmed through the fast EMA (+2)");
        }
        return new CategoryScore(Math.min(15, points), 15, String.join("; ", details));
    }

    private CategoryScore levelsV2(List<EnrichedCandle> candles,
                                   List<Pivot> pivots,
                                   TradeSignal signal,
                                   boolean waveVEnd) {
        EnrichedCandle current = candles.getLast();
        EnrichedCandle terminal = candles.get(pivots.getLast().index());
        int points = 0;
        List<String> details = new ArrayList<>();
        if (waveVEnd) {
            if (isAvailable(terminal.upperBollinger()) && isAvailable(terminal.lowerBollinger())
                    && (signal == TradeSignal.SELL ? terminal.high() >= terminal.upperBollinger()
                    : terminal.low() <= terminal.lowerBollinger())) {
                points += 4;
                details.add("wave V tested an outer Bollinger band (+4)");
            }
            if (isAvailable(current.upperBollinger()) && isAvailable(current.lowerBollinger())
                    && current.close() < current.upperBollinger() && current.close() > current.lowerBollinger()) {
                points += 2;
                details.add("confirmation closed back inside the bands (+2)");
            }
            if (isAvailable(terminal.longSma()) && isAvailable(terminal.atr()) && terminal.atr() > 0
                    && Math.abs(terminal.close() - terminal.longSma()) >= terminal.atr() * 2.0) {
                points += 2;
                details.add("terminal price was extended from the long trend (+2)");
            }
        } else {
            if (isAvailable(current.fastEma())
                    && (signal == TradeSignal.BUY ? current.close() > current.fastEma() : current.close() < current.fastEma())) {
                points += 3;
                details.add("close aligned with the fast EMA (+3)");
            }
            if (isAvailable(current.slowEma())
                    && (signal == TradeSignal.BUY ? current.close() > current.slowEma() : current.close() < current.slowEma())) {
                points += 3;
                details.add("close aligned with the slow EMA (+3)");
            }
            if (isAvailable(terminal.upperBollinger()) && isAvailable(terminal.lowerBollinger())
                    && (signal == TradeSignal.BUY ? terminal.low() <= terminal.lowerBollinger()
                    : terminal.high() >= terminal.upperBollinger())) {
                points += 2;
                details.add("wave C tested an outer volatility level (+2)");
            }
        }
        if (isAvailable(current.rollingVwap())
                && (signal == TradeSignal.BUY ? current.close() > current.rollingVwap()
                : current.close() < current.rollingVwap())) {
            points += 2;
            details.add("close confirmed on the signal side of rolling VWAP (+2)");
        }
        return new CategoryScore(Math.min(10, points), 10,
                details.isEmpty() ? "no additional level confluence was present" : String.join("; ", details));
    }

    private CategoryScore volumeV2(List<EnrichedCandle> candles,
                                   List<Pivot> pivots,
                                   boolean waveVEnd) {
        EnrichedCandle current = candles.getLast();
        EnrichedCandle terminal = candles.get(pivots.getLast().index());
        EnrichedCandle comparison = candles.get((waveVEnd ? pivots.get(3) : pivots.get(6)).index());
        int points = 0;
        List<String> details = new ArrayList<>();
        if (isAvailable(comparison.volume()) && terminal.volume() <= comparison.volume()) {
            points += waveVEnd ? 3 : 2;
            details.add("terminal-leg volume did not expand versus the comparison pivot (+"
                    + (waveVEnd ? 3 : 2) + ")");
        }
        if (isAvailable(current.averageVolume()) && current.averageVolume() > 0.0
                && current.volume() >= current.averageVolume() * 1.2) {
            points += waveVEnd ? 2 : 3;
            details.add("confirmation volume was at least 1.2x average (+" + (waveVEnd ? 2 : 3) + ")");
        }
        return new CategoryScore(Math.min(5, points), 5,
                details.isEmpty() ? "volume supplied no additional confirmation" : String.join("; ", details));
    }

    private CategoryScore timingV2(List<Pivot> pivots, boolean correctionEnd) {
        int points = 0;
        List<String> details = new ArrayList<>();
        if (pivots.get(5).index() - pivots.get(0).index()
                >= detectionRules.minimumImpulseSpanCandles()) {
            points += 3;
            details.add("motive count spans enough candles (+3)");
        }
        int lastLeg = correctionEnd ? 8 : 5;
        if (minimumLegSpan(pivots, lastLeg) >= detectionRules.minimumLegSpanCandles()) {
            points += 2;
            details.add("terminal count has no compressed one-candle leg (+2)");
        }
        return new CategoryScore(points, 5,
                details.isEmpty() ? "the count is temporally compressed" : String.join("; ", details));
    }

    record V2Score(int score, List<String> reasons) {
    }

    private record CategoryScore(int earned, int maximum, String details) {
        private String reason(String category) {
            return category + " +" + earned + "/" + maximum + ": " + details;
        }
    }
}
