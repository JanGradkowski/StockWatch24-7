package org.example.stockwatch247.service;

import jakarta.transaction.Transactional;
import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.ElliottTradePlanStatus;
import org.example.stockwatch247.model.enums.HarmonicStopStatus;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.repository.AlertEventRepository;
import org.example.stockwatch247.repository.AlertRuleRepository;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.service.AlertViews.*;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import static org.example.stockwatch247.service.SignalDescriptions.*;

/**
 * The signal archive: its pages, sorting, summaries and each signal's result so far.
 */
final class SignalArchiveReader {
    private final AlertRuleRepository alertRuleRepository;
    private final AlertEventRepository alertEventRepository;
    private final CandleRepository candleRepository;
    private final CandleCompletionService candleCompletionService;
    private SignalArchiveQuery archiveQuery;
    private SamePointSignals samePointSignals;
    private ElliottTradePlanService elliottTradePlanService;

    SignalArchiveReader(AlertRuleRepository alertRuleRepository, AlertEventRepository alertEventRepository,
                        CandleRepository candleRepository, CandleCompletionService candleCompletionService) {
        this.alertRuleRepository = alertRuleRepository;
        this.alertEventRepository = alertEventRepository;
        this.candleRepository = candleRepository;
        this.candleCompletionService = candleCompletionService;
    }

    void setArchiveQuery(SignalArchiveQuery archiveQuery) { this.archiveQuery = archiveQuery; }

    void setSamePointSignals(SamePointSignals samePointSignals) { this.samePointSignals = samePointSignals; }

    void setElliottTradePlans(ElliottTradePlanService elliottTradePlanService) { this.elliottTradePlanService = elliottTradePlanService; }

    private List<SignalArchiveEntry> archiveEntries(List<AlertEvent> events) {
        if (events.isEmpty()) return List.of();
        if (archiveQuery == null || elliottTradePlanService == null)
            return events.stream().map(this::toSignalArchiveEntry).toList();
        var histories = elliottTradePlanService.histories(events.stream().map(AlertEvent::getId).toList(), events.getFirst().getAlertRule().getUser());
        try (var scope = AnalysisComputationScope.open()) {
            return events.stream().map(event -> {
                var stages = elliottStageArchiveOutcomes(event, histories.getOrDefault(event.getId(), List.of()));
                var outcome = stages.isEmpty() ? (normalizeFamily(event.getAlertRule().getPatternFamily()) == AlertPatternFamily.ELLIOTT_WAVE
                        ? legacyElliottArchiveOutcome(event) : signalArchiveOutcome(event)) : stages.getLast();
                return new SignalArchiveEntry(toLatestSignalView(event), outcome, stages);
            }).toList();
        }
    }

    private static final int SIGNAL_ARCHIVE_PAGE_SIZE = 50;

    SignalArchivePage getSignalArchive(User user,
                                               String requestedSort,
                                               String requestedDirection,
                                               int requestedPage) {
        return getSignalArchive(user, null, requestedSort, requestedDirection, requestedPage);
    }

    SignalArchivePage getSignalArchive(User user, String sort, String direction, int page,
                                               SignalArchiveFilter filter) {
        return filteredArchive(user, null, sort, direction, page, filter);
    }

    CompanySignalArchive getCompanySignalArchive(User user, Long alertRuleId, String sort,
                                                         String direction, int page, SignalArchiveFilter filter) {
        AlertRule selected = alertRuleRepository.findByIdAndUserAndIsActiveTrue(alertRuleId, user)
                .orElseThrow(() -> new IllegalArgumentException("Active alert rule not found."));
        StockAsset asset = selected.getStockAsset();
        return new CompanySignalArchive(selected.getId(), asset.getTickerSymbol(), asset.getCompanyName(),
                filteredArchive(user, asset, sort, direction, page, filter));
    }

    /** The figures above the account archive: the whole archive for this filter, on every state tab. */
    SignalArchiveQuery.Summary getSignalArchiveSummary(User user, SignalArchiveFilter filter) {
        if (archiveQuery == null) return new SignalArchiveQuery.Summary(0, 0, 0, List.of(), List.of());
        return archiveQuery.summary(user.getId(), null, filter);
    }

    /** The figures above one stock's archive (the stock of an alert rule the user follows). */
    SignalArchiveQuery.Summary getCompanySignalArchiveSummary(User user, Long alertRuleId, SignalArchiveFilter filter) {
        if (archiveQuery == null) return new SignalArchiveQuery.Summary(0, 0, 0, List.of(), List.of());
        AlertRule selected = alertRuleRepository.findByIdAndUserAndIsActiveTrue(alertRuleId, user)
                .orElseThrow(() -> new IllegalArgumentException("Active alert rule not found."));
        return archiveQuery.summary(user.getId(), selected.getStockAsset().getId(), filter);
    }

    private SignalArchivePage filteredArchive(User user, StockAsset asset, String sort, String direction,
                                               int page, SignalArchiveFilter filter) {
        // The archive query also lists chart and custom alert triggers, and shows signals that end at the same point
        // as one row; the repository pages remain for setups without it.
        if (archiveQuery == null) return getSignalArchive(user, asset, sort, direction, page);
        String sortKey = normalizeArchiveSort(sort);
        String directionKey = "asc".equalsIgnoreCase(direction) ? "asc" : "desc";
        var result = archiveQuery.page(user.getId(), asset == null ? null : asset.getId(), sortKey,
                "asc".equals(directionKey), page, SIGNAL_ARCHIVE_PAGE_SIZE, filter);
        return queryArchivePage(user, result, sortKey, directionKey);
    }

    /** Adds to each technical row the other signals that end at its point. */
    private List<SignalArchiveEntry> withSamePoint(User user, List<SignalArchiveEntry> entries) {
        if (samePointSignals == null || entries.isEmpty()) return entries;
        var others = samePointSignals.others(entries.stream().map(entry -> entry.signal().id()).toList());
        if (others.isEmpty()) return entries;
        var views = samePointViews(user, others.values().stream().flatMap(List::stream).toList());
        return entries.stream().map(entry -> {
            List<Long> ids = others.getOrDefault(entry.signal().id(), List.of());
            return ids.isEmpty() ? entry : entry.withSamePoint(ids.stream().map(views::get).filter(java.util.Objects::nonNull).toList());
        }).toList();
    }

    private java.util.Map<Long, LatestSignalView> samePointViews(User user, List<Long> ids) {
        if (ids.isEmpty()) return java.util.Map.of();
        return alertEventRepository.findOwnedArchiveIds(ids, user).stream()
                .collect(Collectors.toMap(AlertEvent::getId, SignalDescriptions::toLatestSignalView, (first, second) -> first));
    }

    /** The other signals that end at this signal's point, highest score first, for its page. */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    List<LatestSignalView> getSamePointSignals(User user, Long alertEventId) {
        if (samePointSignals == null || alertEventRepository.findOwnedByIdAndUser(alertEventId, user).isEmpty()) return List.of();
        List<Long> ids = samePointSignals.others(List.of(alertEventId)).getOrDefault(alertEventId, List.of());
        var views = samePointViews(user, ids);
        return ids.stream().map(views::get).filter(java.util.Objects::nonNull).toList();
    }

    private SignalArchivePage queryArchivePage(User user, SignalArchiveQuery.Result result, String sort, String direction) {
        var byId = result.ids().isEmpty() ? java.util.Map.<Long, AlertEvent>of()
                : alertEventRepository.findOwnedArchiveIds(result.ids(), user).stream()
                    .collect(Collectors.toMap(AlertEvent::getId, event -> event));
        var entries = withSamePoint(user, archiveEntries(result.ids().stream().map(byId::get).filter(java.util.Objects::nonNull).toList()));
        if (!result.rows().isEmpty()) {
            var technical = entries.stream().collect(Collectors.toMap(entry -> entry.signal().id(), entry -> entry));
            entries = result.rows().stream().map(row -> switch (row.kind()) {
                case "TECHNICAL" -> technical.get(row.id());
                case "CONGRESS", "INSIDER" -> new SignalArchiveEntry(null, null, List.of(), row.activity(), null);
                default -> new SignalArchiveEntry(null, null, List.of(), null, row.trigger());
            }).filter(java.util.Objects::nonNull).toList();
        }
        return new SignalArchivePage(entries, result.page(), result.pages(), result.count(), sort, direction,
                result.page() > 0, result.page() + 1 < result.pages());
    }

    CompanySignalArchive getCompanySignalArchive(User user,
                                                         Long alertRuleId,
                                                         String requestedSort,
                                                         String requestedDirection,
                                                         int requestedPage) {
        return getCompanySignalArchive(user, alertRuleId, requestedSort, requestedDirection,
                requestedPage, new SignalArchiveFilter("all", ""));
    }

    private SignalArchivePage getSignalArchive(User user,
                                                StockAsset stockAsset,
                                                String requestedSort,
                                                String requestedDirection,
                                                int requestedPage) {
        String sortKey = normalizeArchiveSort(requestedSort);
        String directionKey = "asc".equalsIgnoreCase(requestedDirection) ? "asc" : "desc";
        Sort.Direction direction = "asc".equals(directionKey) ? Sort.Direction.ASC : Sort.Direction.DESC;
        if (isOutcomeSort(sortKey)) {
            return getOutcomeSortedSignalArchive(
                    user, stockAsset, sortKey, directionKey, direction, requestedPage);
        }
        Sort archiveSort = archiveSort(sortKey, direction);
        int page = Math.max(0, requestedPage);
        Page<AlertEvent> archive = signalArchivePage(user, stockAsset, page, archiveSort);
        if (archive.getTotalPages() > 0 && page >= archive.getTotalPages()) {
            page = archive.getTotalPages() - 1;
            archive = signalArchivePage(user, stockAsset, page, archiveSort);
        }
        return new SignalArchivePage(
                archiveEntries(archive.getContent()),
                archive.getNumber(),
                archive.getTotalPages(),
                archive.getTotalElements(),
                sortKey,
                directionKey,
                archive.hasPrevious(),
                archive.hasNext()
        );
    }

    private Page<AlertEvent> signalArchivePage(User user,
                                               StockAsset stockAsset,
                                               int page,
                                               Sort archiveSort) {
        PageRequest pageRequest = PageRequest.of(page, SIGNAL_ARCHIVE_PAGE_SIZE, archiveSort);
        return stockAsset == null
                ? alertEventRepository.findByAlertRule_User(user, pageRequest)
                : alertEventRepository.findByAlertRule_UserAndStockAsset(user, stockAsset, pageRequest);
    }

    private String normalizeArchiveSort(String requestedSort) {
        if (requestedSort == null) {
            return "date";
        }
        return switch (requestedSort.toLowerCase(Locale.ROOT)) {
            case "ticker", "interval", "confidence", "status", "trade-return" ->
                    requestedSort.toLowerCase(Locale.ROOT);
            case "best-return", "worst-return" -> "trade-return";
            default -> "date";
        };
    }

    private boolean isOutcomeSort(String sortKey) {
        return "trade-return".equals(sortKey);
    }

    private Sort archiveSort(String sortKey, Sort.Direction direction) {
        if ("date".equals(sortKey)) {
            return Sort.by(direction, "sentAt").and(Sort.by(direction, "id"));
        }
        Sort primary = switch (sortKey) {
            case "ticker" -> Sort.by(direction, "alertRule.stockAsset.tickerSymbol");
            case "interval" -> Sort.by(direction, "alertRule.interval");
            case "confidence" -> Sort.by(new Sort.Order(direction, "confidenceScore").nullsLast());
            case "status" -> Sort.by(direction, "lifecycleStatus");
            default -> throw new IllegalArgumentException("Unsupported signal archive sort: " + sortKey);
        };
        return primary
                .and(Sort.by(Sort.Direction.DESC, "sentAt"))
                .and(Sort.by(Sort.Direction.DESC, "id"));
    }

    private SignalArchivePage getOutcomeSortedSignalArchive(User user,
                                                             StockAsset stockAsset,
                                                             String sortKey,
                                                             String directionKey,
                                                             Sort.Direction direction,
                                                             int requestedPage) {
        if (archiveQuery != null) {
            var result = archiveQuery.page(user.getId(), stockAsset == null ? null : stockAsset.getId(), direction == Sort.Direction.ASC,
                    requestedPage, SIGNAL_ARCHIVE_PAGE_SIZE);
            return queryArchivePage(user, result, sortKey, directionKey);
        }
        List<AlertEvent> events = stockAsset == null
                ? alertEventRepository.findAllByAlertRule_User(user)
                : alertEventRepository.findAllByAlertRule_UserAndStockAsset(user, stockAsset);
        List<SignalArchiveEntry> sortedSignals = events
                .stream()
                .map(this::toSignalArchiveEntry)
                .sorted(outcomeComparator(direction))
                .toList();
        int totalPages = (sortedSignals.size() + SIGNAL_ARCHIVE_PAGE_SIZE - 1) / SIGNAL_ARCHIVE_PAGE_SIZE;
        int lastPage = Math.max(0, totalPages - 1);
        int page = Math.min(Math.max(0, requestedPage), lastPage);
        int fromIndex = Math.min(page * SIGNAL_ARCHIVE_PAGE_SIZE, sortedSignals.size());
        int toIndex = Math.min(fromIndex + SIGNAL_ARCHIVE_PAGE_SIZE, sortedSignals.size());
        return new SignalArchivePage(
                sortedSignals.subList(fromIndex, toIndex),
                page,
                totalPages,
                sortedSignals.size(),
                sortKey,
                directionKey,
                page > 0,
                page + 1 < totalPages
        );
    }

    private Comparator<SignalArchiveEntry> outcomeComparator(Sort.Direction direction) {
        Comparator<Double> numericOrder = direction == Sort.Direction.ASC
                ? Comparator.nullsLast(Comparator.naturalOrder())
                : Comparator.nullsLast(Comparator.reverseOrder());
        Comparator<SignalArchiveEntry> resultOrder = Comparator.comparing(
                entry -> entry.outcome().returnPercent(),
                numericOrder
        );
        return resultOrder
                .thenComparing(entry -> entry.signal().sentAt(), Comparator.reverseOrder())
                .thenComparing(entry -> entry.signal().id(), Comparator.reverseOrder());
    }

    private SignalArchiveEntry toSignalArchiveEntry(AlertEvent event) {
        LatestSignalView signal = toLatestSignalView(event);
        List<SignalArchiveOutcome> stageOutcomes = elliottStageArchiveOutcomes(event);
        return new SignalArchiveEntry(
                signal,
                stageOutcomes.isEmpty() ? signalArchiveOutcome(event) : stageOutcomes.getLast(),
                stageOutcomes
        );
    }

    private List<SignalArchiveOutcome> elliottStageArchiveOutcomes(AlertEvent event) {
        if (normalizeFamily(event.getAlertRule().getPatternFamily()) != AlertPatternFamily.ELLIOTT_WAVE
                || elliottTradePlanService == null || event.getId() == null) {
            return List.of();
        }
        List<ElliottTradePlanService.StagePlanView> plans = elliottTradePlanService.history(
                event.getId(), event.getAlertRule().getUser());
        return elliottStageArchiveOutcomes(event, plans);
    }

    private List<SignalArchiveOutcome> elliottStageArchiveOutcomes(AlertEvent event, List<ElliottTradePlanService.StagePlanView> plans) {
        if (plans.isEmpty()) return List.of();
        Map<ElliottSignalStage, List<ElliottTradePlanService.StagePlanView>> byStage = plans.stream()
                .sorted(Comparator.comparingLong(ElliottTradePlanService.StagePlanView::entryTimestamp)
                        .thenComparingInt(ElliottTradePlanService.StagePlanView::revision))
                .collect(Collectors.groupingBy(
                        ElliottTradePlanService.StagePlanView::stage,
                        LinkedHashMap::new,
                        Collectors.toList()));
        return byStage.values().stream()
                .map(revisions -> {
                    ElliottTradePlanService.StagePlanView notification = revisions.getFirst();
                    ElliottTradePlanService.StagePlanView latest = revisions.getLast();
                    return elliottArchiveOutcome(
                            event,
                            notification.entryTimestamp(),
                            notification.entryPrice(),
                            notification.expectedMove(),
                            notification.stage(),
                            latest);
                })
                .toList();
    }

    /*
     * Every archived signal gets an outcome. In order of preference:
     *  1. the stored trade plan's modeled result (a projection-only plan is followed with the same rules
     *     and marked "Projection"),
     *  2. 0% when the plan says no position was ever opened (not filled, or a rejected candidate),
     *  3. without a usable plan, the move from the next candle's open to the close a fixed number of
     *     candles later (SignalHorizonOutcome).
     * Only a signal whose next candle has not completed yet is pending. SignalArchiveQuery orders by the
     * same values.
     */
    private SignalArchiveOutcome signalArchiveOutcome(AlertEvent event) {
        AlertPatternFamily family = normalizeFamily(event.getAlertRule().getPatternFamily());
        SignalArchiveOutcome outcome = switch (family) {
            case HARMONIC_FORMATION -> harmonicArchiveOutcome(event);
            case ELLIOTT_WAVE -> elliottArchiveOutcome(event);
            default -> candlestickArchiveOutcome(event);
        };
        return withHorizonFallback(outcome, () -> horizonOutcome(event, family, horizonAnchor(event),
                event.getTradeSignal(), null, Boolean.FALSE.equals(event.getTradeActionable())));
    }

    private SignalArchiveOutcome candlestickArchiveOutcome(AlertEvent event) {
        SignalLifecycleStatus status = event.getLifecycleStatus() == null
                ? SignalLifecycleStatus.DETECTED
                : event.getLifecycleStatus();
        if (status == SignalLifecycleStatus.POTENTIAL) return SignalArchiveOutcome.pending(
                "Potential candidate", "Awaiting the mandatory next-candle detection gate");
        boolean projection = Boolean.FALSE.equals(event.getTradeActionable());
        if (status == SignalLifecycleStatus.REJECTED) {
            SignalArchiveOutcome noTrade = event.notFilled()
                    ? SignalArchiveOutcome.noTrade("Not filled", event.getLifecycleResolutionReason())
                    : SignalArchiveOutcome.noTrade("No trade", "Candidate rejected before a trade was opened");
            return projection ? noTrade.asProjection() : noTrade;
        }
        if (!event.hasCandlestickRiskRewardPlan()
                || event.getTradeEntryPrice() == null
                || event.getStopLossPrice() == null
                || event.getProfitTargetPrice() == null) {
            return horizonOutcome(event, AlertPatternFamily.CANDLESTICK, horizonAnchor(event),
                    event.getTradeSignal(), null, projection);
        }
        SignalArchiveOutcome outcome = candlestickPlanOutcome(event, status);
        return projection ? outcome.asProjection() : outcome;
    }

    private SignalArchiveOutcome candlestickPlanOutcome(AlertEvent event, SignalLifecycleStatus status) {
        double entry = event.getTradeEntryPrice();
        if (status == SignalLifecycleStatus.DETECTED && event.awaitingFill()) return SignalArchiveOutcome.pending(
                "Awaiting entry", "The trade enters at the next candle's open");
        return switch (status) {
            case CONFIRMED -> SignalArchiveOutcome.available(
                    "Sold at target",
                    directionalReturnPercent(event.getTradeSignal(), entry, event.getProfitTargetPrice()),
                    event.getProfitTargetPrice(),
                    "Profit target reached");
            case INVALIDATED -> SignalArchiveOutcome.available(
                    "Stop loss reached",
                    directionalReturnPercent(event.getTradeSignal(), entry, event.getTradeResolutionPrice() == null ? event.getStopLossPrice() : event.getTradeResolutionPrice()),
                    event.getTradeResolutionPrice() == null ? event.getStopLossPrice() : event.getTradeResolutionPrice(),
                    "Modeled protective-stop exit");
            case EXPIRED -> {
                Double exit = event.getResolutionClosePrice();
                yield exit == null || !Double.isFinite(exit)
                        ? SignalArchiveOutcome.unavailable(
                                "Time stop", "The stored time-stop close is unavailable")
                        : SignalArchiveOutcome.available(
                                "Time stop",
                                directionalReturnPercent(event.getTradeSignal(), entry, exit),
                                exit,
                                "Trade closed at the saved horizon close");
            }
            // An open trade is valued at the latest finished close; the planned target stays on the detail page.
            case DETECTED -> pendingOutcome(
                    event, closesCountedFrom(event), entry, event.getTradeSignal(),
                    "Open · current return", "Current return since entry at the latest completed close");
            // Answered before the plan is read (candlestickArchiveOutcome); kept for an exhaustive switch.
            case POTENTIAL -> SignalArchiveOutcome.pending(
                    "Potential candidate", "Awaiting the mandatory next-candle detection gate");
            case REJECTED -> SignalArchiveOutcome.noTrade("No trade", "Candidate rejected before a trade was opened");
        };
    }

    private SignalArchiveOutcome harmonicArchiveOutcome(AlertEvent event) {
        boolean projection = Boolean.FALSE.equals(event.getTradeActionable());
        if (!("HARMONIC_STOP_V1".equals(event.getTradePlanVersion()) || HarmonicStopPlanPolicy.qualifiedPlan(event.getTradePlanVersion()))
                || event.getTradeEntryPrice() == null
                || event.getStopLossPrice() == null
                || event.getHarmonicStopStatus() == null) {
            // No stored plan (none could be built, or the signal predates plans): measure the horizon instead.
            return horizonOutcome(event, AlertPatternFamily.HARMONIC_FORMATION, horizonAnchor(event),
                    event.getTradeSignal(), null, projection);
        }
        double entry = event.getTradeEntryPrice();
        HarmonicStopStatus status;
        try {
            status = HarmonicStopStatus.valueOf(event.getHarmonicStopStatus());
        } catch (IllegalArgumentException exception) {
            return horizonOutcome(event, AlertPatternFamily.HARMONIC_FORMATION, horizonAnchor(event),
                    event.getTradeSignal(), null, projection);
        }
        // A projection-only plan of a current version is followed with the trade rules; older ones never were.
        projection = status == HarmonicStopStatus.PROJECTION_ONLY
                || HarmonicStopPlanPolicy.qualifiedPlan(event.getTradePlanVersion()) && projection;
        if (status == HarmonicStopStatus.PROJECTION_ONLY && (!HarmonicStopPlanPolicy.qualifiedPlan(event.getTradePlanVersion())
                || event.getProfitTargetPrice() == null || event.getTradeHorizonCandles() == null)) {
            return horizonOutcome(event, AlertPatternFamily.HARMONIC_FORMATION, horizonAnchor(event),
                    event.getTradeSignal(), null, true);
        }
        SignalArchiveOutcome outcome = harmonicArchiveOutcome(event, status, entry);
        return projection ? outcome.asProjection() : outcome;
    }

    private SignalArchiveOutcome harmonicArchiveOutcome(AlertEvent event, HarmonicStopStatus status, double entry) {
        if ((status == HarmonicStopStatus.ACTIVE || status == HarmonicStopStatus.PROJECTION_ONLY)
                && event.awaitingFill()) return SignalArchiveOutcome.pending(
                "Awaiting entry", "The trade enters at the next candle's open");
        Double stopExit = event.getHarmonicStopResolutionPrice() != null ? event.getHarmonicStopResolutionPrice()
                : event.getTradeResolutionPrice() != null ? event.getTradeResolutionPrice() : event.getStopLossPrice();
        return switch (status) {
            case NOT_FILLED -> SignalArchiveOutcome.noTrade("Not filled", event.getHarmonicStopResolutionReason());
            case TARGET_REACHED -> terminalOutcome(entry, event.getTradeSignal(), event.getHarmonicStopResolutionPrice(),
                    "Harmonic target reached", "Modeled primary-target exit");
            case STOPPED -> SignalArchiveOutcome.available(
                    "Harmonic stop reached",
                    directionalReturnPercent(event.getTradeSignal(), entry, stopExit),
                    stopExit,
                    "Modeled protective-stop exit");
            case TIME_STOPPED -> terminalOutcome(
                    entry, event.getTradeSignal(), event.getHarmonicStopResolutionPrice(),
                    "Time stop", "Trade closed at the saved horizon close");
            case ACTIVE, PROJECTION_ONLY -> pendingOutcome(
                    event, closesCountedFrom(event), entry, event.getTradeSignal(),
                    "Pending harmonic outcome", "Current return before the saved trade horizon");
        };
    }

    private SignalArchiveOutcome elliottArchiveOutcome(AlertEvent event) {
        ElliottTradePlanService.StagePlanView plan = elliottTradePlanService == null
                ? null : elliottTradePlanService.latestPlan(event).orElse(null);
        if (plan == null) {
            return legacyElliottArchiveOutcome(event);
        }
        return elliottArchiveOutcome(
                event, plan.entryTimestamp(), plan.entryPrice(), plan.expectedMove(), plan.stage(), plan);
    }

    private SignalArchiveOutcome elliottArchiveOutcome(
            AlertEvent event,
            long notificationTimestamp,
            double notificationEntry,
            TradeSignal expectedMove,
            ElliottSignalStage notificationStage,
            ElliottTradePlanService.StagePlanView latestPlan) {
        // A plan filled at an open counts that candle's close; older plans entered at the notification close.
        long countedFrom = "FILLED".equals(latestPlan.fillStatus()) ? notificationTimestamp - 1 : notificationTimestamp;
        java.util.function.Supplier<SignalArchiveOutcome> horizon = () -> horizonOutcome(
                event, AlertPatternFamily.ELLIOTT_WAVE, countedFrom, expectedMove, notificationStage,
                !latestPlan.actionable());
        if (latestPlan.status() == ElliottTradePlanStatus.PROJECTION_ONLY && !latestPlan.trackedProjection()) {
            // Plans of older versions were never given exit rules, so the horizon measures them.
            return horizon.get();
        }
        SignalArchiveOutcome outcome = elliottStageOutcome(
                event, countedFrom, notificationEntry, expectedMove, notificationStage, latestPlan);
        // A projection-only plan is followed with the trade rules, so its result is the what-if return.
        outcome = latestPlan.trackedProjection() || !latestPlan.actionable() ? outcome.asProjection() : outcome;
        return withHorizonFallback(outcome, horizon);
    }

    private SignalArchiveOutcome elliottStageOutcome(
            AlertEvent event,
            long countedFrom,
            double notificationEntry,
            TradeSignal expectedMove,
            ElliottSignalStage notificationStage,
            ElliottTradePlanService.StagePlanView latestPlan) {
        String stage = elliottStageLabel(notificationStage);
        if ((latestPlan.status() == ElliottTradePlanStatus.ACTIVE || latestPlan.trackedProjection())
                && latestPlan.awaitingFill()) {
            return SignalArchiveOutcome.pending(stage + " awaiting entry", "The trade enters at the next candle's open");
        }
        return switch (latestPlan.status()) {
            case ACTIVE, PROJECTION_ONLY -> pendingOutcome(
                    event, countedFrom, notificationEntry, expectedMove,
                    "Pending " + stage + " outcome", "Current return since entry");
            case NOT_FILLED -> SignalArchiveOutcome.noTrade(stage + " not filled", latestPlan.resolutionReason());
            case TARGET_REACHED -> terminalOutcome(
                    notificationEntry, expectedMove, latestPlan.resolutionClosePrice(),
                    stage + " target reached", "Resolved using the saved plan execution rules");
            case STOPPED -> terminalOutcome(
                    notificationEntry, expectedMove, latestPlan.resolutionClosePrice(),
                    stage + " stop reached", "Resolved using the saved plan execution rules");
            case STRUCTURE_INVALIDATED -> terminalOutcome(
                    notificationEntry, expectedMove, latestPlan.resolutionClosePrice(),
                    stage + " invalidated", "Elliott structure invalidated");
            case TIME_STOPPED -> terminalOutcome(notificationEntry, expectedMove, latestPlan.resolutionClosePrice(),
                    stage + " time stop", "Saved trade horizon completed");
            case STAGE_COMPLETED -> terminalOutcome(
                    notificationEntry, expectedMove, latestPlan.resolutionClosePrice(),
                    stage + " completed", "Measured through confirmation of the next Elliott stage");
            case REVISED -> terminalOutcome(
                    notificationEntry, expectedMove, latestPlan.resolutionClosePrice(),
                    stage + " revised", "Measured through the replacement stage endpoint");
        };
    }

    private SignalArchiveOutcome legacyElliottArchiveOutcome(AlertEvent event) {
        boolean projection = Boolean.FALSE.equals(event.getTradeActionable());
        java.util.function.Supplier<SignalArchiveOutcome> horizon = () -> horizonOutcome(
                event, AlertPatternFamily.ELLIOTT_WAVE, event.getSignalCandleTimestamp(), event.getTradeSignal(),
                null, projection || "PROJECTION_ONLY".equals(event.getElliottTradePlanStatus()));
        if (event.getTradeEntryPrice() == null || event.getElliottTradePlanStatus() == null) {
            return horizon.get();
        }
        ElliottTradePlanStatus status;
        try {
            status = ElliottTradePlanStatus.valueOf(event.getElliottTradePlanStatus());
        } catch (IllegalArgumentException exception) {
            return horizon.get();
        }
        return switch (status) {
            // No plan could be built for this count, so there is nothing to replay.
            case PROJECTION_ONLY -> horizon.get();
            case NOT_FILLED -> SignalArchiveOutcome.noTrade("Not filled", event.getElliottTradeResolutionReason());
            case ACTIVE -> pendingOutcome(
                    event, event.getSignalCandleTimestamp(), event.getTradeEntryPrice(), event.getTradeSignal(),
                    "Pending Elliott outcome", "Current return since the notification close");
            default -> withHorizonFallback(terminalOutcome(
                    event.getTradeEntryPrice(), event.getTradeSignal(), event.getElliottTradeResolutionClose(),
                    "Elliott " + status.name().toLowerCase(Locale.ROOT).replace('_', ' '),
                    event.getElliottTradeResolutionReason()), horizon);
        };
    }

    /** Closes after this timestamp count toward an open trade; a next-open fill counts its own candle. */
    private static Long closesCountedFrom(AlertEvent event) {
        return event.getTradeEntryTimestamp() != null && "FILLED".equals(event.getTradeFillStatus())
                ? event.getTradeEntryTimestamp() - 1 : event.getSignalCandleTimestamp();
    }

    /** The candle after which a horizon measurement starts: the confirming candle when there is one. */
    private static Long horizonAnchor(AlertEvent event) {
        return event.getDetectionCandleTimestamp() != null
                ? event.getDetectionCandleTimestamp() : event.getSignalCandleTimestamp();
    }

    /** A plan-based outcome that could not produce a number falls back to the horizon measurement. */
    private static SignalArchiveOutcome withHorizonFallback(
            SignalArchiveOutcome outcome, java.util.function.Supplier<SignalArchiveOutcome> horizon) {
        return outcome.available() || outcome.pending() ? outcome : horizon.get();
    }

    /**
     * Measures a signal without a usable trade plan: entry at the open of the first candle after
     * {@code anchor}, valued at the close {@code N} completed candles later, or at the latest completed
     * close until then. {@code N} is the family's trade horizon for the interval.
     */
    private SignalArchiveOutcome horizonOutcome(AlertEvent event,
                                                AlertPatternFamily family,
                                                Long anchor,
                                                TradeSignal direction,
                                                ElliottSignalStage stage,
                                                boolean projection) {
        AlertRule rule = event.getAlertRule();
        if (rule == null || rule.getStockAsset() == null || anchor == null
                || (direction != TradeSignal.BUY && direction != TradeSignal.SELL)) {
            return SignalArchiveOutcome.unavailable("Outcome unavailable", "The signal has no direction or candle to measure from");
        }
        TimeInterval interval = rule.getInterval() == null ? TimeInterval.DAILY : rule.getInterval();
        int horizon = SignalHorizonOutcome.horizonCandles(family, interval);
        String symbol = rule.getStockAsset().getTickerSymbol();
        List<Candle> following = AnalysisComputationScope.memo(
                List.of("archive-horizon", symbol, interval, anchor, horizon),
                () -> completedCandlesAfter(symbol, interval, anchor, horizon));
        SignalHorizonOutcome.Measurement measurement = SignalHorizonOutcome.measure(following, horizon);
        SignalArchiveOutcome outcome;
        String stageName = stage == null ? null : elliottStageLabel(stage);
        if (measurement == null) {
            outcome = following.isEmpty()
                    ? SignalArchiveOutcome.pending(stageName == null ? "Awaiting entry" : stageName + " awaiting entry",
                            "The measurement starts at the next candle's open")
                    : SignalArchiveOutcome.unavailable("Outcome unavailable", "The candles after this signal have no valid prices");
        } else {
            String label = measurement.complete()
                    ? stageName == null ? "Close after " + horizon + " candles" : stageName + " close after " + horizon + " candles"
                    : stageName == null ? "Open · current return" : "Pending " + stageName + " outcome";
            outcome = SignalArchiveOutcome.available(
                    label,
                    directionalReturnPercent(direction, measurement.entry(), measurement.exit()),
                    measurement.exit(),
                    measurement.complete()
                            ? "No stop and target were stored, so this runs from the next open to the close " + horizon + " candles later"
                            : "No stop and target were stored, so this is the return since the next open; it closes " + horizon + " candles after entry");
        }
        return projection ? outcome.asProjection() : outcome;
    }

    private List<Candle> completedCandlesAfter(String symbol, TimeInterval interval, long anchor, int limit) {
        long completeBefore;
        try {
            completeBefore = candleCompletionService == null ? Long.MAX_VALUE
                    : candleCompletionService.firstIncompleteCandleTimestamp(interval);
        } catch (IllegalArgumentException unsupported) {
            completeBefore = Long.MAX_VALUE;
        }
        return candleRepository.findBySymbolAndTimeIntervalAndTimestampGreaterThanAndTimestampLessThanOrderByTimestampAsc(
                symbol, toApiInterval(interval), anchor, completeBefore, PageRequest.of(0, limit));
    }

    private SignalArchiveOutcome pendingOutcome(
            AlertEvent event,
            Long entryTimestamp,
            double entryPrice,
            TradeSignal tradeSignal,
            String label,
            String detail) {
        Double latestClose = latestCompletedCloseAfter(event, entryTimestamp);
        return latestClose == null
                ? SignalArchiveOutcome.pending(label, "Awaiting the first completed outcome candle")
                : SignalArchiveOutcome.available(
                label,
                directionalReturnPercent(tradeSignal, entryPrice, latestClose),
                latestClose,
                detail);
    }

    private SignalArchiveOutcome terminalOutcome(
            double entryPrice,
            TradeSignal tradeSignal,
            Double exitPrice,
            String label,
            String detail) {
        return exitPrice == null || !Double.isFinite(exitPrice)
                ? SignalArchiveOutcome.unavailable(label, "The stored resolution close is unavailable")
                : SignalArchiveOutcome.available(
                label,
                directionalReturnPercent(tradeSignal, entryPrice, exitPrice),
                exitPrice,
                detail == null || detail.isBlank() ? "Stored trade-plan resolution" : detail);
    }

    private Double latestCompletedCloseAfter(AlertEvent event, Long entryTimestamp) {
        if (event == null || event.getAlertRule() == null || entryTimestamp == null) return null;
        AlertRule rule = event.getAlertRule();
        String symbol = rule.getStockAsset().getTickerSymbol();
        return AnalysisComputationScope.memo(java.util.List.of("archive-candles", symbol, rule.getInterval()),
                () -> candleRepository.findTop100BySymbolAndTimeIntervalOrderByTimestampDesc(
                        symbol, toApiInterval(rule.getInterval()))).stream()
                .filter(candle -> candle.getTimestamp() != null
                        && candle.getTimestamp() > entryTimestamp
                        && candle.getClosePrice() != null
                        && Double.isFinite(candle.getClosePrice()))
                .filter(candle -> candleCompletionService == null
                        || candleCompletionService.isComplete(candle.getTimestamp(), rule.getInterval()))
                .map(Candle::getClosePrice)
                .findFirst()
                .orElse(null);
    }

    private String elliottStageLabel(ElliottSignalStage stage) {
        if (stage == null) return "Elliott stage";
        return switch (stage) {
            case WAVE_II_END -> "Wave II";
            case WAVE_III_END -> "Wave III";
            case WAVE_IV_END -> "Wave IV";
            case WAVE_V_END -> "Wave V";
            case CORRECTION_END -> "correction";
        };
    }
}
