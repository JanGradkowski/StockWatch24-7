package org.example.stockwatch247.service;

import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.SignalStength;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.example.stockwatch247.service.SignalDescriptions.*;

/**
 * What {@link AlertRuleService} hands to the pages and the API: followed stocks, signals, the archive and the signal report.
 */
public final class AlertViews {
    private AlertViews() { }

    public record TrackedAlertView(
            Long id,
            String symbol,
            String companyName,
            TimeInterval interval,
            String intervalLabel,
            String researchHorizonLabel,
            String researchHorizonSummary,
            String researchHorizonDisclaimer,
            AlertPatternFamily patternFamily,
            String familyLabel,
            TradeSignal tradeSignal,
            long eventCount
    ) {
    }

    public record ActiveOutlookSummary(Long id, String familyLabel, String interval, String intervalLabel) { }

    public record TrackedCompanyView(
            Long representativeAlertId,
            String symbol,
            String companyName,
            InstrumentType instrumentType,
            String instrumentTypeLabel,
            String instrumentGroup,
            int ruleCount,
            List<String> intervalLabels,
            List<String> familyLabels,
            List<TradeSignal> tradeSignals,
            long unreadSignalCount
    ) {
    }

    public record LatestSignalView(
            Long id,
            String symbol,
            String companyName,
            AlertPatternFamily patternFamily,
            String familyLabel,
            CandlePattern pattern,
            String patternLabel,
            TradeSignal tradeSignal,
            TimeInterval interval,
            String intervalLabel,
            String researchHorizonLabel,
            String researchHorizonSummary,
            String researchHorizonDisclaimer,
            Integer setupScore,
            String setupBand,
            String scoreVersion,
            Long signalCandleTimestamp,
            LocalDate signalDate,
            String signalPeriodLabel,
            java.time.LocalDateTime sentAt,
            boolean hasBeenRead,
            SignalLifecycleView lifecycle
    ) {
        public Integer confidenceScore() {
            return setupScore;
        }

        public String confidenceBand() {
            return setupBand;
        }

        public String directionLabel() {
            return directionDisplayLabel(pattern, tradeSignal, lifecycle);
        }

        /** The status mark, as the signal lists show it: waiting, open or done. */
        public String tone() {
            return lifecycle == null ? "open" : signalTone(patternFamily, lifecycle);
        }

    }

    public record AlertRuleSignalHistory(
            TrackedAlertView alert,
            List<AlertEventView> events
    ) {
    }

    public record CompanySignalHistory(
            String symbol,
            String companyName,
            int ruleCount,
            long eventCount,
            List<AlertRuleSignalHistory> columns
    ) {
    }

    public record AlertEventView(
            Long id,
            CandlePattern pattern,
            String patternLabel,
            TradeSignal tradeSignal,
            SignalStength strength,
            String setupStrengthLabel,
            String setupBand,
            Integer setupScore,
            Integer factorySetupScore,
            String analysisProfileVersion,
            String analysisProfileLabel,
            String scoreVersion,
            Long signalCandleTimestamp,
            LocalDate signalDate,
            String signalPeriodLabel,
            Double closePrice,
            java.time.LocalDateTime sentAt,
            java.time.LocalDateTime initialEmailSentAt,
            boolean hasBeenRead,
            SignalLifecycleView lifecycle
    ) {
        public Integer confidenceScore() {
            return setupScore;
        }

        public String directionLabel() {
            return directionDisplayLabel(pattern, tradeSignal, lifecycle);
        }

    }

    public record CompanySignalArchive(
            Long representativeAlertId,
            String symbol,
            String companyName,
            SignalArchivePage archive
    ) {
    }

    public record SignalArchivePage(
            List<SignalArchiveEntry> signals,
            int page,
            int totalPages,
            long totalSignals,
            String sort,
            String direction,
            boolean hasPrevious,
            boolean hasNext
    ) {
        public int displayPage() {
            return totalPages == 0 ? 0 : page + 1;
        }

        public String groupKey(SignalArchiveEntry entry) {
            return entry.groupKey(sort);
        }

        public String groupLabel(SignalArchiveEntry entry) {
            return entry.groupLabel(sort);
        }

        public String groupDetail(SignalArchiveEntry entry) {
            return entry.groupDetail(sort);
        }
    }

    public record SignalArchiveEntry(
            LatestSignalView signal,
            SignalArchiveOutcome outcome,
            List<SignalArchiveOutcome> stageOutcomes,
            SignalArchiveQuery.ActivitySignal activity,
            SignalArchiveQuery.AlertTrigger trigger,
            List<LatestSignalView> samePoint
    ) {
        public SignalArchiveEntry(LatestSignalView signal,SignalArchiveOutcome outcome,List<SignalArchiveOutcome> stageOutcomes) {
            this(signal,outcome,stageOutcomes,null,null);
        }
        public SignalArchiveEntry(LatestSignalView signal, SignalArchiveOutcome outcome, List<SignalArchiveOutcome> stageOutcomes,
                                  SignalArchiveQuery.ActivitySignal activity, SignalArchiveQuery.AlertTrigger trigger) {
            this(signal, outcome, stageOutcomes, activity, trigger, List.of());
        }
        public SignalArchiveEntry {
            stageOutcomes = stageOutcomes == null ? List.of() : List.copyOf(stageOutcomes);
            samePoint = samePoint == null ? List.of() : List.copyOf(samePoint);
        }

        /** This row with the other signals that end at its point (see SamePointSignals). */
        public SignalArchiveEntry withSamePoint(List<LatestSignalView> others) {
            return new SignalArchiveEntry(signal, outcome, stageOutcomes, activity, trigger, others);
        }

        /** A technical row is read once every signal at its point is. */
        public boolean pointRead() {
            return signal != null && signal.hasBeenRead() && samePoint.stream().allMatch(LatestSignalView::hasBeenRead);
        }

        /**
         * Still running, as the archive's Active tab counts it: a pending setup, an open trade plan or projection, or
         * a custom alert trigger still being measured.
         */
        public boolean active() {
            if (trigger != null) return trigger.open();
            if (activity != null) return false;
            return signalActive(signal.patternFamily(), signal.lifecycle());
        }

        /**
         * The status mark: waiting while a pattern waits for the price to confirm it (the rows worth a look), open while
         * a trade, projection or trigger is still measured, done once finished. Gains and losses are coloured on the
         * result, not here.
         */
        public String tone() {
            if (signal != null) return signalTone(signal.patternFamily(), signal.lifecycle());
            return active() ? "open" : "done";
        }

        /**
         * The status word's message key: how a finished Elliott or harmonic plan ended (target, stop, time limit, not
         * filled), the stop while a harmonic trade is open, or null for the pattern's own status.
         */
        public String statusWordKey() {
            if (signal == null) return null;
            SignalLifecycleView plan = signal.lifecycle();
            boolean harmonic = signal.patternFamily() == AlertPatternFamily.HARMONIC_FORMATION;
            String status = signal.patternFamily() == AlertPatternFamily.ELLIOTT_WAVE ? plan.elliottTradePlanStatus()
                    : harmonic ? plan.harmonicStopStatus() : null;
            if (status == null) return null;
            if (active()) return harmonic && "ACTIVE".equals(status) ? "signals.statusWord.activeStop" : null;
            return switch (status) {
                case "TARGET_REACHED" -> "signals.statusWord.targetReached";
                case "STOPPED" -> "signals.statusWord.stopBreached";
                case "TIME_STOPPED" -> harmonic ? "signals.statusWord.timeStop" : "signals.statusWord.timeLimit";
                case "NOT_FILLED" -> "signals.statusWord.notFilled";
                case "STRUCTURE_INVALIDATED" -> "signals.statusWord.invalidated";
                case "STAGE_COMPLETED" -> "signals.statusWord.stageCompleted";
                case "REVISED" -> "signals.statusWord.revised";
                default -> null;
            };
        }

        /** When the signal, filing or trigger arrived. */
        public java.time.LocalDateTime received() {
            return trigger != null ? trigger.received() : activity != null ? activity.received() : signal.sentAt();
        }

        private String groupKey(String sortKey) {
            if (trigger != null) return switch (sortKey) {
                case "ticker" -> trigger.symbol(); case "interval" -> trigger.interval().name(); case "confidence" -> "unrated";
                case "status" -> trigger.status(); case "trade-return" -> trigger.outcomeReturn() == null ? "unavailable" : returnGroupKey(trigger.outcomeReturn());
                default -> trigger.received().toLocalDate().toString();
            };
            if (activity!=null) return switch(sortKey) {
                case "ticker" -> activity.symbol(); case "interval" -> "activity"; case "confidence" -> "unrated";
                case "status" -> "RECORDED"; case "trade-return" -> "unavailable"; default -> activity.received().toLocalDate().toString();
            };
            return switch (sortKey) {
                case "ticker" -> signal.symbol();
                case "interval" -> signal.interval().name();
                case "confidence" -> confidenceGroupKey();
                case "status" -> signal.lifecycle().status().name();
                case "trade-return" -> returnGroupKey(outcome.returnPercent());
                default -> signal.sentAt().toLocalDate().toString();
            };
        }

        private String groupLabel(String sortKey) {
            if (trigger != null) return switch (sortKey) {
                case "ticker" -> trigger.symbol(); case "interval" -> trigger.interval().analysisLabel();
                case "confidence" -> "Score unavailable";
                case "status" -> "MATCHED_ON_APPLY".equals(trigger.status()) ? "Matched at save" : "Triggered";
                case "trade-return" -> returnGroupLabel(trigger.outcomeReturn());
                default -> trigger.received().format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH));
            };
            if (activity!=null) return switch(sortKey) {
                case "ticker" -> activity.symbol(); case "interval" -> "Filings"; case "confidence" -> "Score unavailable";
                case "status" -> "Recorded activity"; case "trade-return" -> "Return unavailable";
                default -> activity.received().format(DateTimeFormatter.ofPattern("d MMMM yyyy",Locale.ENGLISH));
            };
            return switch (sortKey) {
                case "ticker" -> signal.symbol();
                case "interval" -> signal.intervalLabel();
                case "confidence" -> switch (confidenceGroupKey()) {
                    case "high" -> "High score · 85–100";
                    case "medium" -> "Moderate score · 75–84";
                    case "low" -> "Lower score · 0–74";
                    default -> "Score unavailable";
                };
                case "status" -> signal.lifecycle().label();
                case "trade-return" -> returnGroupLabel(outcome.returnPercent());
                default -> signal.sentAt().format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH));
            };
        }

        private String groupDetail(String sortKey) {
            if (trigger != null) return sortKey.equals("ticker") ? trigger.companyName() : null;
            if (activity!=null) return sortKey.equals("ticker")?activity.companyName():null;
            return switch (sortKey) {
                case "ticker" -> signal.companyName();
                case "interval" -> switch (signal.interval()) {
                    case DAILY -> "Daily signals";
                    case WEEKLY -> "Weekly signals";
                    case MONTHLY -> "Monthly signals";
                    default -> "Signals for this interval";
                };
                case "confidence" -> "Rows sorted by exact confidence score";
                case "status" -> "Signal lifecycle status";
                case "trade-return" -> "Close-based trade outcome from the stored trade plan";
                default -> null;
            };
        }

        private String confidenceGroupKey() {
            return signal.setupBand() == null ? "unrated" : signal.setupBand();
        }

        private String returnGroupKey(Double value) {
            if (value == null) {
                return "unavailable";
            }
            if (value > 0.0) {
                return "positive";
            }
            return value < 0.0 ? "negative" : "flat";
        }

        private String returnGroupLabel(Double value) {
            return switch (returnGroupKey(value)) {
                case "positive" -> "Positive return";
                case "negative" -> "Negative return";
                case "flat" -> "Flat return";
                default -> "Return unavailable";
            };
        }
    }

    private static final String PROJECTION_PREFIX = "Projection · ";

    /**
     * One signal's result in the archive. {@code pending} marks the short wait for the next candle, the
     * only time a signal has no value yet.
     */
    public record SignalArchiveOutcome(
            boolean available,
            String label,
            Double returnPercent,
            Double price,
            String detail,
            boolean pending
    ) {
        static SignalArchiveOutcome available(String label,
                                                      double returnPercent,
                                                      double price,
                                                      String detail) {
            return new SignalArchiveOutcome(true, label, returnPercent, price, detail, false);
        }

        static SignalArchiveOutcome unavailable(String label, String detail) {
            return new SignalArchiveOutcome(false, label, null, null, detail, false);
        }

        /** No value yet because the next candle has not completed. */
        static SignalArchiveOutcome pending(String label, String detail) {
            return new SignalArchiveOutcome(false, label, null, null, detail, true);
        }

        /** Following the plan opened no position (not filled, or a rejected candidate), so the result is 0%. */
        static SignalArchiveOutcome noTrade(String label, String detail) {
            return new SignalArchiveOutcome(true, label, 0.0, null, detail, false);
        }

        /**
         * The same result marked as a projection: the plan did not qualify as a trade, so this is what the
         * signal would have made or lost had it been traded with the same entry, stop, target and horizon.
         */
        SignalArchiveOutcome asProjection() {
            return projection() ? this
                    : new SignalArchiveOutcome(available, PROJECTION_PREFIX + label, returnPercent, price, detail, pending);
        }

        public boolean projection() {
            return label != null && label.startsWith(PROJECTION_PREFIX);
        }

        public String valueLabel() {
            if (!available || returnPercent == null) {
                return "N/A";
            }
            if (label != null && label.endsWith("Stop loss reached") && price != null) {
                return String.format(Locale.ROOT, "%.2f (%+.2f%%)", price, returnPercent);
            }
            if (returnPercent == 0.0) return "0.00%";
            return String.format(Locale.ROOT, "%+.2f%%", returnPercent);
        }

        public String priceDetail() {
            if (price == null) {
                return detail;
            }
            return detail + " · " + String.format(Locale.ROOT, "%.2f", price);
        }
    }

    public record SignalDetailView(
            Long id,
            Long alertRuleId,
            boolean alertRuleActive,
            String symbol,
            String companyName,
            TimeInterval interval,
            String intervalLabel,
            String researchHorizonLabel,
            String researchHorizonSummary,
            String researchHorizonDisclaimer,
            AlertPatternFamily patternFamily,
            String familyLabel,
            CandlePattern pattern,
            String patternLabel,
            TradeSignal tradeSignal,
            String setupStrengthLabel,
            String setupBand,
            Integer setupScore,
            Integer factorySetupScore,
            String analysisProfileVersion,
            String analysisProfileLabel,
            String scoreVersion,
            Integer elliottV1EligibilityScore,
            String setupExplanation,
            Long signalCandleTimestamp,
            LocalDate signalDate,
            String signalPeriodLabel,
            Double closePrice,
            java.time.LocalDateTime sentAt,
            java.time.LocalDateTime initialEmailSentAt,
            SignalChartView chart,
            ObservedPriceOutcomeView observedOutcome,
            SignalResultsView results,
            SignalLifecycleView lifecycle,
            ElliottProjectionService.ProjectionSetView elliottProjection,
            List<ElliottProjectionService.ProjectionSetView> elliottProjectionHistory,
            List<ElliottTradePlanService.StagePlanView> elliottTradePlans,
            List<SignalReasonView> reasons,
            boolean reasonsAvailable
    ) {
        public SignalDetailView {
            elliottProjectionHistory = elliottProjectionHistory == null
                    ? List.of() : List.copyOf(elliottProjectionHistory);
            elliottTradePlans = elliottTradePlans == null
                    ? List.of() : List.copyOf(elliottTradePlans);
        }

        public String strengthLabel() {
            return setupStrengthLabel;
        }

        public String confidenceBand() {
            return setupBand;
        }

        public Integer confidenceScore() {
            return setupScore;
        }

        public String confidenceExplanation() {
            return setupExplanation;
        }

        public String directionLabel() {
            return directionDisplayLabel(pattern, tradeSignal, lifecycle);
        }

    }

    public record SignalChartView(
            boolean available,
            String unavailableReason,
            List<SignalChartCandleView> candles,
            Long trendStartTimestamp,
            Long patternStartTimestamp,
            Long signalTimestamp,
            int patternCandleCount,
            String trendLabel,
            String summary,
            ElliottWaveChartView elliottWave,
            HarmonicChartView harmonic
    ) {
        static SignalChartView unavailable(String reason) {
            return new SignalChartView(false, reason, List.of(), null, null, null, 0, null, null, null, null);
        }

        public SignalChartView {
            candles = List.copyOf(candles);
        }
    }

    public record SignalChartCandleView(
            long timestamp,
            double open,
            double high,
            double low,
            double close
    ) {
    }

    public record SignalResultsView(
            boolean available,
            String unavailableReason,
            int minimumForwardCandles,
            int availableForwardCandles,
            Double signalClose,
            Long signalTimestamp,
            TradeSignal tradeSignal,
            String outcomeLabel,
            String bestActionLabel,
            List<SignalResultPointView> points,
            String measurementStartLabel
    ) {
        static SignalResultsView unavailable(String reason, int availableForwardCandles) {
            return new SignalResultsView(
                    false,
                    reason,
                    MINIMUM_RESULT_CANDLES,
                    availableForwardCandles,
                    null,
                    null,
                    null,
                    "Outcome unavailable",
                    "Best reversal unavailable",
                    List.of(),
                    null
            );
        }

        public SignalResultsView {
            points = List.copyOf(points);
        }
    }

    public record SignalResultPointView(
            int candleNumber,
            long timestamp,
            String periodLabel,
            double close,
            double directionalReturnPercent,
            double directionalPriceDifference
    ) {
    }

    public record ElliottWaveSignalCard(
            Long eventId,
            String cycleKey,
            ElliottSignalStage stage,
            String stageLabel,
            TradeSignal tradeSignal,
            SignalLifecycleStatus status,
            String statusClass,
            Long signalTimestamp,
            String signalPeriodLabel,
            boolean outcomeAvailable,
            int requiredForwardCandles,
            int availableForwardCandles,
            Double bestDirectionalReturnPercent,
            Double windowEndDirectionalReturnPercent,
            String outcomeLabel,
            String outcomeNote,
            String unavailableReason,
            String detailUrl
    ) {
    }

    public record ElliottWaveChartView(
            String direction,
            boolean correctionComplete,
            List<ElliottWaveChartPointView> points,
            Long confirmationTimestamp,
            double waveTwoRetracement,
            double waveFourRetracement,
            ElliottWaveDetectionService.ImpulseVariant impulseVariant,
            ElliottWaveDetectionService.CorrectionVariant correctionVariant
    ) {
        public ElliottWaveChartView {
            points = List.copyOf(points);
        }
    }

    public record ElliottWaveChartPointView(
            String label,
            Long timestamp,
            double price,
            String pivotType
    ) {
    }

    public record HarmonicChartView(
            String direction,
            List<HarmonicChartPointView> points,
            Map<String, Double> measurements,
            Long endpointTimestamp,
            Double endpointPrice,
            Long confirmationTimestamp
    ) {
        public HarmonicChartView {
            points = List.copyOf(points);
            measurements = Map.copyOf(measurements);
        }
    }

    public record HarmonicChartPointView(String label, long timestamp, double price, String pivotType) {
    }

    public record ObservedPriceOutcomeView(
            boolean tracked,
            boolean outcomeAvailable,
            String unavailableReason,
            String statusLabel,
            String statusClass,
            String summary,
            String timeStopLabel,
            Double patternHigh,
            Double patternLow,
            Long evaluationTimestamp,
            String evaluationPeriodLabel,
            Double evaluationClose,
            Double directionalReturnPercent,
            Double bestDirectionalMovePercent,
            Double worstDirectionalMovePercent,
            String impactLabel
    ) {
        static ObservedPriceOutcomeView unavailable(String reason) {
            return new ObservedPriceOutcomeView(
                    false, false, reason, "Unavailable", "pending", reason, null,
                    null, null, null, null, null, null, null, null, "Outcome unavailable"
            );
        }

        ObservedPriceOutcomeView asProjection() {
            return new ObservedPriceOutcomeView(tracked, outcomeAvailable, unavailableReason,
                    PROJECTION_PREFIX + statusLabel, statusClass, summary, timeStopLabel, patternHigh, patternLow,
                    evaluationTimestamp, evaluationPeriodLabel, evaluationClose, directionalReturnPercent,
                    bestDirectionalMovePercent, worstDirectionalMovePercent, impactLabel);
        }

    }

    public record SignalLifecycleView(
            SignalLifecycleStatus status,
            String label,
            String cssClass,
            boolean tracked,
            boolean terminal,
            boolean immediateConfirmationRequired,
            String summary,
            Double patternHigh,
            Double patternLow,
            Double confirmationTriggerPrice,
            Double invalidationPrice,
            Integer confirmationWindowCandles,
            Double entryPrice,
            Double stopLossPrice,
            Double profitTargetPrice,
            Double rewardRiskRatio,
            Double elliottTargetMidPrice,
            Double elliottTargetZoneLow,
            Double elliottTargetZoneHigh,
            String elliottTargetBasis,
            Double elliottRequiredRewardRiskRatio,
            boolean elliottTradeActionable,
            String elliottTradePlanStatus,
            Long elliottTradeResolutionTimestamp,
            Double elliottTradeResolutionClose,
            String elliottTradeResolutionReason,
            String harmonicStopBasis,
            String harmonicStopFormula,
            Double harmonicStopBufferAmount,
            Double harmonicStopBufferPercent,
            Double harmonicStopDistancePercent,
            String harmonicStopStatus,
            Long harmonicStopResolutionTimestamp,
            Double harmonicStopResolutionPrice,
            String harmonicStopResolutionReason,
            Double harmonicEndpointPrice,
            Double structuralStopPrice,
            Double configuredStopLossPrice,
            boolean atrCircuitBreakerApplied,
            Double atrValue,
            Integer atrPeriod,
            Double atrMultiplier,
            Double activationThresholdPercent,
            Double confirmationMovePercent,
            Double invalidationMovePercent,
            Long detectionCandleTimestamp,
            String detectionPeriodLabel,
            Double detectionClosePrice,
            Integer resolutionCandleOffset,
            Long resolutionCandleTimestamp,
            String resolutionPeriodLabel,
            Double resolutionClosePrice,
            java.time.LocalDateTime updatedAt,
            java.time.LocalDateTime followUpSentAt,
            Double elliottEndpointPrice,
            org.example.stockwatch247.model.enums.ElliottSignalStage elliottSignalStage,
            String resolutionReason,
            boolean developingElliottCycle,
            String elliottCorrectionType,
            String elliottForecastLabel,
            List<String> elliottTransitionHistory,
            Boolean tradeActionable, String tradeQualification, Double tradeRiskAtr, Double tradeRiskPercent,
            Double secondaryTargetPrice, Integer tradeHorizonCandles, String tradePlanVersion, Double tradeResolutionPrice,
            String tradeFillStatus, String entryPeriodLabel
    ) {
        public boolean awaitingFill() { return "AWAITING_FILL".equals(tradeFillStatus); }
        public boolean notFilled() { return "NOT_FILLED".equals(tradeFillStatus); }
        public boolean filledAtOpen() { return "FILLED".equals(tradeFillStatus); }

        public SignalLifecycleView {
            elliottTransitionHistory = elliottTransitionHistory == null
                    ? List.of() : List.copyOf(elliottTransitionHistory);
        }
    }

    public record SignalReasonView(
            int order,
            String category,
            String text,
            boolean caution,
            String scoreLabel,
            String statusLabel,
            List<SignalReasonDetailView> details,
            boolean scored
    ) {
        public SignalReasonView {
            details = List.copyOf(details);
        }
    }

    public record SignalReasonDetailView(
            String label,
            String text,
            String scoreLabel
    ) {
    }

    public record AlertRuleChange(
            TimeInterval interval,
            TradeSignal signal,
            AlertPatternFamily patternFamily,
            boolean active
    ) {
    }

    public record ActiveRuleSummary(
            Long id,
            String patternFamily,
            String familyLabel,
            String interval,
            String intervalLabel,
            String tradeSignal
    ) {
    }
}
