package org.example.stockwatch247.service;

import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.SignalStength;

import java.util.ArrayList;
import java.util.List;

/**
 * The wave rules and guidelines: which pivots make an impulse or a correction, and how much an unusual proportion costs.
 */
abstract class ElliottWaveRules extends ElliottWaveModel {
    private static final int HIGH_CONFIDENCE = 85;
    private static final int TRUNCATED_WAVE_FIVE_PENALTY = 18;
    private static final int EXPANDED_FLAT_PENALTY = 4;
    private static final int RUNNING_FLAT_PENALTY = 14;

    final int presentSignalLookbackCandles;
    final ScoringModel scoringModel;
    final DetectionRules detectionRules;

    ElliottWaveRules(int presentSignalLookbackCandles, ScoringModel scoringModel, DetectionRules detectionRules) {
        this.presentSignalLookbackCandles = Math.max(0, presentSignalLookbackCandles);
        this.scoringModel = scoringModel == null ? ScoringModel.V1 : scoringModel;
        this.detectionRules = detectionRules == null ? DetectionRules.factory() : detectionRules;
    }

    public int maximumConfirmationLagCandles() { return detectionRules.maximumConfirmationLagCandles(); }

    public int minimumSignalConfidence() {
        return detectionRules.minimumSignalConfidence();
    }

    int firstBullishReboundIndex(List<EnrichedCandle> candles, Pivot correctionLow) {
        if (candles instanceof ValidatedCandleWindow window) return window.firstConfirmationAfter(correctionLow.index(), true);
        return firstIndexedSignalAfterPivot(candles, correctionLow, index -> index > 0
                && candles.get(index).close() > candles.get(index - 1).high());
    }

    int firstBearishRejectionIndex(List<EnrichedCandle> candles, Pivot correctionHigh) {
        if (candles instanceof ValidatedCandleWindow window) return window.firstConfirmationAfter(correctionHigh.index(), false);
        return firstIndexedSignalAfterPivot(candles, correctionHigh, index -> index > 0
                && candles.get(index).close() < candles.get(index - 1).low());
    }

    boolean isTimelyConfirmation(Pivot endpoint, int confirmationIndex) {
        return confirmationIndex > endpoint.index()
                && confirmationIndex - endpoint.index() <= detectionRules.maximumConfirmationLagCandles();
    }

    boolean hasTimelyBullishRebound(List<EnrichedCandle> candles, Pivot endpoint) {
        return isTimelyConfirmation(endpoint, firstBullishReboundIndex(candles, endpoint));
    }

    boolean hasTimelyBearishRejection(List<EnrichedCandle> candles, Pivot endpoint) {
        return isTimelyConfirmation(endpoint, firstBearishRejectionIndex(candles, endpoint));
    }

    int firstCandleIndexAfterPivot(List<EnrichedCandle> candles,
                                           Pivot pivot,
                                           java.util.function.Predicate<EnrichedCandle> predicate) {
        for (int index = pivot.index() + 1; index < candles.size(); index++) {
            if (predicate.test(candles.get(index))) {
                return index;
            }
        }
        return -1;
    }

    private int firstIndexedSignalAfterPivot(List<EnrichedCandle> candles,
                                             Pivot pivot,
                                             java.util.function.IntPredicate predicate) {
        for (int index = pivot.index() + 1; index < candles.size(); index++) {
            if (predicate.test(index)) {
                return index;
            }
        }
        return -1;
    }

    WaveEvidence bullishImpulseEvidence(List<EnrichedCandle> candles,
                                                EnrichedCandle current,
                                                Pivot wave0,
                                                Pivot wave1,
                                                Pivot wave2,
                                                Pivot wave3,
                                                Pivot wave4) {
        double wave1Length = wave1.price() - wave0.price();
        double wave3Length = wave3.price() - wave2.price();
        double wave2Retracement = safeRatio(wave1.price() - wave2.price(), wave1Length);
        double wave4Retracement = safeRatio(wave3.price() - wave4.price(), wave3Length);
        WaveEvidence evidence = new WaveEvidence(60, new ArrayList<>());
        evidence.reasons().add("bullish Elliott impulse structure: higher pivots and wave-5 breakout");
        addImpulseQuality(evidence, wave1Length, wave3Length, wave2Retracement, wave4Retracement);
        addBullishContext(evidence, candles, current);
        return evidence;
    }

    WaveEvidence bearishImpulseEvidence(List<EnrichedCandle> candles,
                                                EnrichedCandle current,
                                                Pivot wave0,
                                                Pivot wave1,
                                                Pivot wave2,
                                                Pivot wave3,
                                                Pivot wave4) {
        double wave1Length = wave0.price() - wave1.price();
        double wave3Length = wave2.price() - wave3.price();
        double wave2Retracement = safeRatio(wave2.price() - wave1.price(), wave1Length);
        double wave4Retracement = safeRatio(wave4.price() - wave3.price(), wave3Length);
        WaveEvidence evidence = new WaveEvidence(60, new ArrayList<>());
        evidence.reasons().add("bearish Elliott impulse structure: lower pivots and wave-5 breakdown");
        addImpulseQuality(evidence, wave1Length, wave3Length, wave2Retracement, wave4Retracement);
        addBearishContext(evidence, candles, current);
        return evidence;
    }

    private void addImpulseQuality(WaveEvidence evidence,
                                   double wave1Length,
                                   double wave3Length,
                                   double wave2Retracement,
                                   double wave4Retracement) {
        if (between(wave2Retracement, detectionRules.waveTwoPreferredMinRetracement(),
                detectionRules.waveTwoPreferredMaxRetracement())) {
            evidence.add(5, "wave 2 retracement is within normal Elliott bounds");
        } else {
            int penalty = unusualWaveTwoPenalty(wave2Retracement);
            String depth = formatPercentage(wave2Retracement);
            if (isDeepWaveTwo(wave2Retracement)) {
                evidence.add(-penalty, "wave 2 retracement is very deep at " + depth
                        + "; confidence reduced by " + penalty + " points");
            } else {
                evidence.add(-penalty, "wave 2 retracement is unusually shallow at " + depth
                        + "; confidence reduced by " + penalty + " points");
            }
        }
        if (between(wave2Retracement, detectionRules.waveTwoCommonMinRetracement(),
                detectionRules.waveTwoCommonMaxRetracement())) {
            evidence.add(5, "wave 2 retracement is near the common Fibonacci zone");
        }
        if (wave3Length >= wave1Length) {
            evidence.add(10, "wave 3 is at least as large as wave 1");
        } else {
            double waveThreeRatio = safeRatio(wave3Length, wave1Length);
            if (waveThreeRatio < detectionRules.preliminaryWaveThreeMinRatio()) {
                int penalty = shortPreliminaryWaveThreePenalty(waveThreeRatio);
                evidence.add(-penalty, "wave 3 is only " + formatPercentage(waveThreeRatio)
                        + " of wave 1; confidence reduced by " + penalty + " points");
            }
        }
        if (between(wave4Retracement, detectionRules.waveFourPreferredMinRetracement(),
                detectionRules.waveFourPreferredMaxRetracement())) {
            evidence.add(5, "wave 4 retracement is within normal Elliott bounds");
        } else {
            int penalty = unusualWaveFourPenalty(wave4Retracement);
            String shape = wave4Retracement > detectionRules.waveFourPreferredMaxRetracement() ? "deep" : "shallow";
            evidence.add(-penalty, "wave 4 retracement is unusually " + shape + " at "
                    + formatPercentage(wave4Retracement) + "; confidence reduced by " + penalty + " points");
        }
        if (between(wave4Retracement, detectionRules.waveFourCommonMinRetracement(),
                detectionRules.waveFourCommonMaxRetracement())) {
            evidence.add(5, "wave 4 retracement is near the common Fibonacci zone");
        }
    }

    WaveEvidence correctionEvidence(EnrichedCandle current,
                                            boolean bullish,
                                            CorrectionMetrics correction) {
        WaveEvidence evidence = new WaveEvidence(62, new ArrayList<>());
        double retracement = correction.retracement();
        if (between(retracement, detectionRules.correctionPreferredMinRetracement(),
                detectionRules.correctionPreferredMaxRetracement())) {
            evidence.add(8, "correction retracement is within normal Elliott bounds");
        } else {
            int penalty = unusualCorrectionRetracementPenalty(retracement);
            String shape = retracement > detectionRules.correctionPreferredMaxRetracement() ? "deep" : "shallow";
            evidence.add(-penalty, "A-B-C correction is unusually " + shape + " at "
                    + formatPercentage(retracement) + "; confidence reduced by " + penalty + " points");
        }
        if (between(retracement, detectionRules.correctionCommonMinRetracement(),
                detectionRules.correctionCommonMaxRetracement())) {
            evidence.add(8, "correction retracement is near the common Fibonacci zone");
        }
        addWaveCToAWaveQuality(evidence, correction.waveCToARatio());
        if (correction.variant() == CorrectionVariant.EXPANDED_FLAT) {
            evidence.add(-EXPANDED_FLAT_PENALTY,
                    "expanded-flat geometry is valid but less certain without internal subwave confirmation; "
                            + "confidence reduced by " + EXPANDED_FLAT_PENALTY + " points");
        } else if (correction.variant() == CorrectionVariant.RUNNING_FLAT) {
            evidence.add(-RUNNING_FLAT_PENALTY,
                    "running-flat geometry is rare; confidence reduced by " + RUNNING_FLAT_PENALTY + " points");
        }
        if (bullish) {
            if (isAvailable(current.fastEma()) && current.close() > current.fastEma()) {
                evidence.add(7, "close is above the 20-period EMA after the correction");
            }
            if (isAvailable(current.rsi()) && current.rsi() >= 40 && current.rsi() <= 68) {
                evidence.add(5, "RSI supports a bullish rebound without extreme overbought pressure");
            }
        } else {
            if (isAvailable(current.fastEma()) && current.close() < current.fastEma()) {
                evidence.add(7, "close is below the 20-period EMA after the correction");
            }
            if (isAvailable(current.rsi()) && current.rsi() <= 60 && current.rsi() >= 32) {
                evidence.add(5, "RSI supports a bearish continuation without extreme oversold pressure");
            }
        }
        if (isVolumeSurge(current)) {
            evidence.add(5, "volume is at least 20% above its 20-period average");
        }
        return evidence;
    }

    private void addWaveCToAWaveQuality(WaveEvidence evidence, double ratio) {
        if (between(ratio, detectionRules.waveCPreferredMinRatio(), detectionRules.waveCPreferredMaxRatio())) {
            evidence.add(5, "wave C length is proportionate to wave A");
        } else {
            int penalty = unusualWaveCToAPenalty(ratio);
            evidence.add(-penalty, "wave C is an atypical " + roundRatio(ratio) + " times wave A; "
                    + "confidence reduced by " + penalty + " points");
        }
        if (between(ratio, detectionRules.waveCCommonMinRatio(), detectionRules.waveCCommonMaxRatio())) {
            evidence.add(5, "wave C is near equality with wave A");
        }
    }

    void addPreliminaryImpulseTimingQuality(WaveEvidence evidence, Pivot wave0, Pivot wave4) {
        int expectedSpanBeforeWaveFive = detectionRules.minimumImpulseSpanCandles()
                - detectionRules.minimumLegSpanCandles();
        int observedSpan = wave4.index() - wave0.index();
        if (observedSpan < expectedSpanBeforeWaveFive) {
            int penalty = shortImpulseSpanPenalty(observedSpan + detectionRules.minimumLegSpanCandles());
            evidence.add(-penalty, "the developing impulse is compressed in time; confidence reduced by "
                    + penalty + " points");
        }
    }

    void addCompletedImpulseQuality(WaveEvidence evidence,
                                            Pivot wave0,
                                            Pivot wave3,
                                            Pivot wave5) {
        int penalty = shortImpulseSpanPenalty(wave5.index() - wave0.index());
        if (penalty > 0) {
            evidence.add(-penalty, "the five-wave impulse spans fewer than "
                    + detectionRules.minimumImpulseSpanCandles()
                    + " candles; confidence reduced by " + penalty + " points");
        }
        if (isTruncatedWaveFive(wave3, wave5)) {
            evidence.add(-TRUNCATED_WAVE_FIVE_PENALTY,
                    "wave V is truncated and did not exceed wave III; confidence reduced by "
                            + TRUNCATED_WAVE_FIVE_PENALTY + " points");
        }
    }

    void addCompletedImpulseCautions(WaveEvidence evidence,
                                              Pivot wave0,
                                              Pivot wave1,
                                              Pivot wave2,
                                              Pivot wave3,
                                              Pivot wave4,
                                              Pivot wave5) {
        double wave1Length = Math.abs(wave1.price() - wave0.price());
        double wave3Length = Math.abs(wave3.price() - wave2.price());
        double wave2Retracement = safeRatio(Math.abs(wave1.price() - wave2.price()), wave1Length);
        double wave4Retracement = safeRatio(Math.abs(wave3.price() - wave4.price()), wave3Length);
        int waveTwoPenalty = unusualWaveTwoPenalty(wave2Retracement);
        if (waveTwoPenalty > 0) {
            String shape = isDeepWaveTwo(wave2Retracement) ? "deep" : "shallow";
            evidence.add(-waveTwoPenalty, "wave 2 is unusually " + shape + " at "
                    + formatPercentage(wave2Retracement) + "; confidence reduced by "
                    + waveTwoPenalty + " points");
        }
        double waveThreeRatio = safeRatio(wave3Length, wave1Length);
        if (waveThreeRatio < detectionRules.preliminaryWaveThreeMinRatio()) {
            int penalty = shortPreliminaryWaveThreePenalty(waveThreeRatio);
            evidence.add(-penalty, "wave 3 is only " + formatPercentage(waveThreeRatio)
                    + " of wave 1; confidence reduced by " + penalty + " points");
        }
        int waveFourPenalty = unusualWaveFourPenalty(wave4Retracement);
        if (waveFourPenalty > 0) {
            String shape = wave4Retracement > detectionRules.waveFourPreferredMaxRetracement() ? "deep" : "shallow";
            evidence.add(-waveFourPenalty, "wave 4 is unusually " + shape + " at "
                    + formatPercentage(wave4Retracement) + "; confidence reduced by "
                    + waveFourPenalty + " points");
        }
        addCompletedImpulseQuality(evidence, wave0, wave3, wave5);
    }

    private void addBullishContext(WaveEvidence evidence, List<EnrichedCandle> candles, EnrichedCandle current) {
        if (isAvailable(current.fastEma()) && current.close() > current.fastEma()) {
            evidence.add(7, "close is above the 20-period EMA");
        }
        if (emaRising(candles)) {
            evidence.add(5, "20-period EMA is rising");
        }
        if (isAvailable(current.rsi()) && current.rsi() >= 45 && current.rsi() <= 72) {
            evidence.add(5, "RSI confirms bullish momentum without extreme overbought pressure");
        }
        if (isVolumeSurge(current)) {
            evidence.add(5, "volume is at least 20% above its 20-period average");
        }
    }

    private void addBearishContext(WaveEvidence evidence, List<EnrichedCandle> candles, EnrichedCandle current) {
        if (isAvailable(current.fastEma()) && current.close() < current.fastEma()) {
            evidence.add(7, "close is below the 20-period EMA");
        }
        if (emaFalling(candles)) {
            evidence.add(5, "20-period EMA is falling");
        }
        if (isAvailable(current.rsi()) && current.rsi() <= 55 && current.rsi() >= 28) {
            evidence.add(5, "RSI confirms bearish momentum without extreme oversold pressure");
        }
        if (isVolumeSurge(current)) {
            evidence.add(5, "volume is at least 20% above its 20-period average");
        }
    }

    boolean isBullishImpulseBase(Pivot wave0, Pivot wave1, Pivot wave2, Pivot wave3, Pivot wave4) {
        double wave1Length = wave1.price() - wave0.price();
        double wave3Length = wave3.price() - wave2.price();
        double wave2Retracement = safeRatio(wave1.price() - wave2.price(), wave1Length);
        double wave4Retracement = safeRatio(wave3.price() - wave4.price(), wave3Length);

        return wave1.price() > wave0.price()
                && wave2.price() > wave0.price()
                && wave3.price() > wave1.price()
                && wave4.price() > wave2.price()
                && (!detectionRules.requireWaveFourNoOverlap() || wave4.price() > wave1.price())
                && wave1Length > 0.0
                && isValidWaveTwoRetracement(wave2Retracement)
                && isValidWaveFourRetracement(wave4Retracement)
                && hasValidImpulseTiming(wave0, wave1, wave2, wave3, wave4);
    }

    boolean isBearishImpulseBase(Pivot wave0, Pivot wave1, Pivot wave2, Pivot wave3, Pivot wave4) {
        double wave1Length = wave0.price() - wave1.price();
        double wave3Length = wave2.price() - wave3.price();
        double wave2Retracement = safeRatio(wave2.price() - wave1.price(), wave1Length);
        double wave4Retracement = safeRatio(wave4.price() - wave3.price(), wave3Length);

        return wave1.price() < wave0.price()
                && wave2.price() < wave0.price()
                && wave3.price() < wave1.price()
                && wave4.price() < wave2.price()
                && (!detectionRules.requireWaveFourNoOverlap() || wave4.price() < wave1.price())
                && wave1Length > 0.0
                && isValidWaveTwoRetracement(wave2Retracement)
                && isValidWaveFourRetracement(wave4Retracement)
                && hasValidImpulseTiming(wave0, wave1, wave2, wave3, wave4);
    }

    private boolean isValidWaveTwoRetracement(double retracement) {
        return retracement > 0.0 && retracement < detectionRules.waveTwoMaximumRetracement();
    }

    private boolean isValidWaveFourRetracement(double retracement) {
        return retracement > 0.0 && retracement < detectionRules.waveFourMaximumRetracement();
    }

    boolean isBullishImpulseComplete(Pivot wave0,
                                             Pivot wave1,
                                             Pivot wave2,
                                             Pivot wave3,
                                             Pivot wave4,
                                             Pivot wave5) {
        double wave1Length = wave1.price() - wave0.price();
        double wave3Length = wave3.price() - wave2.price();
        double wave5Length = wave5.price() - wave4.price();
        return isBullishImpulseBase(wave0, wave1, wave2, wave3, wave4)
                && wave5.price() > wave4.price()
                && actionaryWaveLengthsAllowed(wave1Length, wave3Length, wave5Length)
                && (detectionRules.allowTruncatedFifth() || wave5.price() > wave3.price())
                && wave5.index() - wave4.index() >= detectionRules.minimumLegSpanCandles();
    }

    boolean isBearishImpulseComplete(Pivot wave0,
                                             Pivot wave1,
                                             Pivot wave2,
                                             Pivot wave3,
                                             Pivot wave4,
                                             Pivot wave5) {
        double wave1Length = wave0.price() - wave1.price();
        double wave3Length = wave2.price() - wave3.price();
        double wave5Length = wave4.price() - wave5.price();
        return isBearishImpulseBase(wave0, wave1, wave2, wave3, wave4)
                && wave5.price() < wave4.price()
                && actionaryWaveLengthsAllowed(wave1Length, wave3Length, wave5Length)
                && (detectionRules.allowTruncatedFifth() || wave5.price() < wave3.price())
                && wave5.index() - wave4.index() >= detectionRules.minimumLegSpanCandles();
    }

    boolean hasValidImpulseTiming(Pivot wave0, Pivot wave1, Pivot wave2, Pivot wave3, Pivot wave4) {
        return wave1.index() - wave0.index() >= detectionRules.minimumLegSpanCandles()
                && wave2.index() - wave1.index() >= detectionRules.minimumLegSpanCandles()
                && wave3.index() - wave2.index() >= detectionRules.minimumLegSpanCandles()
                && wave4.index() - wave3.index() >= detectionRules.minimumLegSpanCandles();
    }

    boolean actionaryWaveLengthsAllowed(double wave1Length,
                                                 double wave3Length,
                                                 double wave5Length) {
        if (detectionRules.requireWaveThreeNotShortest()
                && wave3Length < Math.min(wave1Length, wave5Length)) return false;
        if (!detectionRules.allowWaveOneLongest()
                && wave1Length > Math.max(wave3Length, wave5Length)) return false;
        if (detectionRules.requireWaveOneShortest()
                && wave1Length > Math.min(wave3Length, wave5Length)) return false;
        return detectionRules.allowWaveFiveLongest()
                || wave5Length <= Math.max(wave1Length, wave3Length);
    }

    boolean isBullishCorrectionComplete(List<Pivot> sequence) {
        if (sequence.size() != 9) {
            return false;
        }
        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);
        Pivot wave5 = sequence.get(5);
        Pivot waveA = sequence.get(6);
        Pivot waveB = sequence.get(7);
        Pivot waveC = sequence.get(8);
        double waveALength = wave5.price() - waveA.price();
        double waveBRecovery = safeRatio(waveB.price() - waveA.price(), waveALength);
        CorrectionMetrics correction = correctionMetrics(sequence, "BULLISH");
        return isBullishImpulseComplete(wave0, wave1, wave2, wave3, wave4, wave5)
                && waveA.price() < wave5.price()
                && (!detectionRules.requireWaveAWithinOrigin() || waveA.price() > wave0.price())
                && waveB.price() > waveA.price()
                && waveC.price() < waveB.price()
                && waveBRecovery <= detectionRules.waveBMaximumRecovery()
                && correction.retracement() > 0.0
                && correction.retracement() < detectionRules.correctionMaximumRetracement()
                && correction.waveCToARatio() > 0.0
                && waveCToARatioAllowed(correction.waveCToARatio())
                && correctionVariantAllowed(correction.variant())
                && waveA.index() - wave5.index() >= detectionRules.minimumLegSpanCandles()
                && waveB.index() - waveA.index() >= detectionRules.minimumLegSpanCandles()
                && waveC.index() - waveB.index() >= detectionRules.minimumLegSpanCandles();
    }

    boolean isBearishCorrectionComplete(List<Pivot> sequence) {
        if (sequence.size() != 9) {
            return false;
        }
        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);
        Pivot wave5 = sequence.get(5);
        Pivot waveA = sequence.get(6);
        Pivot waveB = sequence.get(7);
        Pivot waveC = sequence.get(8);
        double waveALength = waveA.price() - wave5.price();
        double waveBRecovery = safeRatio(waveA.price() - waveB.price(), waveALength);
        CorrectionMetrics correction = correctionMetrics(sequence, "BEARISH");
        return isBearishImpulseComplete(wave0, wave1, wave2, wave3, wave4, wave5)
                && waveA.price() > wave5.price()
                && (!detectionRules.requireWaveAWithinOrigin() || waveA.price() < wave0.price())
                && waveB.price() < waveA.price()
                && waveC.price() > waveB.price()
                && waveBRecovery <= detectionRules.waveBMaximumRecovery()
                && correction.retracement() > 0.0
                && correction.retracement() < detectionRules.correctionMaximumRetracement()
                && correction.waveCToARatio() > 0.0
                && waveCToARatioAllowed(correction.waveCToARatio())
                && correctionVariantAllowed(correction.variant())
                && waveA.index() - wave5.index() >= detectionRules.minimumLegSpanCandles()
                && waveB.index() - waveA.index() >= detectionRules.minimumLegSpanCandles()
                && waveC.index() - waveB.index() >= detectionRules.minimumLegSpanCandles();
    }

    boolean waveCToARatioAllowed(double ratio) {
        return !detectionRules.limitWaveCToARatio()
                || between(ratio, detectionRules.waveCAllowedMinRatio(), detectionRules.waveCAllowedMaxRatio());
    }

    private boolean correctionVariantAllowed(CorrectionVariant variant) {
        return switch (variant) {
            case STANDARD -> detectionRules.allowStandardCorrection();
            case EXPANDED_FLAT -> detectionRules.allowExpandedFlat();
            case RUNNING_FLAT -> detectionRules.allowRunningFlat();
            case NONE -> true;
        };
    }

    CorrectionMetrics correctionMetrics(List<Pivot> sequence, String direction) {
        Pivot wave0 = sequence.get(0);
        Pivot wave5 = sequence.get(5);
        Pivot waveA = sequence.get(6);
        Pivot waveB = sequence.get(7);
        Pivot waveC = sequence.get(8);
        double impulseLength = Math.abs(wave5.price() - wave0.price());
        double waveALength = Math.abs(wave5.price() - waveA.price());
        double waveCLength = Math.abs(waveB.price() - waveC.price());
        double retracement = safeRatio("BULLISH".equals(direction)
                ? wave5.price() - waveC.price() : waveC.price() - wave5.price(), impulseLength);
        double waveCToARatio = safeRatio(waveCLength, waveALength);
        boolean bullish = "BULLISH".equals(direction);
        boolean waveBBeyondOrigin = bullish
                ? waveB.price() > wave5.price()
                : waveB.price() < wave5.price();
        boolean waveCBeyondA = bullish
                ? waveC.price() < waveA.price()
                : waveC.price() > waveA.price();
        CorrectionVariant variant = !waveBBeyondOrigin
                ? CorrectionVariant.STANDARD
                : waveCBeyondA ? CorrectionVariant.EXPANDED_FLAT : CorrectionVariant.RUNNING_FLAT;
        return new CorrectionMetrics(retracement, waveCToARatio, variant);
    }

    CandlePattern bullishCorrectionPattern(CorrectionVariant variant) {
        return switch (variant) {
            case EXPANDED_FLAT -> CandlePattern.ELLIOTT_BULLISH_EXPANDED_FLAT_CORRECTION;
            case RUNNING_FLAT -> CandlePattern.ELLIOTT_BULLISH_RUNNING_FLAT_CORRECTION;
            default -> CandlePattern.ELLIOTT_BULLISH_CORRECTION;
        };
    }

    CandlePattern bearishCorrectionPattern(CorrectionVariant variant) {
        return switch (variant) {
            case EXPANDED_FLAT -> CandlePattern.ELLIOTT_BEARISH_EXPANDED_FLAT_CORRECTION;
            case RUNNING_FLAT -> CandlePattern.ELLIOTT_BEARISH_RUNNING_FLAT_CORRECTION;
            default -> CandlePattern.ELLIOTT_BEARISH_CORRECTION;
        };
    }

    Pivot lowestPivotAfter(List<EnrichedCandle> candles, Pivot after, int endExclusive) {
        if (after.index() + 1 >= endExclusive) {
            return null;
        }
        int lowestIndex = after.index() + 1;
        double lowestPrice = candles.get(lowestIndex).low();
        for (int index = lowestIndex + 1; index < endExclusive; index++) {
            if (candles.get(index).low() < lowestPrice) {
                lowestIndex = index;
                lowestPrice = candles.get(index).low();
            }
        }
        return new Pivot(lowestIndex, PivotType.LOW, lowestPrice);
    }

    Pivot highestPivotAfter(List<EnrichedCandle> candles, Pivot after, int endExclusive) {
        if (after.index() + 1 >= endExclusive) {
            return null;
        }
        int highestIndex = after.index() + 1;
        double highestPrice = candles.get(highestIndex).high();
        for (int index = highestIndex + 1; index < endExclusive; index++) {
            if (candles.get(index).high() > highestPrice) {
                highestIndex = index;
                highestPrice = candles.get(index).high();
            }
        }
        return new Pivot(highestIndex, PivotType.HIGH, highestPrice);
    }

    boolean matchesTypes(List<Pivot> pivots, PivotType... types) {
        if (pivots.size() != types.length) {
            return false;
        }
        for (int index = 0; index < types.length; index++) {
            if (pivots.get(index).type() != types[index]) {
                return false;
            }
        }
        return true;
    }

    int structureQuality(List<EnrichedCandle> candles,
                                 List<Pivot> sequence,
                                 String direction,
                                 boolean correctionComplete) {
        Pivot wave0 = sequence.get(0);
        Pivot wave1 = sequence.get(1);
        Pivot wave2 = sequence.get(2);
        Pivot wave3 = sequence.get(3);
        Pivot wave4 = sequence.get(4);
        Pivot wave5 = sequence.get(5);
        double wave1Length = Math.abs(wave1.price() - wave0.price());
        double wave3Length = Math.abs(wave3.price() - wave2.price());
        double wave5Length = Math.abs(wave5.price() - wave4.price());
        double wave2Retracement = safeRatio(Math.abs(wave1.price() - wave2.price()), wave1Length);
        double wave4Retracement = safeRatio(Math.abs(wave3.price() - wave4.price()), wave3Length);
        double atr = averageTrueRange(candles, wave0.index(), sequence.getLast().index());
        double totalMove = Math.abs(wave5.price() - wave0.price());
        int impulseSpan = wave5.index() - wave0.index();

        int score = 55;
        score += (int) Math.round(Math.min(12.0, safeRatio(totalMove, Math.max(atr, 0.000001))));
        if (impulseSpan >= detectionRules.minimumImpulseSpanCandles()) {
            score += Math.min(8, (impulseSpan - detectionRules.minimumImpulseSpanCandles()) / 5);
        } else {
            score -= shortImpulseSpanPenalty(impulseSpan);
        }
        if (wave3Length >= wave1Length && wave3Length >= wave5Length) {
            score += 7;
        }
        score -= shortPreliminaryWaveThreePenalty(safeRatio(wave3Length, wave1Length));
        if (between(wave2Retracement, detectionRules.waveTwoCommonMinRetracement(),
                detectionRules.waveTwoCommonMaxRetracement())) {
            score += 5;
        }
        score -= unusualWaveTwoPenalty(wave2Retracement);
        if (between(wave4Retracement, detectionRules.waveFourCommonMinRetracement(),
                detectionRules.waveFourCommonMaxRetracement())) {
            score += 5;
        }
        score -= unusualWaveFourPenalty(wave4Retracement);
        if (isTruncatedWaveFive(wave3, wave5)) {
            score -= TRUNCATED_WAVE_FIVE_PENALTY;
        }
        double alternation = Math.abs(wave2Retracement - wave4Retracement);
        if (alternation >= 0.08) {
            score += 3;
        }

        int originLookback = Math.max(8, impulseSpan / 2);
        int firstOriginIndex = Math.max(0, wave0.index() - originLookback);
        double originDisplacement;
        if ("BULLISH".equals(direction)) {
            double precedingLow = wave0.price();
            for (int index = firstOriginIndex; index <= wave0.index(); index++) {
                precedingLow = Math.min(precedingLow, candles.get(index).low());
            }
            originDisplacement = wave0.price() - precedingLow;
        } else {
            double precedingHigh = wave0.price();
            for (int index = firstOriginIndex; index <= wave0.index(); index++) {
                precedingHigh = Math.max(precedingHigh, candles.get(index).high());
            }
            originDisplacement = precedingHigh - wave0.price();
        }
        double normalizedOriginDisplacement = safeRatio(originDisplacement, Math.max(atr, 0.000001));
        if (normalizedOriginDisplacement <= 0.75) {
            score += 8;
        } else if (normalizedOriginDisplacement <= 1.5) {
            score += 3;
        } else {
            score -= Math.min(18, (int) Math.round(normalizedOriginDisplacement * 3.0));
        }

        if (correctionComplete) {
            CorrectionMetrics correction = correctionMetrics(sequence, direction);
            score += 4;
            if (between(correction.retracement(), detectionRules.correctionPreferredMinRetracement(),
                    detectionRules.correctionPreferredMaxRetracement())) {
                score += 4;
            } else {
                score -= unusualCorrectionRetracementPenalty(correction.retracement());
            }
            if (between(correction.waveCToARatio(), detectionRules.waveCCommonMinRatio(),
                    detectionRules.waveCCommonMaxRatio())) {
                score += 5;
            } else if (!between(correction.waveCToARatio(), detectionRules.waveCPreferredMinRatio(),
                    detectionRules.waveCPreferredMaxRatio())) {
                score -= unusualWaveCToAPenalty(correction.waveCToARatio());
            }
            if (correction.variant() == CorrectionVariant.EXPANDED_FLAT) {
                score -= EXPANDED_FLAT_PENALTY;
            } else if (correction.variant() == CorrectionVariant.RUNNING_FLAT) {
                score -= RUNNING_FLAT_PENALTY;
            }
        }
        return clampScore(score);
    }

    List<String> structureQualityWarnings(List<Pivot> pivots,
                                                  double waveTwoRetracement,
                                                  double waveThreeToOneRatio,
                                                  double waveFourRetracement,
                                                  CorrectionMetrics correction) {
        List<String> warnings = new ArrayList<>();
        if (unusualWaveTwoPenalty(waveTwoRetracement) > 0) {
            warnings.add((isDeepWaveTwo(waveTwoRetracement) ? "Deep" : "Shallow")
                    + " Wave II " + formatPercentage(waveTwoRetracement) + " — reduced confidence");
        }
        if (waveThreeToOneRatio < detectionRules.preliminaryWaveThreeMinRatio()) {
            warnings.add("Wave III is " + formatPercentage(waveThreeToOneRatio)
                    + " of Wave I — reduced confidence");
        }
        if (unusualWaveFourPenalty(waveFourRetracement) > 0) {
            warnings.add((waveFourRetracement > detectionRules.waveFourPreferredMaxRetracement() ? "Deep" : "Shallow")
                    + " Wave IV " + formatPercentage(waveFourRetracement) + " — reduced confidence");
        }
        int impulseSpan = pivots.get(5).index() - pivots.get(0).index();
        if (impulseSpan < detectionRules.minimumImpulseSpanCandles()) {
            warnings.add("Compressed " + impulseSpan + "-candle impulse — reduced confidence");
        }
        if (isTruncatedWaveFive(pivots.get(3), pivots.get(5))) {
            warnings.add("Truncated Wave V — reduced confidence");
        }
        if (correction.variant() != CorrectionVariant.NONE) {
            if (unusualCorrectionRetracementPenalty(correction.retracement()) > 0) {
                warnings.add("A–B–C retracement " + formatPercentage(correction.retracement())
                        + " — reduced confidence");
            }
            if (unusualWaveCToAPenalty(correction.waveCToARatio()) > 0) {
                warnings.add("Wave C is " + roundRatio(correction.waveCToARatio())
                        + "× Wave A — reduced confidence");
            }
            if (correction.variant() == CorrectionVariant.EXPANDED_FLAT) {
                warnings.add("Expanded-flat candidate — reduced confidence");
            } else if (correction.variant() == CorrectionVariant.RUNNING_FLAT) {
                warnings.add("Running-flat candidate — reduced confidence");
            }
        }
        return List.copyOf(warnings);
    }

    private int unusualWaveTwoPenalty(double retracement) {
        if (isDeepWaveTwo(retracement)) {
            double depthWithinDeepZone = safeRatio(
                    retracement - detectionRules.waveTwoPreferredMaxRetracement(),
                    detectionRules.waveTwoMaximumRetracement()
                            - detectionRules.waveTwoPreferredMaxRetracement());
            return 8 + (int) Math.round(Math.min(1.0, depthWithinDeepZone) * 12.0);
        }
        return retracement < detectionRules.waveTwoPreferredMinRetracement() ? 6 : 0;
    }

    boolean isDeepWaveTwo(double retracement) {
        return retracement > detectionRules.waveTwoPreferredMaxRetracement()
                && retracement < detectionRules.waveTwoMaximumRetracement();
    }

    private int shortPreliminaryWaveThreePenalty(double waveThreeToOneRatio) {
        if (waveThreeToOneRatio >= detectionRules.preliminaryWaveThreeMinRatio()) {
            return 0;
        }
        double shortfall = safeRatio(
                detectionRules.preliminaryWaveThreeMinRatio() - Math.max(0.0, waveThreeToOneRatio),
                detectionRules.preliminaryWaveThreeMinRatio());
        return 6 + (int) Math.round(Math.min(1.0, shortfall) * 8.0);
    }

    private int unusualWaveFourPenalty(double retracement) {
        if (retracement < detectionRules.waveFourPreferredMinRetracement()) {
            double shortfall = safeRatio(detectionRules.waveFourPreferredMinRetracement()
                            - Math.max(0.0, retracement),
                    detectionRules.waveFourPreferredMinRetracement());
            return 6 + (int) Math.round(Math.min(1.0, shortfall) * 4.0);
        }
        if (retracement > detectionRules.waveFourPreferredMaxRetracement()) {
            double depth = safeRatio(retracement - detectionRules.waveFourPreferredMaxRetracement(),
                    detectionRules.waveFourMaximumRetracement()
                            - detectionRules.waveFourPreferredMaxRetracement());
            return 8 + (int) Math.round(Math.min(1.0, depth) * 8.0);
        }
        return 0;
    }

    /** Guideline only: some legal Wave IV room remains, but no common retracement fits in it. */
    int compressedWaveFourPenalty(double room) {
        double common = detectionRules.waveFourCommonMinRetracement();
        if (!detectionRules.requireWaveFourNoOverlap() || !Double.isFinite(room)
                || room <= 0.0 || room >= common) {
            return 0;
        }
        return 6 + (int) Math.round(Math.min(1.0, safeRatio(common - room, common)) * 4.0);
    }

    private int shortImpulseSpanPenalty(int impulseSpan) {
        return impulseSpan >= detectionRules.minimumImpulseSpanCandles()
                ? 0
                : Math.min(10, Math.max(1,
                (detectionRules.minimumImpulseSpanCandles() - impulseSpan) * 2));
    }

    private int unusualCorrectionRetracementPenalty(double retracement) {
        if (retracement < detectionRules.correctionPreferredMinRetracement()) {
            double shortfall = safeRatio(detectionRules.correctionPreferredMinRetracement()
                            - Math.max(0.0, retracement),
                    detectionRules.correctionPreferredMinRetracement());
            return 6 + (int) Math.round(Math.min(1.0, shortfall) * 4.0);
        }
        if (retracement > detectionRules.correctionPreferredMaxRetracement()) {
            double depth = safeRatio(retracement - detectionRules.correctionPreferredMaxRetracement(),
                    detectionRules.correctionMaximumRetracement()
                            - detectionRules.correctionPreferredMaxRetracement());
            return 8 + (int) Math.round(Math.min(1.0, depth) * 10.0);
        }
        return 0;
    }

    private int unusualWaveCToAPenalty(double ratio) {
        if (ratio < detectionRules.waveCPreferredMinRatio()) {
            double shortfall = safeRatio(detectionRules.waveCPreferredMinRatio() - Math.max(0.0, ratio),
                    detectionRules.waveCPreferredMinRatio());
            return 6 + (int) Math.round(Math.min(1.0, shortfall) * 4.0);
        }
        if (ratio > detectionRules.waveCPreferredMaxRatio()) {
            return 8 + Math.min(8,
                    (int) Math.round((ratio - detectionRules.waveCPreferredMaxRatio()) * 4.0));
        }
        return 0;
    }

    boolean isTruncatedWaveFive(Pivot wave3, Pivot wave5) {
        return wave5.type() == PivotType.HIGH
                ? wave5.price() <= wave3.price()
                : wave5.price() >= wave3.price();
    }

    String roundRatio(double value) {
        return Double.toString(Math.round(value * 100.0) / 100.0);
    }

    String formatPercentage(double value) {
        double rounded = Math.round(value * 1_000.0) / 10.0;
        return rounded + "%";
    }

    double averageTrueRange(List<EnrichedCandle> candles, int startInclusive, int endInclusive) {
        if (candles.isEmpty()) {
            return 0.000001;
        }
        int from = Math.max(0, startInclusive);
        int to = Math.min(candles.size() - 1, Math.max(from, endInclusive));
        double total = 0.0;
        int count = 0;
        for (int index = from; index <= to; index++) {
            EnrichedCandle candle = candles.get(index);
            if (isAvailable(candle.atr()) && candle.atr() > 0.0) {
                total += candle.atr();
            } else {
                double trueRange = candle.high() - candle.low();
                if (index > 0) {
                    double previousClose = candles.get(index - 1).close();
                    trueRange = Math.max(trueRange, Math.abs(candle.high() - previousClose));
                    trueRange = Math.max(trueRange, Math.abs(candle.low() - previousClose));
                }
                total += Math.max(trueRange, 0.000001);
            }
            count++;
        }
        return count == 0 ? 0.000001 : Math.max(total / count, 0.000001);
    }

    int minimumLegSpan(List<Pivot> pivots, int lastIndex) {
        int minimum = Integer.MAX_VALUE;
        for (int index = 1; index <= lastIndex; index++) {
            minimum = Math.min(minimum, pivots.get(index).index() - pivots.get(index - 1).index());
        }
        return minimum;
    }

    SignalStength classifyStrength(int confidenceScore) {
        if (confidenceScore < detectionRules.minimumSignalConfidence()) {
            return SignalStength.LOW_CONFIDENCE;
        }
        return confidenceScore >= HIGH_CONFIDENCE
                ? SignalStength.HIGH_CONFIDENCE
                : SignalStength.MEDIUM_CONFIDENCE;
    }

    private boolean emaRising(List<EnrichedCandle> candles) {
        if (candles.size() < 4) {
            return false;
        }
        EnrichedCandle current = candles.get(candles.size() - 1);
        EnrichedCandle previous = candles.get(candles.size() - 4);
        return isAvailable(current.fastEma())
                && isAvailable(previous.fastEma())
                && current.fastEma() > previous.fastEma();
    }

    private boolean emaFalling(List<EnrichedCandle> candles) {
        if (candles.size() < 4) {
            return false;
        }
        EnrichedCandle current = candles.get(candles.size() - 1);
        EnrichedCandle previous = candles.get(candles.size() - 4);
        return isAvailable(current.fastEma())
                && isAvailable(previous.fastEma())
                && current.fastEma() < previous.fastEma();
    }

    private boolean isVolumeSurge(EnrichedCandle candle) {
        return isAvailable(candle.averageVolume()) && candle.volume() > candle.averageVolume() * 1.2;
    }

    private boolean hasCompleteData(EnrichedCandle candle) {
        return candle != null
                && candle.timestamp() != null
                && isAvailable(candle.open())
                && isAvailable(candle.high())
                && isAvailable(candle.low())
                && isAvailable(candle.close());
    }

    boolean isAvailable(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    boolean between(double value, double minInclusive, double maxInclusive) {
        return isAvailable(value) && value >= minInclusive && value <= maxInclusive;
    }

    double safeRatio(double numerator, double denominator) {
        if (Math.abs(denominator) < 0.000001) {
            return Double.NaN;
        }
        return numerator / denominator;
    }

    int clampScore(int score) {
        return Math.max(0, Math.min(score, 100));
    }

    enum PivotType {
        HIGH,
        LOW
    }

    record Pivot(int index, PivotType type, double price) {
    }

    record CorrectionMetrics(double retracement,
                                     double waveCToARatio,
                                     CorrectionVariant variant) {
    }

    static final class WaveEvidence {
        private int score;
        private final List<String> reasons;

        private WaveEvidence(int score, List<String> reasons) {
            this.score = score;
            this.reasons = reasons;
        }

        void add(int points, String reason) {
            reasons.add(reason);
            score = clamp(score + points);
        }

        int score() {
            return score;
        }

        List<String> reasons() {
            return reasons;
        }

        private static int clamp(int value) {
            return Math.max(0, Math.min(value, 100));
        }
    }
}
