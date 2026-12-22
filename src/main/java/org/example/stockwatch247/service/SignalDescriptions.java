package org.example.stockwatch247.service;

import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.SignalStength;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.service.AlertViews.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * How a signal and its rule are described: labels, the setup band, the plan's state and the short views built from them.
 * Everything here depends only on what it is given.
 */
final class SignalDescriptions {
    private SignalDescriptions() { }

    static final int MINIMUM_RESULT_CANDLES = 10;

    static double directionalReturnPercent(TradeSignal signal, double entryClose, double laterClose) {
        double priceMove = laterClose - entryClose;
        return (signal == TradeSignal.SELL ? -priceMove : priceMove) / entryClose * 100.0;
    }

    static boolean isOneCandleReversal(AlertEvent event) {
        return event != null
                && CandlestickSignalLifecyclePolicy.requiresNextCandleConfirmation(event.getPattern());
    }

    static boolean validChartCandle(Candle candle) {
        return candle != null
                && candle.getTimestamp() != null
                && candle.getOpenPrice() != null && Double.isFinite(candle.getOpenPrice())
                && candle.getHighPrice() != null && Double.isFinite(candle.getHighPrice())
                && candle.getLowPrice() != null && Double.isFinite(candle.getLowPrice())
                && candle.getClosePrice() != null && Double.isFinite(candle.getClosePrice());
    }

    static String instrumentTypeLabel(InstrumentType instrumentType) {
        return switch (instrumentType) {
            case EQUITY -> "Stock";
            case ETF -> "ETF";
            case INDEX -> "Index";
            case OTHER -> "Other";
        };
    }

    static String instrumentGroup(InstrumentType instrumentType) {
        return instrumentType == InstrumentType.INDEX || instrumentType == InstrumentType.ETF
                ? "funds"
                : "stocks";
    }

    static TrackedAlertView toTrackedAlertView(AlertRule rule, long eventCount) {
        CandlestickHorizonGuidance.Guidance horizonGuidance = CandlestickHorizonGuidance
                .forSignal(rule.getPatternFamily(), rule.getInterval())
                .orElse(null);
        return new TrackedAlertView(
                rule.getId(),
                rule.getStockAsset().getTickerSymbol(),
                rule.getStockAsset().getCompanyName(),
                rule.getInterval(),
                intervalLabel(rule.getInterval()),
                horizonGuidance == null ? null : horizonGuidance.label(),
                horizonGuidance == null ? null : horizonGuidance.summary(),
                horizonGuidance == null ? null : horizonGuidance.disclaimer(),
                rule.getPatternFamily(),
                familyLabel(rule.getPatternFamily()),
                rule.getTradeSignal(),
                eventCount
        );
    }

    static LatestSignalView toLatestSignalView(AlertEvent event) {
        AlertRule rule = event.getAlertRule();
        CandlestickHorizonGuidance.Guidance horizonGuidance = CandlestickHorizonGuidance
                .forSignal(rule.getPatternFamily(), rule.getInterval())
                .orElse(null);
        return new LatestSignalView(
                event.getId(),
                rule.getStockAsset().getTickerSymbol(),
                rule.getStockAsset().getCompanyName(),
                normalizeFamily(rule.getPatternFamily()),
                familyLabel(rule.getPatternFamily()),
                event.getPattern(),
                patternLabel(event.getPattern()),
                event.getTradeSignal(),
                rule.getInterval(),
                intervalLabel(rule.getInterval()),
                horizonGuidance == null ? null : horizonGuidance.label(),
                horizonGuidance == null ? null : horizonGuidance.summary(),
                horizonGuidance == null ? null : horizonGuidance.disclaimer(),
                event.getConfidenceScore(),
                setupBand(event.getConfidenceScore()),
                event.getScoreVersion(),
                event.getSignalCandleTimestamp(),
                signalDate(event.getSignalCandleTimestamp()),
                signalPeriodLabel(rule.getInterval(), event.getSignalCandleTimestamp()),
                event.getSentAt(),
                event.isRead(),
                toLifecycleView(event, rule.getInterval(), normalizeFamily(rule.getPatternFamily()))
        );
    }

    static String toApiInterval(TimeInterval interval) {
        return interval.analysisApiValue();
    }

    static String intervalLabel(TimeInterval interval) {
        return interval.analysisLabel();
    }

    static String familyLabel(AlertPatternFamily family) {
        return switch (normalizeFamily(family)) {
            case ELLIOTT_WAVE -> "Elliott Wave";
            case CANDLESTICK -> "Candlestick";
            case HARMONIC_FORMATION -> "Harmonic Formation";
        };
    }

    static AlertPatternFamily normalizeFamily(AlertPatternFamily family) {
        return family == null ? AlertPatternFamily.CANDLESTICK : family;
    }

    static AlertEventView toEventView(AlertEvent event,
                                       TimeInterval interval,
                                       AlertPatternFamily patternFamily) {
        return new AlertEventView(
                event.getId(),
                event.getPattern(),
                patternLabel(event.getPattern()),
                event.getTradeSignal(),
                event.getSignalStrength(),
                setupStrengthLabel(event.getSignalStrength(), event.getConfidenceScore()),
                setupBand(event.getConfidenceScore()),
                event.getConfidenceScore(),
                event.getFactoryConfidenceScore(),
                event.getAnalysisProfileVersion(),
                "PERSONALIZED_V1".equals(event.getScoreVersion()) ? "Custom profile" : "Factory profile",
                event.getScoreVersion(),
                event.getSignalCandleTimestamp(),
                signalDate(event.getSignalCandleTimestamp()),
                signalPeriodLabel(interval, event.getSignalCandleTimestamp()),
                event.getClosePrice(),
                event.getSentAt(),
                event.getInitialEmailSentAt(),
                event.isRead(),
                toLifecycleView(event, interval, patternFamily)
        );
    }

    static SignalLifecycleView toLifecycleView(AlertEvent event,
                                                TimeInterval interval,
                                                AlertPatternFamily patternFamily) {
        SignalLifecycleStatus status = event.getLifecycleStatus();
        boolean tracked = event.isLifecycleTracked();
        String resolutionPeriod = event.getResolutionCandleTimestamp() == null
                ? null
                : signalPeriodLabel(interval, event.getResolutionCandleTimestamp());
        String detectionPeriod = event.getDetectionCandleTimestamp() == null
                ? null
                : signalPeriodLabel(interval, event.getDetectionCandleTimestamp());
        String boundaryDirection = event.getTradeSignal() == TradeSignal.BUY ? "above" : "below";
        String invalidationDirection = event.getTradeSignal() == TradeSignal.BUY ? "below" : "above";
        boolean elliottSignal = event.isElliottSignal();
        boolean developingElliottCycle = event.getElliottDevelopmentKey() != null;
        boolean riskRewardPlan = event.hasCandlestickRiskRewardPlan();
        boolean candlestickSignal = patternFamily == AlertPatternFamily.CANDLESTICK;
        boolean harmonicStopPlan = patternFamily == AlertPatternFamily.HARMONIC_FORMATION
                && event.hasHarmonicStopPlan();
        boolean immediateConfirmationRequired = isOneCandleReversal(event);
        String summary;
        if (developingElliottCycle && status == SignalLifecycleStatus.DETECTED) {
            summary = String.format(
                    Locale.ROOT,
                    "%s. Expected move %s from %.4f; projected target %.4f and structural stop %.4f. Correction count: %s.",
                    event.getElliottForecastLabel() == null
                            ? "Developing Elliott impulse" : event.getElliottForecastLabel(),
                    event.getTradeSignal(),
                    event.getTradeEntryPrice(),
                    event.getProfitTargetPrice(),
                    event.getStopLossPrice(),
                    event.getElliottCorrectionType() == null
                            ? "not yet applicable" : event.getElliottCorrectionType());
        } else if (developingElliottCycle && status == SignalLifecycleStatus.INVALIDATED) {
            summary = "Developing Elliott count invalidated: "
                    + (event.getLifecycleResolutionReason() == null
                    ? "a hard structure boundary was crossed."
                    : event.getLifecycleResolutionReason());
        } else if (harmonicStopPlan) {
            summary = "STOPPED".equals(event.getHarmonicStopStatus())
                    ? String.format(
                    Locale.ROOT,
                    "The buffered harmonic stop was breached and the outcome closed at %.4f. %s",
                    event.getStopLossPrice(),
                    event.getHarmonicStopResolutionReason())
                    : "TIME_STOPPED".equals(event.getHarmonicStopStatus())
                    ? String.format(
                    Locale.ROOT,
                    "The harmonic outcome window closed at candle 8's completed close of %.4f.",
                    event.getHarmonicStopResolutionPrice())
                    : String.format(
                    Locale.ROOT,
                    "Harmonic outcome active from the %.4f confirmation close: exact structural invalidation %.4f, buffered stop %.4f (%s), and candle 8 time stop.",
                    event.getTradeEntryPrice(),
                    event.getStructuralStopPrice(),
                    event.getStopLossPrice(),
                    event.getHarmonicStopBasis());
        } else if (!tracked) {
            summary = "Follow-up lifecycle tracking was not recorded for this signal.";
        } else if (candlestickSignal && !riskRewardPlan) {
            summary = "This legacy candlestick record predates the current close-based trade plan. Its old boundary result is not presented as a current CONFIRMED, INVALIDATED, or EXPIRED trade outcome.";
        } else {
            summary = switch (status) {
                case POTENTIAL -> String.format(
                        Locale.ROOT,
                        "Potential %s candidate only. The immediately following candle must have a %s body and close %s the %.4f candidate close before this becomes a signal.",
                        event.getTradeSignal() == TradeSignal.SELL ? "sell/short" : "buy",
                        event.getTradeSignal() == TradeSignal.BUY ? "green" : "red",
                        boundaryDirection,
                        event.getClosePrice());
                case DETECTED -> immediateConfirmationRequired
                        && riskRewardPlan
                        ? String.format(
                                Locale.ROOT,
                                "Trade opened on %s at %.4f after the next-candle gate passed. Target %.4f, stop %.4f, and candle 8 is the time stop.",
                                detectionPeriod,
                                event.getTradeEntryPrice(),
                                event.getProfitTargetPrice(),
                                event.getStopLossPrice())
                        : immediateConfirmationRequired
                        ? String.format(
                                Locale.ROOT,
                                "Detected on %s after the next-candle gate passed at %.4f. The %d-candle outcome window is now measured from that detection close.",
                                detectionPeriod,
                                event.getDetectionClosePrice(),
                                event.getConfirmationWindowCandles())
                        : riskRewardPlan
                        ? String.format(
                                Locale.ROOT,
                                "Trade opened at %.4f. A completed-candle close at %.4f succeeds; a close at %.4f hits the stop; otherwise candle 8 closes the trade.",
                                event.getTradeEntryPrice(),
                                event.getProfitTargetPrice(),
                                event.getStopLossPrice())
                        : elliottSignal
                        ? String.format(
                                Locale.ROOT,
                                "Waiting for a completed candle to close %s %.4f. Wave V/C extensions revise this same cycle silently; the %d-candle window restarts from the latest endpoint.",
                                boundaryDirection,
                                event.getConfirmationTriggerPrice(),
                                event.getConfirmationWindowCandles())
                        : String.format(
                                Locale.ROOT,
                                "Waiting for a completed candle to close %s %.4f. The setup expires after %d candles unless it confirms or invalidates first.",
                                boundaryDirection,
                                event.getConfirmationTriggerPrice(),
                                event.getConfirmationWindowCandles());
                case REJECTED -> String.format(
                        Locale.ROOT,
                        "Rejected on %s because the immediately following candle closed at %.4f without the required %s-body close %s the %.4f candidate close. It never became a signal.",
                        resolutionPeriod,
                        event.getResolutionClosePrice(),
                        event.getTradeSignal() == TradeSignal.BUY ? "green" : "red",
                        boundaryDirection,
                        event.getClosePrice());
                case CONFIRMED -> riskRewardPlan ? String.format(
                        Locale.ROOT,
                        "Trade closed successfully on %s when candle %d closed at %.4f and reached the %.4f profit target.",
                        resolutionPeriod,
                        event.getResolutionCandleOffset(),
                        event.getResolutionClosePrice(),
                        event.getProfitTargetPrice()) : String.format(
                        Locale.ROOT,
                        "Confirmed on %s when candle %d closed at %.4f, %s the %.4f trigger.",
                        resolutionPeriod,
                        event.getResolutionCandleOffset(),
                        event.getResolutionClosePrice(),
                        boundaryDirection,
                        event.getConfirmationTriggerPrice()
                );
                case INVALIDATED -> riskRewardPlan
                        ? String.format(
                                Locale.ROOT,
                                "Stop loss hit on %s when candle %d closed at %.4f beyond the configured %.4f stop.",
                                resolutionPeriod,
                                event.getResolutionCandleOffset(),
                                event.getResolutionClosePrice(),
                                event.getStopLossPrice())
                        : elliottSignal
                        ? String.format(
                                Locale.ROOT,
                                "Invalidated on %s because %s",
                                resolutionPeriod,
                                event.getLifecycleResolutionReason() == null
                                        ? "the stored wave structure stopped satisfying its hard rules."
                                        : event.getLifecycleResolutionReason())
                        : String.format(
                                Locale.ROOT,
                                "Invalidated on %s when candle %d closed at %.4f, %s the %.4f boundary.",
                                resolutionPeriod,
                                event.getResolutionCandleOffset(),
                                event.getResolutionClosePrice(),
                                invalidationDirection,
                                event.getInvalidationPrice());
                case EXPIRED -> riskRewardPlan ? String.format(
                        Locale.ROOT,
                        "Time stop reached on candle 8; the trade closed at %.4f on %s.",
                        event.getResolutionClosePrice(),
                        resolutionPeriod) : String.format(
                        Locale.ROOT,
                        elliottSignal
                                ? "Expired after %d completed candles from the latest endpoint revision without structural confirmation."
                                : "Expired after %d completed candles without a close beyond either lifecycle boundary.",
                        event.getConfirmationWindowCandles()
                );
            };
        }
        if (event.getTradeQualification() != null) {
            summary = event.getTradeQualification();
            if (event.getTradeResolutionPrice() != null) summary += " Modeled exit: " + String.format(java.util.Locale.ROOT, "%.4f", event.getTradeResolutionPrice().doubleValue()) + ".";
        }
        return new SignalLifecycleView(
                status,
                lifecycleLabel(status),
                status.name().toLowerCase(Locale.ROOT),
                tracked,
                status != SignalLifecycleStatus.POTENTIAL
                        && status != SignalLifecycleStatus.DETECTED,
                immediateConfirmationRequired,
                summary,
                event.getPatternHigh(),
                event.getPatternLow(),
                event.getConfirmationTriggerPrice(),
                event.getInvalidationPrice(),
                event.getConfirmationWindowCandles(),
                event.getTradeEntryPrice(),
                event.getStopLossPrice(),
                event.getProfitTargetPrice(),
                event.getRewardRiskRatio(),
                event.getElliottTargetMidPrice(),
                event.getElliottTargetZoneLow(),
                event.getElliottTargetZoneHigh(),
                event.getElliottTargetBasis(),
                event.getElliottRequiredRewardRiskRatio(),
                event.isElliottTradeActionable(),
                event.getElliottTradePlanStatus(),
                event.getElliottTradeResolutionTimestamp(),
                event.getElliottTradeResolutionClose(),
                event.getElliottTradeResolutionReason(),
                event.getHarmonicStopBasis(),
                event.getHarmonicStopFormula(),
                event.getHarmonicStopBufferAmount(),
                event.getHarmonicStopBufferPercent(),
                event.getHarmonicStopDistancePercent(),
                event.getHarmonicStopStatus(),
                event.getHarmonicStopResolutionTimestamp(),
                event.getHarmonicStopResolutionPrice(),
                event.getHarmonicStopResolutionReason(),
                event.getHarmonicEndpointPrice(),
                event.getStructuralStopPrice(),
                event.getPreCircuitBreakerStopPrice(),
                Boolean.TRUE.equals(event.getAtrCircuitBreakerApplied()),
                event.getAtrCircuitBreakerValue(),
                event.getAtrCircuitBreakerPeriod(),
                event.getAtrCircuitBreakerMultiplier(),
                event.getAtrCircuitBreakerThresholdPercent(),
                event.getLifecycleConfirmationPercent(),
                event.getLifecycleInvalidationPercent(),
                event.getDetectionCandleTimestamp(),
                detectionPeriod,
                event.getDetectionClosePrice(),
                event.getResolutionCandleOffset(),
                event.getResolutionCandleTimestamp(),
                resolutionPeriod,
                event.getResolutionClosePrice(),
                event.getLifecycleUpdatedAt(),
                event.getFollowUpSentAt(),
                event.getElliottEndpointPrice(),
                event.getElliottSignalStage(),
                event.getLifecycleResolutionReason(),
                developingElliottCycle,
                event.getElliottCorrectionType(),
                event.getElliottForecastLabel(),
                elliottTransitionLabels(event.getElliottTransitionHistory()),
                event.getTradeActionable(), event.getTradeQualification(), event.getTradeRiskAtr(),
                event.getTradeRiskPercent(), event.getSecondaryTargetPrice(), event.getTradeHorizonCandles(),
                event.getTradePlanVersion(), event.getTradeResolutionPrice(),
                event.getTradeFillStatus(),
                event.getTradeEntryTimestamp() == null ? null
                        : signalPeriodLabel(interval, event.getTradeEntryTimestamp())
        );
    }

    static List<String> elliottTransitionLabels(String payload) {
        if (payload == null || payload.isBlank()) return List.of();
        List<String> labels = new ArrayList<>();
        for (String row : payload.lines().toList()) {
            String[] fields = row.split("\\|", -1);
            try {
                if (fields.length >= 5 && "INVALIDATED".equals(fields[1])) {
                    labels.add("Invalidated after " + fields[2].replace('_', ' ')
                            + " at close " + String.format(Locale.ROOT, "%.4f", Double.parseDouble(fields[3]))
                            + " — " + fields[4]);
                } else if (fields.length >= 7) {
                    labels.add(fields[1].replace('_', ' ') + " · expected " + fields[2]
                            + " · close " + String.format(Locale.ROOT, "%.4f", Double.parseDouble(fields[3]))
                            + " · stop " + String.format(Locale.ROOT, "%.4f", Double.parseDouble(fields[4]))
                            + " · target " + String.format(Locale.ROOT, "%.4f", Double.parseDouble(fields[5]))
                            + " · " + fields[6]);
                }
            } catch (NumberFormatException ignored) {
                // Keep malformed legacy transition rows out of the user-facing timeline.
            }
        }
        return List.copyOf(labels);
    }

    static String lifecycleLabel(SignalLifecycleStatus status) {
        return switch (status) {
            case POTENTIAL -> "Potential";
            case DETECTED -> "Detected";
            case REJECTED -> "Rejected";
            case CONFIRMED -> "Confirmed";
            case INVALIDATED -> "Invalidated";
            case EXPIRED -> "Expired";
        };
    }

    static String setupStrengthLabel(SignalStength strength, Integer setupScore) {
        if (strength != null) {
            return switch (strength) {
                case WEAK_IGNORE -> "Minimal confluence";
                case HIGH_CONFIDENCE -> "High confluence";
                case MEDIUM_CONFIDENCE -> "Moderate confluence";
                case LOW_CONFIDENCE -> "Low confluence";
            };
        }
        return switch (setupBand(setupScore)) {
            case "high" -> "High confluence";
            case "medium" -> "Moderate confluence";
            case "low" -> "Low confluence";
            default -> "Unrated";
        };
    }

    static String setupBand(Integer setupScore) {
        if (setupScore == null) {
            return "unrated";
        }
        if (setupScore >= 85) {
            return "high";
        }
        return setupScore >= 75 ? "medium" : "low";
    }

    static String setupExplanation(Integer setupScore, String scoreVersion) {
        if (setupScore == null) {
            return "This signal does not have a recorded setup score.";
        }
        if (HarmonicPatternDetectionService.RULE_VERSION.equals(scoreVersion)) {
            return "Harmonic setup score: every hard structural rule passed. The base geometry score reflects accepted deviations from non-hard Fibonacci and proportion targets; same-ticker, same-interval Elliott and candlestick signals from the preceding eight candles then contribute cross-pattern confluence.";
        }
        String validationNote = scoreVersion != null && scoreVersion.startsWith("CANDLE_V")
                ? " This V4 score is experimental and has not demonstrated stable out-of-sample predictive ordering."
                : "";
        if (setupScore >= 85) {
            return "High heuristic confluence (85-100): broad alignment across the recorded technical evidence."
                    + validationNote;
        }
        if (setupScore >= 75) {
            return "Moderate heuristic confluence (75-84): several factors align, with some mixed or unavailable evidence."
                    + validationNote;
        }
        return "Low heuristic confluence (below 75): the pattern is valid, but supporting confluence is limited."
                + validationNote;
    }

    static String reasonCategory(String reason) {
        String normalized = reason.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("pattern quality")) {
            return "Pattern quality";
        }
        if (normalized.startsWith("soft ratio compliance")) {
            return "Harmonic ratio compliance";
        }
        if (normalized.startsWith("primary b ratio")) {
            return "Primary B ratio";
        }
        if (normalized.startsWith("completion ratio")) {
            return "Completion ratio";
        }
        if (normalized.startsWith("secondary ratios")) {
            return "Secondary ratios";
        }
        if (normalized.startsWith("trend indicators")
                || normalized.startsWith("higher-timeframe trend")) {
            return "Trend evidence";
        }
        if (normalized.startsWith("bollinger volatility/location")) {
            return "Bollinger";
        }
        if (normalized.startsWith("support/resistance")) {
            return "Support/resistance";
        }
        if (normalized.startsWith("volume participation")) {
            return "Volume";
        }
        if (normalized.startsWith("pattern geometry")) {
            return "Pattern geometry";
        }
        if (normalized.startsWith("trend context")) {
            return "Trend context";
        }
        if (normalized.startsWith("location")) {
            return "Location";
        }
        if (normalized.startsWith("momentum")) {
            return "Momentum";
        }
        if (normalized.startsWith("volume")) {
            return "Volume";
        }
        if (containsAny(normalized, "calibrat", "precision", "backtest")) {
            return "Calibration";
        }
        if (containsAny(normalized, "elliott", "wave", "pivot", "retracement", "fibonacci", "impulse", "correction")) {
            return "Wave structure";
        }
        if (containsAny(normalized, "geometry", "body", "wick", "engulf", "doji", "hammer", "shooting star", "pattern")) {
            return "Pattern geometry";
        }
        if (containsAny(normalized, "rsi", "ema", "momentum")) {
            return "Momentum";
        }
        if (containsAny(normalized, "bollinger", "volatility")) {
            return "Volatility";
        }
        if (normalized.contains("volume")) {
            return "Volume";
        }
        if (containsAny(normalized, "trend", "pressure")) {
            return "Trend context";
        }
        if (containsAny(normalized, "breakout", "breakdown", "close", "reversal", "price")) {
            return "Price action";
        }
        return "Market context";
    }

    static boolean isCautionReason(String reason) {
        String normalized = reason.toLowerCase(Locale.ROOT);
        return containsAny(normalized,
                "+0/",
                "lowered confidence",
                "below the calibrated",
                "was unavailable",
                "insufficient",
                "not confirmed",
                "without confirmation",
                "weak evidence",
                "missing data",
                "confidence reduced",
                "penalty");
    }

    static boolean containsAny(String value, String... candidates) {
        for (String candidate : candidates) {
            if (value.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    static String patternLabel(CandlePattern pattern) {
        return pattern == null ? "Unknown pattern" : pattern.label();
    }

    static String directionDisplayLabel(CandlePattern pattern,
                                                TradeSignal direction,
                                                SignalLifecycleView lifecycle) {
        if (direction == null) return "Signal";
        if (CandlestickSignalLifecyclePolicy.requiresNextCandleConfirmation(pattern)
                && lifecycle != null) {
            String directionName = direction == TradeSignal.SELL ? "sell/short" : "buy";
            return switch (lifecycle.status()) {
                case POTENTIAL -> "Potential " + directionName;
                case REJECTED -> "Rejected " + directionName + " candidate";
                case DETECTED -> "Detected " + directionName;
                case CONFIRMED -> "Confirmed " + directionName;
                case INVALIDATED -> "Invalidated " + directionName;
                case EXPIRED -> "Expired " + directionName;
            };
        }
        // Elliott and harmonic names describe the structure ("Bearish wave V end"), which can read
        // as the opposite of the trade; say plainly which way price is expected to move.
        return direction == TradeSignal.SELL ? "Sell/short · turn down expected" : "Buy · turn up expected";
    }

    static LocalDate signalDate(Long timestamp) {
        if (timestamp == null) {
            return null;
        }
        return Instant.ofEpochSecond(timestamp).atZone(ZoneOffset.UTC).toLocalDate();
    }

    static String signalPeriodLabel(TimeInterval interval, Long timestamp) {
        return SignalPeriodFormatter.format(timestamp, interval, ZoneOffset.UTC);
    }

    /** Still running: a pending setup, or an open Elliott or harmonic trade plan or projection. */
    static boolean signalActive(AlertPatternFamily family, SignalLifecycleView plan) {
        if (family == AlertPatternFamily.ELLIOTT_WAVE && plan.elliottTradePlanStatus() != null) {
            return "ACTIVE".equals(plan.elliottTradePlanStatus()) || "PROJECTION_ONLY".equals(plan.elliottTradePlanStatus());
        }
        if (family == AlertPatternFamily.HARMONIC_FORMATION && plan.harmonicStopStatus() != null) {
            return "ACTIVE".equals(plan.harmonicStopStatus()) || "PROJECTION_ONLY".equals(plan.harmonicStopStatus());
        }
        return plan.status() == SignalLifecycleStatus.POTENTIAL || plan.status() == SignalLifecycleStatus.DETECTED;
    }

    /**
     * A signal's status mark wherever signals are listed: waiting while a pattern waits for the price to confirm it
     * (the rows worth a look), open while a trade or projection is still measured, done once finished. Gains and
     * losses are coloured on the result, not here.
     */
    static String signalTone(AlertPatternFamily family, SignalLifecycleView plan) {
        if (!signalActive(family, plan)) return "done";
        // A harmonic trade already open with its stop is running, not waiting.
        boolean waiting = !"ACTIVE".equals(plan.harmonicStopStatus())
                && (plan.status() == SignalLifecycleStatus.POTENTIAL || plan.status() == SignalLifecycleStatus.DETECTED);
        return waiting ? "waiting" : "open";
    }
}
