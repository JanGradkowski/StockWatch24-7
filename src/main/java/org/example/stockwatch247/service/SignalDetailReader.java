package org.example.stockwatch247.service;

import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.repository.AlertEventRepository;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.AlertViews.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;

import static org.example.stockwatch247.service.SignalDescriptions.*;

/**
 * One signal's report: its chart, plan, result and, for older Elliott signals, the wave structure worked out again.
 */
final class SignalDetailReader {
    private final AlertEventRepository alertEventRepository;
    private final CandleRepository candleRepository;
    private final CandleCompletionService candleCompletionService;
    private final TechnicalIndicatorEnrichmentService enrichmentService;
    private final CandlePatternDetectionService detectionService;
    private final AnalysisPreferencesService preferencesService;
    /** The Elliott detector with a user's settings for an interval. */
    private final BiFunction<User, TimeInterval, ElliottWaveDetectionService> elliottDetectors;
    private ElliottTradePlanService elliottTradePlanService;
    private ElliottProjectionService elliottProjectionService;
    private org.springframework.transaction.support.TransactionTemplate detailTransaction;

    SignalDetailReader(AlertEventRepository alertEventRepository, CandleRepository candleRepository,
                       CandleCompletionService candleCompletionService, TechnicalIndicatorEnrichmentService enrichmentService,
                       CandlePatternDetectionService detectionService, AnalysisPreferencesService preferencesService,
                       BiFunction<User, TimeInterval, ElliottWaveDetectionService> elliottDetectors) {
        this.alertEventRepository = alertEventRepository;
        this.candleRepository = candleRepository;
        this.candleCompletionService = candleCompletionService;
        this.enrichmentService = enrichmentService;
        this.detectionService = detectionService;
        this.preferencesService = preferencesService;
        this.elliottDetectors = elliottDetectors;
    }

    void setElliottTradePlans(ElliottTradePlanService elliottTradePlanService) { this.elliottTradePlanService = elliottTradePlanService; }

    void setElliottProjections(ElliottProjectionService elliottProjectionService) { this.elliottProjectionService = elliottProjectionService; }

    void setTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
        // Not read-only: the detail was built in an ordinary transaction before, and still is.
        detailTransaction = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    private MeasurementAnchor measurementAnchor(AlertEvent event, TimeInterval interval) {
        if (event.awaitingFill() && event.getLifecycleStatus() == SignalLifecycleStatus.DETECTED) {
            return MeasurementAnchor.unavailable("Awaiting the entry at the next candle's open");
        }
        if (event.notFilled()) {
            return MeasurementAnchor.unavailable(
                    "No result because the next candle opened beyond the stop or target, so no trade was entered");
        }
        if ("FILLED".equals(event.getTradeFillStatus()) && event.getTradeEntryTimestamp() != null
                && event.getTradeEntryPrice() != null) {
            // Entered at this candle's open, so its own close is the first measured result.
            return new MeasurementAnchor(true, event.getTradeEntryTimestamp(), event.getTradeEntryPrice(),
                    "From the next candle's open · " + signalPeriodLabel(interval, event.getTradeEntryTimestamp()),
                    null, true);
        }
        if (isOneCandleReversal(event)) {
            if (event.getLifecycleStatus() == SignalLifecycleStatus.POTENTIAL) {
                return MeasurementAnchor.unavailable("Awaiting next-candle confirmation");
            }
            if (event.getLifecycleStatus() == SignalLifecycleStatus.REJECTED) {
                return MeasurementAnchor.unavailable("No result because the candidate was rejected");
            }
            if (event.getDetectionCandleTimestamp() == null
                    || event.getDetectionClosePrice() == null
                    || !Double.isFinite(event.getDetectionClosePrice())
                    || event.getDetectionClosePrice() <= 0.0) {
                return MeasurementAnchor.unavailable("Detection candle close unavailable");
            }
            return new MeasurementAnchor(
                    true,
                    event.getDetectionCandleTimestamp(),
                    event.getDetectionClosePrice(),
                    "From detection candle close · "
                            + signalPeriodLabel(interval, event.getDetectionCandleTimestamp()),
                    null);
        }
        if (event.getSignalCandleTimestamp() == null || event.getClosePrice() == null
                || !Double.isFinite(event.getClosePrice()) || event.getClosePrice() <= 0.0) {
            return MeasurementAnchor.unavailable("Recorded signal close unavailable");
        }
        return new MeasurementAnchor(
                true,
                event.getSignalCandleTimestamp(),
                event.getClosePrice(),
                "From signal candle close · "
                        + signalPeriodLabel(interval, event.getSignalCandleTimestamp()),
                null);
    }

    private double percentMove(double entry, double exit) {
        return ((exit - entry) / entry) * 100.0;
    }

    /**
     * Viewing never changes state; the page marks the signal read with a separate POST. An older Elliott signal's
     * structure, which needs a scan of its history, is worked out before the transaction that reads the signal, so no database
     * connection is held while it runs.
     */
    SignalDetailView getSignalDetail(User user, Long alertEventId) {
        if (detailTransaction == null) return signalDetail(user, alertEventId);
        try (var scope = AnalysisComputationScope.open()) {
            LegacyElliottInput legacy = detailTransaction.execute(status -> legacyElliottInput(user, alertEventId));
            // The signal is the user's own (the query requires it), so the user's settings are the rule's.
            if (legacy != null) legacyElliottStructure(legacy.event(), legacy.rule(), user, legacy.candles(), legacy.signalIndex());
            return detailTransaction.execute(status -> signalDetail(user, alertEventId));
        }
    }

    /** What an Elliott signal without a stored structure needs for its scan; null for every other signal. */
    private record LegacyElliottInput(AlertEvent event, AlertRule rule, List<Candle> candles, int signalIndex) { }

    private LegacyElliottInput legacyElliottInput(User user, Long alertEventId) {
        AlertEvent event = alertEventRepository.findOwnedByIdAndUser(alertEventId, user).orElse(null);
        if (event == null || event.getId() == null || event.getPattern() == null || event.getSignalCandleTimestamp() == null) return null;
        AlertRule rule = event.getAlertRule();
        if (normalizeFamily(rule.getPatternFamily()) != AlertPatternFamily.ELLIOTT_WAVE
                || toStoredDevelopingElliottWaveView(event, rule) != null) return null;
        List<Candle> candles = chartCandles(rule);
        int signalIndex = candleIndex(candles, event.getSignalCandleTimestamp());
        return signalIndex < 0 ? null : new LegacyElliottInput(event, rule, candles, signalIndex);
    }

    private SignalDetailView signalDetail(User user, Long alertEventId) {
        AlertEvent event = alertEventRepository.findOwnedByIdAndUser(alertEventId, user)
                .orElseThrow(() -> new IllegalArgumentException("Signal event not found."));
        AlertRule rule = event.getAlertRule();
        CandlestickHorizonGuidance.Guidance horizonGuidance = CandlestickHorizonGuidance
                .forSignal(rule.getPatternFamily(), rule.getInterval())
                .orElse(null);
        List<String> storedReasons = event.getConfidenceReasons();
        List<SignalReasonView> reasons = new ArrayList<>();
        for (int index = 0; index < storedReasons.size(); index++) {
            String reason = storedReasons.get(index);
            SignalScoreBreakdown.Section section = SignalScoreBreakdown.parse(
                    reason,
                    reasonCategory(reason),
                    event.getTradeSignal()
            );
            reasons.add(new SignalReasonView(
                    index + 1,
                    section.category(),
                    reason,
                    isCautionReason(reason),
                    section.scoreLabel(),
                    section.status(),
                    section.details().stream()
                            .map(detail -> new SignalReasonDetailView(
                                    detail.label(),
                                    detail.text(),
                                    detail.score()
                            ))
                            .toList(),
                    section.scored()
            ));
        }
        SignalChartView chart = toSignalChartView(event, rule);
        ObservedPriceOutcomeView observedOutcome = toObservedPriceOutcome(event, rule, chart);
        SignalResultsView results = toSignalResults(event, rule, chart);

        ElliottProjectionService.ProjectionSetView elliottProjection =
                elliottProjectionService == null ? null
                        : elliottProjectionService.latestVisible(event.getId(), user).orElse(null);
        List<ElliottProjectionService.ProjectionSetView> elliottProjectionHistory =
                elliottProjectionService == null ? List.of()
                        : elliottProjectionService.history(event.getId(), user);

        return new SignalDetailView(
                event.getId(),
                rule.getId(),
                rule.isActive(),
                rule.getStockAsset().getTickerSymbol(),
                rule.getStockAsset().getCompanyName(),
                rule.getInterval(),
                intervalLabel(rule.getInterval()),
                horizonGuidance == null ? null : horizonGuidance.label(),
                horizonGuidance == null ? null : horizonGuidance.summary(),
                horizonGuidance == null ? null : horizonGuidance.disclaimer(),
                normalizeFamily(rule.getPatternFamily()),
                familyLabel(rule.getPatternFamily()),
                event.getPattern(),
                patternLabel(event.getPattern()),
                event.getTradeSignal(),
                setupStrengthLabel(event.getSignalStrength(), event.getConfidenceScore()),
                setupBand(event.getConfidenceScore()),
                event.getConfidenceScore(),
                event.getFactoryConfidenceScore(),
                event.getAnalysisProfileVersion(),
                "PERSONALIZED_V1".equals(event.getScoreVersion()) ? "Custom profile" : "Factory profile",
                event.getScoreVersion(),
                event.getElliottV1EligibilityScore(),
                setupExplanation(event.getConfidenceScore(), event.getScoreVersion()),
                event.getSignalCandleTimestamp(),
                signalDate(event.getSignalCandleTimestamp()),
                signalPeriodLabel(rule.getInterval(), event.getSignalCandleTimestamp()),
                event.getClosePrice(),
                event.getSentAt(),
                event.getInitialEmailSentAt(),
                chart,
                observedOutcome,
                results,
                toLifecycleView(event, rule.getInterval(), normalizeFamily(rule.getPatternFamily())),
                elliottProjection,
                elliottProjectionHistory,
                elliottTradePlanService == null ? List.of()
                        : elliottTradePlanService.history(event.getId(), user),
                List.copyOf(reasons),
                !reasons.isEmpty()
        );
    }

    /** Adds projections to Elliott signals recorded before projections were stored at detection time. */
    void backfillElliottProjection(Long alertEventId) {
        AlertEvent event = alertEventRepository.findById(alertEventId).orElse(null);
        if (event == null || event.getAlertRule() == null) return;
        backfillExistingElliottProjection(event, event.getAlertRule(),
                toSignalChartView(event, event.getAlertRule()));
    }

    private void backfillExistingElliottProjection(
            AlertEvent event,
            AlertRule rule,
            SignalChartView chart) {
        if (elliottProjectionService == null || event == null || rule == null
                || normalizeFamily(rule.getPatternFamily()) != AlertPatternFamily.ELLIOTT_WAVE
                || event.getTradeSignal() == null
                || chart == null || !chart.available() || chart.elliottWave() == null
                || chart.elliottWave().points().isEmpty()) {
            return;
        }
        ElliottSignalStage stage = projectionStage(event);
        if (stage == null) return;
        List<ElliottWaveDetectionService.ElliottWavePoint> points = chart.elliottWave().points().stream()
                .map(point -> new ElliottWaveDetectionService.ElliottWavePoint(
                        point.label(), point.timestamp(), point.price(), point.pivotType()))
                .toList();
        String symbol = rule.getStockAsset().getTickerSymbol();
        String apiInterval = toApiInterval(rule.getInterval());
        List<Candle> candles = chart.candles().stream()
                .map(candle -> new Candle(
                        symbol, apiInterval, candle.timestamp(), candle.open(), candle.high(),
                        candle.low(), candle.close(), null))
                .toList();
        boolean created = elliottProjectionService.backfillIfMissing(
                event, stage, chart.elliottWave().direction(),
                event.getTradeSignal(), event.getSignalCandleTimestamp(),
                event.getClosePrice() == null ? points.getLast().price() : event.getClosePrice(),
                points, candles, rule.getInterval());
        if (created) {
            elliottProjectionService.evaluateOpenProjections(symbol, rule.getInterval(), candles);
        }
    }

    private ElliottSignalStage projectionStage(AlertEvent event) {
        if (event.getElliottSignalStage() != null) return event.getElliottSignalStage();
        if (event.getPattern() == null) return null;
        String pattern = event.getPattern().name();
        if (pattern.contains("WAVE_II_END")) return ElliottSignalStage.WAVE_II_END;
        if (pattern.contains("WAVE_III_END")) return ElliottSignalStage.WAVE_III_END;
        if (pattern.contains("WAVE_IV_END")) return ElliottSignalStage.WAVE_IV_END;
        if (pattern.contains("WAVE_V_END") || pattern.contains("TRUNCATED_WAVE_V_END")) {
            return ElliottSignalStage.WAVE_V_END;
        }
        if (pattern.contains("CORRECTION_END")) return ElliottSignalStage.CORRECTION_END;
        return null;
    }

    private SignalResultsView toSignalResults(AlertEvent event,
                                              AlertRule rule,
                                              SignalChartView chart) {
        MeasurementAnchor anchor = measurementAnchor(event, rule.getInterval());
        if (!anchor.available()) {
            return SignalResultsView.unavailable(anchor.unavailableReason(), 0);
        }
        if (!chart.available()) {
            return SignalResultsView.unavailable(
                    "Results cannot be calculated because the completed measurement candle is not available in the local cache.",
                    0
            );
        }

        List<SignalChartCandleView> candles = chart.candles();
        int measurementIndex = -1;
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).timestamp() == anchor.timestamp()) {
                measurementIndex = anchor.atOpen() ? index - 1 : index;
                break;
            }
        }
        if (measurementIndex < 0) {
            return SignalResultsView.unavailable(
                    "Results cannot be calculated because the measurement-start candle is missing from the local cache.",
                    0
            );
        }

        int availableForwardCandles = candles.size() - measurementIndex - 1;
        if (availableForwardCandles < MINIMUM_RESULT_CANDLES) {
            String candleWord = availableForwardCandles == 1 ? "candle is" : "candles are";
            return SignalResultsView.unavailable(
                    "Results are not available yet. At least " + MINIMUM_RESULT_CANDLES
                            + " completed candles after the measurement start are required to provide a meaningful outcome window. "
                            + availableForwardCandles + " completed cached " + candleWord + " currently available.",
                    availableForwardCandles
            );
        }

        List<SignalResultPointView> points = new ArrayList<>(availableForwardCandles + 1);
        // The start point sits on the candle before the first result, so chart times stay strictly ascending.
        long startTimestamp = candles.get(measurementIndex).timestamp();
        points.add(new SignalResultPointView(
                0,
                startTimestamp,
                signalPeriodLabel(rule.getInterval(), startTimestamp),
                anchor.close(),
                0.0,
                0.0
        ));
        for (int offset = 1; offset <= availableForwardCandles; offset++) {
            SignalChartCandleView candle = candles.get(measurementIndex + offset);
            double rawPriceDifference = candle.close() - anchor.close();
            double directionalPriceDifference = event.getTradeSignal() == TradeSignal.SELL
                    ? -rawPriceDifference
                    : rawPriceDifference;
            points.add(new SignalResultPointView(
                    offset,
                    candle.timestamp(),
                    signalPeriodLabel(rule.getInterval(), candle.timestamp()),
                    candle.close(),
                    directionalPriceDifference / anchor.close() * 100.0,
                    directionalPriceDifference
            ));
        }

        boolean sellSignal = event.getTradeSignal() == TradeSignal.SELL;
        return new SignalResultsView(
                true,
                null,
                MINIMUM_RESULT_CANDLES,
                availableForwardCandles,
                anchor.close(),
                anchor.timestamp(),
                event.getTradeSignal(),
                sellSignal ? "Decline avoided / rise missed" : "Gain / loss",
                sellSignal ? "Best re-entry close" : "Best sell close",
                List.copyOf(points),
                anchor.measurementStartLabel()
        );
    }

    private ObservedPriceOutcomeView toObservedPriceOutcome(AlertEvent event,
                                                            AlertRule rule,
                                                            SignalChartView chart) {
        if (normalizeFamily(rule.getPatternFamily()) != AlertPatternFamily.CANDLESTICK) {
            return ObservedPriceOutcomeView.unavailable(
                    "The close-based risk/reward trade model applies to named candlestick patterns."
            );
        }
        boolean projection = Boolean.FALSE.equals(event.getTradeActionable());
        if (projection && (!event.hasCandlestickRiskRewardPlan() || event.getTradeEntryPrice() == null
                || event.getStopLossPrice() == null || event.getProfitTargetPrice() == null)) {
            return ObservedPriceOutcomeView.unavailable(event.getTradeQualification());
        }
        ObservedPriceOutcomeView outcome = observedTradeOutcome(event, rule, chart);
        // A projection is followed with the trade rules; its result is what the signal would have returned.
        return projection && outcome.tracked() ? outcome.asProjection() : outcome;
    }

    private ObservedPriceOutcomeView observedTradeOutcome(AlertEvent event,
                                                          AlertRule rule,
                                                          SignalChartView chart) {
        if (!event.hasCandlestickRiskRewardPlan()
                || event.getTradeEntryPrice() == null
                || event.getStopLossPrice() == null
                || event.getProfitTargetPrice() == null) {
            return ObservedPriceOutcomeView.unavailable(
                    "This older signal predates the stored candlestick risk/reward plan, so its trade outcome cannot be reconstructed safely."
            );
        }
        if (!chart.available() || event.getClosePrice() == null
                || !Double.isFinite(event.getClosePrice()) || event.getClosePrice() <= 0.0) {
            return ObservedPriceOutcomeView.unavailable(
                    "Completed candle history is not available for this trade calculation."
            );
        }

        List<SignalChartCandleView> candles = chart.candles();
        int signalIndex = -1;
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).timestamp() == event.getSignalCandleTimestamp()) {
                signalIndex = index;
                break;
            }
        }
        if (signalIndex < 0) {
            return ObservedPriceOutcomeView.unavailable("The signal candle is missing from the cached chart.");
        }

        int patternStartIndex = Math.max(0, signalIndex - chart.patternCandleCount() + 1);
        List<SignalChartCandleView> patternCandles = candles.subList(patternStartIndex, signalIndex + 1);
        double patternHigh = patternCandles.stream().mapToDouble(SignalChartCandleView::high).max()
                .orElse(event.getClosePrice());
        double patternLow = patternCandles.stream().mapToDouble(SignalChartCandleView::low).min()
                .orElse(event.getClosePrice());
        MeasurementAnchor anchor = measurementAnchor(event, rule.getInterval());
        if (!anchor.available()) {
            return new ObservedPriceOutcomeView(
                    true, false, anchor.unavailableReason(),
                    event.getLifecycleStatus() == SignalLifecycleStatus.POTENTIAL
                            ? "Potential candidate" : lifecycleLabel(event.getLifecycleStatus()),
                    "pending", anchor.unavailableReason(), "Time stop",
                    patternHigh, patternLow, null, null, null, null, null, null,
                    "Trade not open");
        }
        int measurementIndex = -1;
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).timestamp() == anchor.timestamp()) {
                measurementIndex = anchor.atOpen() ? index - 1 : index;
                break;
            }
        }
        if (measurementIndex < 0) {
            return ObservedPriceOutcomeView.unavailable(
                    "The measurement-start candle is missing from the cached chart.");
        }
        int maximumEvaluationIndex = Math.min(
                candles.size() - 1,
                measurementIndex + (event.getTradeHorizonCandles() == null ? CandlestickSignalLifecyclePolicy.TIME_STOP_CANDLES : event.getTradeHorizonCandles()));
        int resolutionIndex = event.getResolutionCandleTimestamp() == null
                ? -1
                : indexOfChartTimestamp(candles, event.getResolutionCandleTimestamp());
        int evaluationIndex = resolutionIndex > measurementIndex
                ? Math.min(resolutionIndex, maximumEvaluationIndex)
                : maximumEvaluationIndex;
        if (evaluationIndex <= measurementIndex) {
            return new ObservedPriceOutcomeView(
                    true, false, null, lifecycleLabel(event.getLifecycleStatus()), "pending",
                    "The trade is open and no completed outcome candle is available yet.",
                    "Time stop", patternHigh, patternLow,
                    null, null, null, null, 0.0, 0.0, "Trade return pending");
        }

        SignalChartCandleView evaluationCandle = candles.get(evaluationIndex);
        List<SignalChartCandleView> futureCandles = candles.subList(
                measurementIndex + 1, evaluationIndex + 1);
        double entryClose = anchor.close();
        double exitPrice = event.getTradeResolutionPrice() == null ? evaluationCandle.close() : event.getTradeResolutionPrice();
        double rawReturn = percentMove(entryClose, exitPrice);
        double directionalReturn = event.getTradeSignal() == TradeSignal.SELL ? -rawReturn : rawReturn;
        double highestClose = futureCandles.stream().mapToDouble(SignalChartCandleView::close).max()
                .orElse(evaluationCandle.close());
        double lowestClose = futureCandles.stream().mapToDouble(SignalChartCandleView::close).min()
                .orElse(evaluationCandle.close());
        double observedBestMove = event.getTradeSignal() == TradeSignal.SELL
                ? -percentMove(entryClose, lowestClose)
                : percentMove(entryClose, highestClose);
        double targetMove = event.getTradeSignal() == TradeSignal.SELL
                ? -percentMove(entryClose, event.getProfitTargetPrice())
                : percentMove(entryClose, event.getProfitTargetPrice());
        double bestMove = event.getLifecycleStatus() == SignalLifecycleStatus.CONFIRMED
                ? targetMove
                : Math.max(0.0, observedBestMove);
        double worstMove = event.getTradeSignal() == TradeSignal.SELL
                ? -percentMove(entryClose, highestClose)
                : percentMove(entryClose, lowestClose);
        boolean terminal = event.getLifecycleStatus() == SignalLifecycleStatus.CONFIRMED
                || event.getLifecycleStatus() == SignalLifecycleStatus.INVALIDATED
                || event.getLifecycleStatus() == SignalLifecycleStatus.EXPIRED;
        String statusLabel = lifecycleLabel(event.getLifecycleStatus());
        String statusClass = event.getLifecycleStatus().name().toLowerCase(Locale.ROOT);
        String summary = tradeOutcomeSummary(event, bestMove, directionalReturn, evaluationIndex - measurementIndex);
        String impactLabel = terminal ? "Entry-to-exit return" : "Directional return so far";
        return new ObservedPriceOutcomeView(
                true,
                terminal,
                null,
                statusLabel,
                statusClass,
                summary,
                "Time stop",
                patternHigh,
                patternLow,
                evaluationCandle.timestamp(),
                signalPeriodLabel(rule.getInterval(), evaluationCandle.timestamp()),
                exitPrice,
                directionalReturn,
                bestMove,
                worstMove,
                impactLabel
        );
    }

    private int indexOfChartTimestamp(List<SignalChartCandleView> candles, long timestamp) {
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).timestamp() == timestamp) return index;
        }
        return -1;
    }

    private String tradeOutcomeSummary(AlertEvent event,
                                       double favorableMove,
                                       double directionalReturn,
                                       int observedCandles) {
        return switch (event.getLifecycleStatus()) {
            case CONFIRMED -> String.format(
                    Locale.ROOT,
                    "The profit target closed successfully. The displayed favorable move is fixed at the %.2f%% entry-to-target return.",
                    favorableMove);
            case INVALIDATED -> String.format(
                    Locale.ROOT,
                    "The configured stop loss closed the trade. Before that exit, the best completed-close move was %+.2f%%; entry-to-exit return was %+.2f%%.",
                    favorableMove, directionalReturn);
            case EXPIRED -> String.format(
                    Locale.ROOT,
                    "The saved horizon closed the trade at the time stop. The best completed-close move during the trade was %+.2f%%; entry-to-exit return was %+.2f%%.",
                    favorableMove, directionalReturn);
            case DETECTED -> String.format(
                    Locale.ROOT,
                    "The trade is open. Across %d completed outcome candle%s, the best favorable close is %+.2f%% from entry.",
                    observedCandles, observedCandles == 1 ? "" : "s", favorableMove);
            case POTENTIAL -> "The mandatory next-candle detection gate has not opened a trade yet.";
            case REJECTED -> "The mandatory detection gate failed, so no trade was opened.";
        };
    }

    /** The rule's completed candles with valid prices, oldest first, as the signal chart draws them. */
    private List<Candle> chartCandles(AlertRule rule) {
        String symbol = rule.getStockAsset().getTickerSymbol();
        String interval = toApiInterval(rule.getInterval());
        long firstIncompleteTimestamp = candleCompletionService.firstIncompleteCandleTimestamp(rule.getInterval());
        TreeMap<Long, Candle> orderedCandles = new TreeMap<>();
        candleRepository.findBySymbolAndTimeIntervalOrderByTimestampAsc(symbol, interval)
                .stream()
                .filter(SignalDescriptions::validChartCandle)
                .filter(candle -> candle.getTimestamp() < firstIncompleteTimestamp)
                .forEach(candle -> orderedCandles.put(candle.getTimestamp(), candle));
        return List.copyOf(orderedCandles.values());
    }

    private SignalChartView toSignalChartView(AlertEvent event, AlertRule rule) {
        Long signalTimestamp = event.getSignalCandleTimestamp();
        if (signalTimestamp == null) {
            return SignalChartView.unavailable("The signal candle timestamp was not recorded.");
        }

        List<Candle> candles = chartCandles(rule);
        Candle signalCandle = candles.stream()
                .filter(candle -> candle.getTimestamp().equals(signalTimestamp)).findFirst().orElse(null);
        if (!validChartCandle(signalCandle)) {
            return SignalChartView.unavailable(
                    "The original OHLC candle is not present in the local cache, so the chart cannot be reconstructed safely."
            );
        }

        int signalIndex = -1;
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).getTimestamp().equals(signalTimestamp)) {
                signalIndex = index;
                break;
            }
        }
        if (signalIndex < 0) {
            return SignalChartView.unavailable("The cached signal candle could not be located.");
        }

        HarmonicChartView harmonic = toSignalHarmonicView(event, rule);
        int patternCandleCount = patternCandleCount(event.getPattern());
        int patternStartIndex = harmonic == null
                ? Math.max(0, signalIndex - patternCandleCount + 1)
                : candleIndex(candles, harmonic.points().getFirst().timestamp());
        if (patternStartIndex < 0) patternStartIndex = Math.max(0, signalIndex - 4);
        int trendContextCandles = signalTrendContextCandles(event, rule);
        int trendContextStartIndex = Math.max(0, patternStartIndex - trendContextCandles);
        int trendStartIndex = trendContextStartIndex;
        if (normalizeFamily(rule.getPatternFamily()) == AlertPatternFamily.CANDLESTICK) {
            AnalysisPreferencesService.IntervalProfile storedProfile = preferencesService == null
                    ? AnalysisPreferencesService.factoryProfile(rule.getInterval())
                    : preferencesService.profileFromSnapshot(
                            event.getAnalysisProfileSnapshot(), rule.getInterval());
            CandlePatternDetectionService.TrendDetectionRules rules = preferencesService == null
                    ? CandlePatternDetectionService.TrendDetectionRules.adaptiveFactory(rule.getInterval())
                    : preferencesService.trendDetectionRulesFromSnapshot(
                            event.getAnalysisProfileSnapshot(), rule.getInterval());
            TechnicalIndicatorProfile technicalProfile = preferencesService == null
                    ? TechnicalIndicatorProfile.forInterval(rule.getInterval())
                    : preferencesService.technicalProfile(storedProfile);
            List<EnrichedCandle> enriched = enrichmentService.enrich(
                    candles.subList(0, signalIndex + 1), signalIndex + 1, technicalProfile);
            CandlePatternDetectionService.PriorTrendAssessment assessment =
                    detectionService.assessPriorTrendForLatestPattern(
                            enriched, patternCandleCount, rules, event.getTradeSignal());
            int detectedStart = assessment.trendStartIndex();
            trendStartIndex = detectedStart >= trendContextStartIndex && detectedStart < patternStartIndex
                    ? detectedStart
                    : CandlestickTrendLegLocator.locateStartIndex(
                    candles, trendContextStartIndex, patternStartIndex, event.getTradeSignal());
        }
        long patternStartTimestamp = candles.get(patternStartIndex).getTimestamp();
        Long trendStartTimestamp = harmonic == null && patternStartIndex > 0
                ? candles.get(trendStartIndex).getTimestamp()
                : null;
        String trendLabel = normalizeFamily(rule.getPatternFamily()) == AlertPatternFamily.ELLIOTT_WAVE
                ? "Wave structure context"
                : harmonic != null ? "Harmonic pivot structure"
                : event.getTradeSignal() == TradeSignal.SELL ? "Required uptrend" : "Required downtrend";
        String summary = normalizeFamily(rule.getPatternFamily()) == AlertPatternFamily.ELLIOTT_WAVE
                ? "The marker locates the recorded Elliott detection inside the complete cached interval history."
                : harmonic != null
                ? "The saved harmonic geometry is drawn from its first pivot through D, with the separate confirmation candle marking when the signal became knowable."
                : "The highlighted region and amber guide trace the identified trend leg inside the detector's broader completed context; labeled arrows identify every candle that formed the pattern.";

        ElliottWaveChartView elliottWave = toSignalElliottWaveView(event, rule, candles, signalIndex);
        if (normalizeFamily(rule.getPatternFamily()) == AlertPatternFamily.ELLIOTT_WAVE) {
            summary = elliottWave == null
                    ? "The cached history no longer reconstructs the Elliott pivots recorded for this signal."
                    : "The recorded Elliott structure is drawn pivot to pivot using the same motive and corrective overlay as the stock chart.";
        }

        List<SignalChartCandleView> chartCandles = candles.stream()
                .map(candle -> new SignalChartCandleView(
                        candle.getTimestamp(),
                        candle.getOpenPrice(),
                        candle.getHighPrice(),
                        candle.getLowPrice(),
                        candle.getClosePrice()
                ))
                .toList();
        return new SignalChartView(
                true,
                null,
                chartCandles,
                trendStartTimestamp,
                patternStartTimestamp,
                signalTimestamp,
                Math.min(patternCandleCount, signalIndex + 1),
                trendLabel,
                summary,
                elliottWave,
                harmonic
        );
    }

    private HarmonicChartView toSignalHarmonicView(AlertEvent event, AlertRule rule) {
        if (normalizeFamily(rule.getPatternFamily()) != AlertPatternFamily.HARMONIC_FORMATION
                || event.getHarmonicPointsSnapshot() == null) return null;
        List<HarmonicChartPointView> points = event.getHarmonicPointsSnapshot().lines()
                .map(line -> line.split("\\|", -1))
                .filter(fields -> fields.length == 4)
                .map(fields -> {
                    try {
                        return new HarmonicChartPointView(
                                fields[0], Long.parseLong(fields[1]),
                                Double.parseDouble(fields[2]), fields[3]);
                    } catch (NumberFormatException exception) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .toList();
        if (points.size() != 4 && points.size() != 5) return null;
        Map<String, Double> measurements = new LinkedHashMap<>();
        if (event.getHarmonicMeasurementsSnapshot() != null) {
            event.getHarmonicMeasurementsSnapshot().lines().forEach(line -> {
                String[] fields = line.split("\\|", -1);
                if (fields.length != 2) return;
                try {
                    measurements.put(fields[0], Double.parseDouble(fields[1]));
                } catch (NumberFormatException ignored) {
                    // Preserve the geometry when one optional measurement is malformed.
                }
            });
        }
        return new HarmonicChartView(
                event.getTradeSignal() == TradeSignal.BUY ? "BULLISH" : "BEARISH",
                points,
                Map.copyOf(measurements),
                event.getHarmonicEndpointTimestamp(),
                event.getHarmonicEndpointPrice(),
                event.getSignalCandleTimestamp());
    }

    private int candleIndex(List<Candle> candles, long timestamp) {
        for (int index = 0; index < candles.size(); index++) {
            if (candles.get(index).getTimestamp() == timestamp) return index;
        }
        return -1;
    }

    private int signalTrendContextCandles(AlertEvent event, AlertRule rule) {
        if (normalizeFamily(rule.getPatternFamily()) != AlertPatternFamily.CANDLESTICK) {
            return 5;
        }
        CandlePatternDetectionService.TrendDetectionRules rules = preferencesService == null
                ? CandlePatternDetectionService.TrendDetectionRules.adaptiveFactory(rule.getInterval())
                : preferencesService.trendDetectionRulesFromSnapshot(
                event.getAnalysisProfileSnapshot(), rule.getInterval());
        if (!rules.adaptiveFactory()) {
            return rules.lookbackCandles();
        }
        return 30;
    }

    private ElliottWaveChartView toSignalElliottWaveView(AlertEvent event,
                                                         AlertRule rule,
                                                         List<Candle> candles,
                                                         int signalIndex) {
        if (normalizeFamily(rule.getPatternFamily()) != AlertPatternFamily.ELLIOTT_WAVE
                || event.getPattern() == null || signalIndex < 0) {
            return null;
        }
        ElliottWaveChartView storedDevelopingWave = toStoredDevelopingElliottWaveView(event, rule);
        if (storedDevelopingWave != null) {
            return storedDevelopingWave;
        }
        ElliottWaveDetectionService.ElliottWaveStructure structure =
                legacyElliottStructure(event, rule, rule.getUser(), candles, signalIndex).orElse(null);
        if (structure == null) {
            return null;
        }
        return new ElliottWaveChartView(
                structure.direction(),
                structure.correctionComplete(),
                structure.points().stream()
                        .map(point -> new ElliottWaveChartPointView(
                                rule.getInterval() == TimeInterval.WEEKLY
                                        ? point.label().toLowerCase(Locale.ROOT)
                                        : point.label(),
                                point.timestamp(),
                                point.price(),
                                point.pivotType()
                        ))
                        .toList(),
                structure.confirmationTimestamp(),
                structure.waveTwoRetracement(),
                structure.waveFourRetracement(),
                structure.impulseVariant(),
                structure.correctionVariant()
        );
    }

    /**
     * The recorded Elliott signal's structure, found again in the history up to its candle. Remembered for the
     * request by signal (see {@link #getSignalDetail}): candles stored a moment later cannot change a past signal.
     */
    private java.util.Optional<ElliottWaveDetectionService.ElliottWaveStructure> legacyElliottStructure(
            AlertEvent event, AlertRule rule, User owner, List<Candle> candles, int signalIndex) {
        java.util.function.Supplier<java.util.Optional<ElliottWaveDetectionService.ElliottWaveStructure>> scan = () -> {
            List<Candle> detectionHistory = List.copyOf(candles.subList(0, signalIndex + 1));
            List<EnrichedCandle> enriched = enrichmentService.enrichForElliott(
                    detectionHistory,
                    detectionHistory.size(),
                    rule.getInterval()
            );
            ElliottWaveDetectionService detector = elliottDetectors.apply(owner, rule.getInterval());
            return detector
                    .findHistoricalWaveStructures(enriched)
                    .stream()
                    .filter(candidate -> matchesRecordedElliottPattern(event.getPattern(), candidate))
                    .filter(candidate -> candidate.confirmationTimestamp() != null
                            && candidate.confirmationTimestamp() <= event.getSignalCandleTimestamp())
                    .max(Comparator.comparingLong(
                                    (ElliottWaveDetectionService.ElliottWaveStructure candidate) ->
                                            candidate.confirmationTimestamp())
                            .thenComparingInt(ElliottWaveDetectionService.ElliottWaveStructure::qualityScore)
                            .thenComparingLong(candidate -> elliottStructureSpan(candidate.points())));
        };
        return event.getId() == null ? scan.get()
                : AnalysisComputationScope.memo(List.of("signal-elliott-structure", event.getId()), scan);
    }

    private ElliottWaveChartView toStoredDevelopingElliottWaveView(
            AlertEvent event,
            AlertRule rule) {
        if (event.getElliottStructureSnapshot() == null
                || event.getElliottStructureSnapshot().isBlank()
                || event.getSignalCandleTimestamp() == null) {
            return null;
        }
        List<ElliottWaveChartPointView> points = event.getElliottStructureSnapshot().lines()
                .map(line -> line.split("\\|", -1))
                .filter(fields -> fields.length == 4)
                .map(fields -> {
                    try {
                        String label = rule.getInterval() == TimeInterval.WEEKLY
                                ? fields[0].toLowerCase(Locale.ROOT)
                                : fields[0];
                        return new ElliottWaveChartPointView(
                                label,
                                Long.parseLong(fields[1]),
                                Double.parseDouble(fields[2]),
                                fields[3]
                        );
                    } catch (NumberFormatException exception) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .toList();
        if (points.size() < 3) {
            return null;
        }

        String patternName = event.getPattern().name();
        boolean correctionComplete = event.getElliottSignalStage() == ElliottSignalStage.CORRECTION_END;
        ElliottWaveDetectionService.ImpulseVariant impulseVariant = patternName.contains("TRUNCATED")
                ? ElliottWaveDetectionService.ImpulseVariant.TRUNCATED_FIFTH
                : ElliottWaveDetectionService.ImpulseVariant.STANDARD;
        ElliottWaveDetectionService.CorrectionVariant correctionVariant = patternName.contains("EXPANDED_FLAT")
                ? ElliottWaveDetectionService.CorrectionVariant.EXPANDED_FLAT
                : patternName.contains("RUNNING_FLAT")
                ? ElliottWaveDetectionService.CorrectionVariant.RUNNING_FLAT
                : correctionComplete
                ? ElliottWaveDetectionService.CorrectionVariant.STANDARD
                : ElliottWaveDetectionService.CorrectionVariant.NONE;

        return new ElliottWaveChartView(
                patternName.contains("BEARISH") ? "BEARISH" : "BULLISH",
                correctionComplete,
                points,
                event.getSignalCandleTimestamp(),
                elliottRetracement(points, 0, 1, 2),
                elliottRetracement(points, 2, 3, 4),
                impulseVariant,
                correctionVariant
        );
    }

    private double elliottRetracement(
            List<ElliottWaveChartPointView> points,
            int originIndex,
            int impulseIndex,
            int retracementIndex) {
        if (points.size() <= retracementIndex) return Double.NaN;
        double impulseLength = Math.abs(
                points.get(impulseIndex).price() - points.get(originIndex).price());
        return impulseLength <= .000001 ? Double.NaN : Math.abs(
                points.get(retracementIndex).price() - points.get(impulseIndex).price()) / impulseLength;
    }

    private boolean matchesRecordedElliottPattern(
            CandlePattern pattern,
            ElliottWaveDetectionService.ElliottWaveStructure structure) {
        String patternName = pattern.name();
        String expectedDirection = patternName.contains("BEARISH") ? "BEARISH" : "BULLISH";
        boolean expectedCorrection = patternName.endsWith("CORRECTION");
        if (!expectedDirection.equals(structure.direction())
                || expectedCorrection != structure.correctionComplete()) {
            return false;
        }
        if (patternName.contains("TRUNCATED")) {
            return structure.impulseVariant() == ElliottWaveDetectionService.ImpulseVariant.TRUNCATED_FIFTH;
        }
        if (patternName.contains("EXPANDED_FLAT")) {
            return structure.correctionVariant() == ElliottWaveDetectionService.CorrectionVariant.EXPANDED_FLAT;
        }
        if (patternName.contains("RUNNING_FLAT")) {
            return structure.correctionVariant() == ElliottWaveDetectionService.CorrectionVariant.RUNNING_FLAT;
        }
        if (expectedCorrection) {
            return structure.correctionVariant() == ElliottWaveDetectionService.CorrectionVariant.STANDARD;
        }
        return structure.impulseVariant() == ElliottWaveDetectionService.ImpulseVariant.STANDARD;
    }

    private long elliottStructureSpan(List<ElliottWaveDetectionService.ElliottWavePoint> points) {
        return points.isEmpty() ? 0L : points.getLast().timestamp() - points.getFirst().timestamp();
    }

    private int patternCandleCount(CandlePattern pattern) {
        if (pattern == null) {
            return 1;
        }
        return switch (pattern) {
            case MORNING_STAR, EVENING_STAR, THREE_WHITE_SOLDIERS, THREE_BLACK_CROWS -> 3;
            case BULLISH_ENGULFING, BEARISH_ENGULFING, PIERCING_LINE, DARK_CLOUD_COVER,
                    BULLISH_HARAMI, BEARISH_HARAMI, BULLISH_HARAMI_CROSS, BEARISH_HARAMI_CROSS -> 2;
            default -> 1;
        };
    }

    /** {@code atOpen}: the entry is the open of the anchor candle, so that candle's close is the first result. */
    private record MeasurementAnchor(boolean available,
                                     Long timestamp,
                                     Double close,
                                     String measurementStartLabel,
                                     String unavailableReason,
                                     boolean atOpen) {
        private MeasurementAnchor(boolean available, Long timestamp, Double close,
                                  String measurementStartLabel, String unavailableReason) {
            this(available, timestamp, close, measurementStartLabel, unavailableReason, false);
        }

        private static MeasurementAnchor unavailable(String reason) {
            return new MeasurementAnchor(false, null, null, null, reason);
        }
    }
}
