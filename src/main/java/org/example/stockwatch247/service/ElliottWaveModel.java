package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.TradeSignal;

import java.util.List;

/**
 * What the Elliott wave detector works with: its settings and the structures it reports.
 * The detector is one class in layers, each using only the ones below it: this one, {@link ElliottWaveRules},
 * {@link ElliottPivotFinder}, {@link ElliottSubdivisionCandidates}, {@link ElliottSubdivisionSearch}, {@link ElliottWaveScoring},
 * {@link ElliottDevelopingSearch} and {@link ElliottWaveDetectionService}. They are layers and not separate services
 * because one count's memos, kept per thread, are shared by all of them.
 */
public abstract class ElliottWaveModel {
    public static final String SETUP_SCORE_VERSION = "ELLIOTT_V1";
    public static final String DETECTION_RULE_VERSION = "ELLIOTT_RULES_V2";
    private static final int MIN_CANDLES = 34;
    private static final int MIN_CONFIDENCE = 75;
    private static final double BREAKOUT_BUFFER = 1.003;
    private static final int MAX_CONFIRMATION_LAG_CANDLES = 3;
    private static final int MIN_IMPULSE_SPAN_CANDLES = 15;
    private static final int MIN_LEG_SPAN_CANDLES = 1;
    private static final int MIN_STRUCTURE_QUALITY = 68;
    private static final double NORMAL_WAVE_TWO_MIN_RETRACEMENT = 0.236;
    private static final double COMMON_WAVE_TWO_MIN_RETRACEMENT = 0.382;
    private static final double COMMON_WAVE_TWO_MAX_RETRACEMENT = 0.618;
    private static final double NORMAL_WAVE_TWO_MAX_RETRACEMENT = 0.786;
    private static final double MAX_WAVE_TWO_RETRACEMENT = 1.0;
    private static final double PRELIMINARY_WAVE_THREE_MIN_RATIO = 0.8;
    private static final double NORMAL_WAVE_FOUR_MIN_RETRACEMENT = 0.146;
    private static final double COMMON_WAVE_FOUR_MIN_RETRACEMENT = 0.236;
    private static final double COMMON_WAVE_FOUR_MAX_RETRACEMENT = 0.5;
    private static final double NORMAL_WAVE_FOUR_MAX_RETRACEMENT = 0.618;
    private static final double MAX_WAVE_FOUR_RETRACEMENT = 1.0;
    private static final double NORMAL_CORRECTION_MIN_RETRACEMENT = 0.236;
    private static final double COMMON_CORRECTION_MIN_RETRACEMENT = 0.382;
    private static final double COMMON_CORRECTION_MAX_RETRACEMENT = 0.618;
    private static final double NORMAL_CORRECTION_MAX_RETRACEMENT = 0.786;
    private static final double MAX_CONTINUATION_CORRECTION_RETRACEMENT = 1.0;
    private static final double NORMAL_WAVE_C_TO_A_MIN_RATIO = 0.5;
    private static final double COMMON_WAVE_C_TO_A_MIN_RATIO = 0.8;
    private static final double COMMON_WAVE_C_TO_A_MAX_RATIO = 1.25;
    private static final double NORMAL_WAVE_C_TO_A_MAX_RATIO = 2.0;
    private static final double MAX_WAVE_B_RELATIVE_RECOVERY = 2.0;
    private static final double[] PIVOT_SENSITIVITIES = {0.75, 1.25, 2.0, 3.0};

    public record GrammarAssessment(boolean compatible, int observedDepth, List<String> unresolvedLegs) {
        public String description() {
            return "Structural validation: " + (compatible ? "compatible observed geometry" : "incompatible child grammar")
                    + "; observed depth " + observedDepth + "; unresolved child legs: "
                    + (unresolvedLegs.isEmpty() ? "none" : String.join(", ", unresolvedLegs)) + ".";
        }
    }

    record DevelopingObservation(CandlePattern pattern, TradeSignal expectedMove,
                                 long confirmationTimestamp, List<ElliottWavePoint> points) { }

    enum ScoringModel {
        V1,
        V2
    }

    public record DetectionRules(
            int minimumCandles,
            int minimumSignalConfidence,
            int minimumStructureQuality,
            int maximumConfirmationLagCandles,
            int minimumImpulseSpanCandles,
            int minimumLegSpanCandles,
            double breakoutBufferFraction,
            double reversalFloorFraction,
            List<Double> pivotSensitivities,
            double maximumStructureOverlapFraction,
            double waveTwoMaximumRetracement,
            double waveTwoPreferredMinRetracement,
            double waveTwoPreferredMaxRetracement,
            double waveTwoCommonMinRetracement,
            double waveTwoCommonMaxRetracement,
            double preliminaryWaveThreeMinRatio,
            double waveFourMaximumRetracement,
            double waveFourPreferredMinRetracement,
            double waveFourPreferredMaxRetracement,
            double waveFourCommonMinRetracement,
            double waveFourCommonMaxRetracement,
            boolean requireWaveFourNoOverlap,
            boolean requireWaveThreeNotShortest,
            boolean allowWaveOneLongest,
            boolean requireWaveOneShortest,
            boolean allowWaveFiveLongest,
            boolean allowTruncatedFifth,
            double correctionMaximumRetracement,
            double waveBMaximumRecovery,
            double correctionPreferredMinRetracement,
            double correctionPreferredMaxRetracement,
            double correctionCommonMinRetracement,
            double correctionCommonMaxRetracement,
            double waveCPreferredMinRatio,
            double waveCPreferredMaxRatio,
            double waveCCommonMinRatio,
            double waveCCommonMaxRatio,
            boolean requireWaveAWithinOrigin,
            boolean allowStandardCorrection,
            boolean allowExpandedFlat,
            boolean allowRunningFlat,
            boolean allowTriangles,
            boolean limitWaveCToARatio,
            double waveCAllowedMinRatio,
            double waveCAllowedMaxRatio) {
        public DetectionRules {
            pivotSensitivities = pivotSensitivities == null
                    ? List.of(.75, 1.25, 2.0, 3.0) : List.copyOf(pivotSensitivities);
        }

        public static DetectionRules factory() {
            return new DetectionRules(
                    MIN_CANDLES, MIN_CONFIDENCE, MIN_STRUCTURE_QUALITY, MAX_CONFIRMATION_LAG_CANDLES,
                    MIN_IMPULSE_SPAN_CANDLES, MIN_LEG_SPAN_CANDLES, BREAKOUT_BUFFER - 1.0,
                    .0125, java.util.Arrays.stream(PIVOT_SENSITIVITIES).boxed().toList(), .40,
                    MAX_WAVE_TWO_RETRACEMENT, NORMAL_WAVE_TWO_MIN_RETRACEMENT,
                    NORMAL_WAVE_TWO_MAX_RETRACEMENT, COMMON_WAVE_TWO_MIN_RETRACEMENT,
                    COMMON_WAVE_TWO_MAX_RETRACEMENT, PRELIMINARY_WAVE_THREE_MIN_RATIO,
                    MAX_WAVE_FOUR_RETRACEMENT, NORMAL_WAVE_FOUR_MIN_RETRACEMENT,
                    NORMAL_WAVE_FOUR_MAX_RETRACEMENT, COMMON_WAVE_FOUR_MIN_RETRACEMENT,
                    COMMON_WAVE_FOUR_MAX_RETRACEMENT, true, true, true, false, true, true,
                    MAX_CONTINUATION_CORRECTION_RETRACEMENT, MAX_WAVE_B_RELATIVE_RECOVERY,
                    NORMAL_CORRECTION_MIN_RETRACEMENT, NORMAL_CORRECTION_MAX_RETRACEMENT,
                    COMMON_CORRECTION_MIN_RETRACEMENT, COMMON_CORRECTION_MAX_RETRACEMENT,
                    NORMAL_WAVE_C_TO_A_MIN_RATIO, NORMAL_WAVE_C_TO_A_MAX_RATIO,
                    COMMON_WAVE_C_TO_A_MIN_RATIO, COMMON_WAVE_C_TO_A_MAX_RATIO,
                    true, true, true, true, true, false, .10, 5.0);
        }

        public DetectionRules withAllowWaveOneLongest(boolean allow) {
            return new DetectionRules(
                    minimumCandles, minimumSignalConfidence, minimumStructureQuality,
                    maximumConfirmationLagCandles, minimumImpulseSpanCandles, minimumLegSpanCandles,
                    breakoutBufferFraction, reversalFloorFraction, pivotSensitivities,
                    maximumStructureOverlapFraction, waveTwoMaximumRetracement,
                    waveTwoPreferredMinRetracement, waveTwoPreferredMaxRetracement,
                    waveTwoCommonMinRetracement, waveTwoCommonMaxRetracement,
                    preliminaryWaveThreeMinRatio, waveFourMaximumRetracement,
                    waveFourPreferredMinRetracement, waveFourPreferredMaxRetracement,
                    waveFourCommonMinRetracement, waveFourCommonMaxRetracement,
                    requireWaveFourNoOverlap, requireWaveThreeNotShortest, allow,
                    requireWaveOneShortest,
                    allowWaveFiveLongest, allowTruncatedFifth, correctionMaximumRetracement,
                    waveBMaximumRecovery, correctionPreferredMinRetracement,
                    correctionPreferredMaxRetracement, correctionCommonMinRetracement,
                    correctionCommonMaxRetracement, waveCPreferredMinRatio,
                    waveCPreferredMaxRatio, waveCCommonMinRatio, waveCCommonMaxRatio,
                    requireWaveAWithinOrigin, allowStandardCorrection, allowExpandedFlat,
                    allowRunningFlat, allowTriangles, limitWaveCToARatio,
                    waveCAllowedMinRatio, waveCAllowedMaxRatio);
        }

        public DetectionRules withRequireWaveOneShortest(boolean required) {
            return new DetectionRules(
                    minimumCandles, minimumSignalConfidence, minimumStructureQuality,
                    maximumConfirmationLagCandles, minimumImpulseSpanCandles, minimumLegSpanCandles,
                    breakoutBufferFraction, reversalFloorFraction, pivotSensitivities,
                    maximumStructureOverlapFraction, waveTwoMaximumRetracement,
                    waveTwoPreferredMinRetracement, waveTwoPreferredMaxRetracement,
                    waveTwoCommonMinRetracement, waveTwoCommonMaxRetracement,
                    preliminaryWaveThreeMinRatio, waveFourMaximumRetracement,
                    waveFourPreferredMinRetracement, waveFourPreferredMaxRetracement,
                    waveFourCommonMinRetracement, waveFourCommonMaxRetracement,
                    requireWaveFourNoOverlap, requireWaveThreeNotShortest, allowWaveOneLongest,
                    required, allowWaveFiveLongest, allowTruncatedFifth, correctionMaximumRetracement,
                    waveBMaximumRecovery, correctionPreferredMinRetracement,
                    correctionPreferredMaxRetracement, correctionCommonMinRetracement,
                    correctionCommonMaxRetracement, waveCPreferredMinRatio,
                    waveCPreferredMaxRatio, waveCCommonMinRatio, waveCCommonMaxRatio,
                    requireWaveAWithinOrigin, allowStandardCorrection, allowExpandedFlat,
                    allowRunningFlat, allowTriangles, limitWaveCToARatio,
                    waveCAllowedMinRatio, waveCAllowedMaxRatio);
        }
    }

    public enum ImpulseVariant {
        STANDARD,
        TRUNCATED_FIFTH
    }

    public enum CorrectionVariant {
        NONE,
        STANDARD,
        EXPANDED_FLAT,
        RUNNING_FLAT
    }

    public record ElliottWavePoint(String label, Long timestamp, double price, String pivotType) {
    }

    public record ElliottSubdivision(String structureLabel, int confidence, boolean validated,
            List<ElliottWavePoint> points, List<String> evidence,
            List<ElliottSubdivisionAlternative> alternatives, int observedDepth, List<String> unresolvedLegs) {
        public ElliottSubdivision(String structureLabel, int confidence, boolean validated,
                List<ElliottWavePoint> points, List<String> evidence, List<ElliottSubdivisionAlternative> alternatives) {
            this(structureLabel, confidence, validated, points, evidence, alternatives, validated ? 1 : 0,
                    points.stream().skip(1).map(ElliottWavePoint::label).toList());
        }
        public String validationScope() { return validated ? "OBSERVED_DEGREE_GEOMETRY" : "PROVISIONAL"; }
    }

    public record ElliottSubdivisionAlternative(String structureLabel,
                                                int confidence,
                                                List<ElliottWavePoint> points) {
    }

    public record ElliottScoreAssessment(int score, List<String> reasons) {
        public ElliottScoreAssessment {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    public record DevelopingImpulse(
            String developmentKey,
            String direction,
            ElliottSignalStage stage,
            CandlePattern pattern,
            TradeSignal expectedMove,
            long confirmationTimestamp,
            double confirmationClose,
            double endpointPrice,
            Double stopLossPrice,
            Double targetPrice,
            String forecastLabel,
            String correctionType,
            int confidenceScore,
            List<ElliottWavePoint> points,
            List<String> evidence,
            ElliottWaveStructure completedStructure) {
        public DevelopingImpulse {
            points = points == null ? List.of() : List.copyOf(points);
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

    public record DevelopingInvalidation(long timestamp, double closePrice, String reason) {
    }

    public record ElliottWaveStructure(String direction,
                                       boolean correctionComplete,
                                       List<ElliottWavePoint> points,
                                       Long confirmationTimestamp,
                                       int qualityScore,
                                       double waveTwoRetracement,
                                       boolean deepWaveTwo,
                                       double waveThreeToOneRatio,
                                       double waveFourRetracement,
                                       ImpulseVariant impulseVariant,
                                       CorrectionVariant correctionVariant,
                                       double correctionRetracement,
                                       double waveCToARatio,
                                       List<String> qualityWarnings,
                                       GrammarAssessment validation) {
        public ElliottWaveStructure(String direction, boolean correctionComplete, List<ElliottWavePoint> points,
                Long confirmationTimestamp, int qualityScore, double waveTwoRetracement, boolean deepWaveTwo,
                double waveThreeToOneRatio, double waveFourRetracement, ImpulseVariant impulseVariant,
                CorrectionVariant correctionVariant, double correctionRetracement, double waveCToARatio,
                List<String> qualityWarnings) {
            this(direction, correctionComplete, points, confirmationTimestamp, qualityScore, waveTwoRetracement,
                    deepWaveTwo, waveThreeToOneRatio, waveFourRetracement, impulseVariant, correctionVariant,
                    correctionRetracement, waveCToARatio, qualityWarnings, new GrammarAssessment(true, 1,
                    points.stream().skip(1).map(ElliottWavePoint::label).toList()));
        }
    }
}
