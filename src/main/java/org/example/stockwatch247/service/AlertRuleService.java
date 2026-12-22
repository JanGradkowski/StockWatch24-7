package org.example.stockwatch247.service;

import jakarta.transaction.Transactional;
import org.example.stockwatch247.model.AlertEvent;
import org.example.stockwatch247.model.AlertRule;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.EnrichedCandle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.AlertPatternFamily;
import org.example.stockwatch247.model.enums.CandlePattern;
import org.example.stockwatch247.model.enums.ElliottSignalStage;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.SignalLifecycleStatus;
import org.example.stockwatch247.model.enums.SignalStength;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.TradeSignal;
import org.example.stockwatch247.repository.AlertEventRepository;
import org.example.stockwatch247.repository.AlertRuleRepository;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.TechnicalOutlookSubscriptionRepository.DashboardSubscription;
import org.example.stockwatch247.repository.TechnicalOutlookSubscriptionRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.example.stockwatch247.service.AlertViews.*;
import org.example.stockwatch247.service.CandlePatternDetectionService.DetectedSignal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.example.stockwatch247.service.SignalDescriptions.*;

@Service
public class AlertRuleService {
    private static final String AUTOMATED_ANALYSIS_LABEL = "Automated Technical Analysis";
    private TechnicalOutlookSubscriptionRepository outlookSubscriptions;

    @Autowired
    void configureOutlookSubscriptions(TechnicalOutlookSubscriptionRepository repository) {
        this.outlookSubscriptions = repository;
    }

    private List<DashboardSubscription> activeOutlookSubscriptions(User user, String symbol) {
        return outlookSubscriptions == null ? List.of() : outlookSubscriptions.findDashboardSubscriptions(user, symbol);
    }

    @Autowired
    void setArchiveQuery(SignalArchiveQuery archiveQuery) { archive.setArchiveQuery(archiveQuery); }

    private SamePointSignals samePointSignals;

    @Autowired(required = false)
    void setSamePointSignals(SamePointSignals samePointSignals) {
        this.samePointSignals = samePointSignals;
        archive.setSamePointSignals(samePointSignals);
    }

    private static final int DEFAULT_SIGNAL_CANDLES = 100;
    private static final int HIGHER_INTERVAL_SIGNAL_CANDLES = 100;
    private static final int DASHBOARD_LATEST_SIGNAL_LIMIT = 8;
    private static final int MAX_ALERT_CHANGES_PER_REQUEST = 24;
    private final AlertRuleRepository alertRuleRepository;
    private final AlertEventRepository alertEventRepository;
    private final StockAssetRepository stockAssetRepository;
    private final CandleRepository candleRepository;
    private final TwelveDataService twelveDataService;
    private final JdbcTemplate jdbcTemplate;
    private final MarketDataService marketDataService;
    private final CandleCompletionService candleCompletionService;
    private final TechnicalIndicatorEnrichmentService enrichmentService;
    private final CandlePatternDetectionService detectionService;
    private final ElliottWaveDetectionService elliottWaveDetectionService;
    private final boolean dailyElliottEnabled;
    private final boolean weeklyElliottEnabled;
    private final boolean monthlyElliottEnabled;
    private final int maxTrackedStocksPerUser;
    private final int maxGlobalTrackedStocks;
    private final AnalysisPreferencesService preferencesService;
    private final CandlestickPatternPreferencesService patternPreferencesService;
    private final SignalArchiveReader archive;
    private final SignalDetailReader details;
    private ElliottWavePreferencesService elliottWavePreferencesService;
    private HarmonicPatternDetectionService harmonicPatternDetectionService;
    private HarmonicPatternPreferencesService harmonicPatternPreferencesService;

    @Autowired
    public AlertRuleService(AlertRuleRepository alertRuleRepository,
                            AlertEventRepository alertEventRepository,
                            StockAssetRepository stockAssetRepository,
                             CandleRepository candleRepository,
                            TwelveDataService twelveDataService,
                            JdbcTemplate jdbcTemplate,
                            MarketDataService marketDataService,
                            CandleCompletionService candleCompletionService,
                            TechnicalIndicatorEnrichmentService enrichmentService,
                            CandlePatternDetectionService detectionService,
                            ElliottWaveDetectionService elliottWaveDetectionService,
                             @Value("${alerts.elliott.daily-enabled:true}") boolean dailyElliottEnabled,
                             @Value("${alerts.elliott.weekly-enabled:true}") boolean weeklyElliottEnabled,
                             @Value("${alerts.elliott.monthly-enabled:true}") boolean monthlyElliottEnabled,
                             @Value("${alerts.max-tracked-stocks-per-user:300}") int maxTrackedStocksPerUser,
                             @Value("${alerts.max-global-tracked-stocks:500}") int maxGlobalTrackedStocks,
                             AnalysisPreferencesService preferencesService,
                             CandlestickPatternPreferencesService patternPreferencesService) {
        this.alertRuleRepository = alertRuleRepository;
        this.alertEventRepository = alertEventRepository;
        this.stockAssetRepository = stockAssetRepository;
        this.candleRepository = candleRepository;
        this.twelveDataService = twelveDataService;
        this.jdbcTemplate = jdbcTemplate;
        this.marketDataService = marketDataService;
        this.candleCompletionService = candleCompletionService;
        this.enrichmentService = enrichmentService;
        this.detectionService = detectionService;
        this.elliottWaveDetectionService = elliottWaveDetectionService;
        this.dailyElliottEnabled = dailyElliottEnabled;
        this.weeklyElliottEnabled = weeklyElliottEnabled;
        this.monthlyElliottEnabled = monthlyElliottEnabled;
        this.maxTrackedStocksPerUser = Math.max(1, maxTrackedStocksPerUser);
        this.maxGlobalTrackedStocks = Math.max(this.maxTrackedStocksPerUser, maxGlobalTrackedStocks);
        this.preferencesService = preferencesService;
        this.patternPreferencesService = patternPreferencesService;
        this.archive = new SignalArchiveReader(alertRuleRepository, alertEventRepository, candleRepository, candleCompletionService);
        this.details = new SignalDetailReader(alertEventRepository, candleRepository, candleCompletionService, enrichmentService,
                detectionService, preferencesService, this::elliottDetector);
    }

    @Autowired
    void configureElliottWavePreferences(ElliottWavePreferencesService elliottWavePreferencesService) {
        this.elliottWavePreferencesService = elliottWavePreferencesService;
    }

    private TrackedInstrumentGuard trackedInstrumentGuard;

    @Autowired
    void configureTrackedInstrumentGuard(TrackedInstrumentGuard trackedInstrumentGuard) {
        this.trackedInstrumentGuard = trackedInstrumentGuard;
    }

    @Autowired
    void configureElliottTradePlans(ElliottTradePlanService elliottTradePlanService) {
        archive.setElliottTradePlans(elliottTradePlanService);
        details.setElliottTradePlans(elliottTradePlanService);
    }

    @Autowired
    void configureElliottProjections(ElliottProjectionService elliottProjectionService) {
        details.setElliottProjections(elliottProjectionService);
    }

    @Autowired
    void configureHarmonicPatternPreferences(
            HarmonicPatternDetectionService harmonicPatternDetectionService,
            HarmonicPatternPreferencesService harmonicPatternPreferencesService) {
        this.harmonicPatternDetectionService = harmonicPatternDetectionService;
        this.harmonicPatternPreferencesService = harmonicPatternPreferencesService;
    }

    AlertRuleService(AlertRuleRepository alertRuleRepository,
                     AlertEventRepository alertEventRepository,
                     StockAssetRepository stockAssetRepository,
                     CandleRepository candleRepository,
                     TwelveDataService twelveDataService,
                     JdbcTemplate jdbcTemplate,
                     MarketDataService marketDataService,
                     CandleCompletionService candleCompletionService,
                     TechnicalIndicatorEnrichmentService enrichmentService,
                     CandlePatternDetectionService detectionService,
                     ElliottWaveDetectionService elliottWaveDetectionService,
                     boolean weeklyElliottEnabled,
                     boolean monthlyElliottEnabled,
                     int maxTrackedStocksPerUser,
                     int maxGlobalTrackedStocks) {
        this(alertRuleRepository, alertEventRepository, stockAssetRepository, candleRepository,
                twelveDataService, jdbcTemplate, marketDataService, candleCompletionService,
                enrichmentService, detectionService, elliottWaveDetectionService, true, weeklyElliottEnabled,
                monthlyElliottEnabled, maxTrackedStocksPerUser, maxGlobalTrackedStocks, null, null);
    }

    public List<TrackedAlertView> getActiveAlertViews(User user) {
        return alertRuleRepository.findByUserAndIsActiveTrueOrderByStockAsset_TickerSymbolAscIntervalAscPatternFamilyAscTradeSignalAsc(user)
                .stream()
                .map(rule -> toTrackedAlertView(rule, alertEventRepository.countByAlertRule(rule)))
                .toList();
    }

    public List<TrackedCompanyView> getActiveCompanyViews(User user) {
        return companyViews(alertRuleRepository.findByUserAndIsActiveTrueOrderByStockAsset_TickerSymbolAscIntervalAscPatternFamilyAscTradeSignalAsc(user),
                activeOutlookSubscriptions(user, null));
    }

    public List<TrackedCompanyView> getActiveCompanyViews(User user, java.util.Set<String> symbols) {
        if (symbols.isEmpty()) return List.of();
        return companyViews(alertRuleRepository.findByUserAndIsActiveTrueAndStockAsset_TickerSymbolIn(user, symbols),
                outlookSubscriptions == null ? List.of() : outlookSubscriptions.findDashboardSubscriptionsInSymbols(user, symbols));
    }

    private List<TrackedCompanyView> companyViews(List<AlertRule> activeRules, List<DashboardSubscription> outlooks) {
        Map<String, List<AlertRule>> rulesBySymbol = new LinkedHashMap<>();
        for (AlertRule rule : activeRules) {
            rulesBySymbol.computeIfAbsent(
                    rule.getStockAsset().getTickerSymbol(),
                    ignored -> new ArrayList<>()
            ).add(rule);
        }
        Map<String, List<DashboardSubscription>> outlooksBySymbol = outlooks.stream()
                .collect(Collectors.groupingBy(subscription -> subscription.getStockAsset().getTickerSymbol()));
        return java.util.stream.Stream.concat(rulesBySymbol.keySet().stream(), outlooksBySymbol.keySet().stream().sorted())
                .distinct()
                .map(symbol -> toTrackedCompanyView(rulesBySymbol.getOrDefault(symbol, List.of()),
                        outlooksBySymbol.getOrDefault(symbol, List.of())))
                .toList();
    }

    @Transactional
    public int unfollowAllTechnicalRules(User user) {
        if (user == null) {
            throw new IllegalArgumentException("User is required.");
        }
        int rules = alertRuleRepository.deactivateAllByUser(user);
        forgetWatchlistMonitoring(user, null);
        return rules + (outlookSubscriptions == null ? 0 : outlookSubscriptions.unfollow(user, null, LocalDateTime.now()));
    }

    private static final String TECHNICAL_WATCHLIST_SIGNALS =
            "('CANDLESTICK','ELLIOTT_WAVE','HARMONIC_FORMATION','OUTLOOK')";

    /**
     * Unfollowing must also remove the watchlist entries that asked for this monitoring; otherwise the
     * next watchlist change re-applies them and quietly switches the rules back on.
     */
    private void forgetWatchlistMonitoring(User user, Long stockAssetId) {
        if (jdbcTemplate == null || user == null || user.getId() == null) return;
        jdbcTemplate.update("delete from watchlist_member_signals s using watchlists w"
                        + " where s.watchlist_id = w.id and w.user_id = ? and s.signal_type in " + TECHNICAL_WATCHLIST_SIGNALS
                        + " and (cast(? as bigint) is null or s.stock_asset_id = ?)",
                user.getId(), stockAssetId, stockAssetId);
    }

    private void forgetWatchlistMonitoring(User user, long stockAssetId, String signalType, String interval, String direction) {
        if (jdbcTemplate == null || user == null || user.getId() == null) return;
        jdbcTemplate.update("delete from watchlist_member_signals s using watchlists w"
                        + " where s.watchlist_id = w.id and w.user_id = ? and s.stock_asset_id = ?"
                        + " and s.signal_type = ? and s.interval = ? and s.direction = ?",
                user.getId(), stockAssetId, signalType, interval, direction);
    }

    @Transactional
    public int unfollowAllTechnicalRules(User user, String rawSymbol) {
        if (user == null) {
            throw new IllegalArgumentException("User is required.");
        }
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        StockAsset stockAsset = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (stockAsset == null) {
            return 0;
        }
        List<AlertRule> activeRules = alertRuleRepository
                .findByUserAndStockAssetAndIsActiveTrue(user, stockAsset);
        activeRules.forEach(rule -> rule.setActive(false));
        if (!activeRules.isEmpty()) {
            alertRuleRepository.saveAll(activeRules);
        }
        forgetWatchlistMonitoring(user, stockAsset.getId());
        return activeRules.size() + (outlookSubscriptions == null ? 0
                : outlookSubscriptions.unfollow(user, symbol, LocalDateTime.now()));
    }

    @Transactional
    public int unfollowSelectedTechnicalRules(User user, String rawSymbol, List<Long> rawRuleIds) {
        return unfollowSelectedTechnicalRules(user, rawSymbol, rawRuleIds, List.of());
    }

    @Transactional
    public int unfollowSelectedTechnicalRules(User user, String rawSymbol, List<Long> rawRuleIds,
                                              List<Long> rawOutlookSubscriptionIds) {
        if (user == null) throw new IllegalArgumentException("User is required.");
        List<Long> rules = rawRuleIds == null ? List.of() : rawRuleIds;
        List<Long> outlooks = rawOutlookSubscriptionIds == null ? List.of() : rawOutlookSubscriptionIds;
        int count = rules.size() + outlooks.size();
        if (count == 0 || count > MAX_ALERT_CHANGES_PER_REQUEST + 3) {
            throw new IllegalArgumentException("Select between 1 and 27 followed rules.");
        }
        Set<Long> ruleIds = selectedIds(rules);
        Set<Long> outlookIds = selectedIds(outlooks);
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        StockAsset stockAsset = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (stockAsset == null) {
            return 0;
        }
        List<AlertRule> selectedRules = alertRuleRepository
                .findByUserAndStockAssetAndIsActiveTrue(user, stockAsset)
                .stream()
                .filter(rule -> ruleIds.contains(rule.getId()))
                .toList();
        selectedRules.forEach(rule -> rule.setActive(false));
        if (!selectedRules.isEmpty()) {
            alertRuleRepository.saveAll(selectedRules);
        }
        if (stockAsset.getId() != null) {
            for (AlertRule rule : selectedRules) {
                forgetWatchlistMonitoring(user, stockAsset.getId(), normalizeFamily(rule.getPatternFamily()).name(),
                        rule.getInterval().name(), rule.getTradeSignal().name());
            }
            if (!outlookIds.isEmpty() && jdbcTemplate != null) {
                for (String interval : jdbcTemplate.queryForList(
                        "select interval from technical_outlook_subscriptions where user_id = ? and id = any(?)",
                        String.class, user.getId(), outlookIds.toArray(Long[]::new))) {
                    forgetWatchlistMonitoring(user, stockAsset.getId(), "OUTLOOK", interval, "ANY");
                }
            }
        }
        return selectedRules.size() + (outlookSubscriptions == null || outlookIds.isEmpty() ? 0
                : outlookSubscriptions.unfollowSelected(user, symbol, outlookIds, LocalDateTime.now()));
    }

    private Set<Long> selectedIds(List<Long> ids) {
        return ids.stream().peek(id -> {
            if (id == null || id <= 0) throw new IllegalArgumentException("Every selection must have a valid identifier.");
        }).collect(Collectors.toSet());
    }

    public List<LatestSignalView> getLatestSignalViews(User user) {
        return alertEventRepository
                .findByAlertRule_UserAndAlertRule_IsActiveTrueAndReadAtIsNullOrderBySentAtDescIdDesc(
                        user,
                        PageRequest.of(0, DASHBOARD_LATEST_SIGNAL_LIMIT)
                )
                .stream()
                .map(SignalDescriptions::toLatestSignalView)
                .toList();
    }

    @Transactional
    public List<ElliottWaveSignalCard> getElliottWaveSignalCards(
            User user,
            String rawSymbol,
            TimeInterval interval) {
        if (user == null) {
            throw new IllegalArgumentException("User is required.");
        }
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        validateFamilyInterval(AlertPatternFamily.ELLIOTT_WAVE, interval);

        List<AlertEvent> events = alertEventRepository.findElliottSignalCards(
                user,
                symbol,
                interval,
                AlertPatternFamily.ELLIOTT_WAVE
        );
        if (events.isEmpty()) {
            return List.of();
        }

        long firstIncompleteTimestamp = candleCompletionService.firstIncompleteCandleTimestamp(interval);
        TreeMap<Long, Candle> completedCandles = new TreeMap<>();
        candleRepository.findBySymbolAndTimeIntervalOrderByTimestampAsc(symbol, toApiInterval(interval))
                .stream()
                .filter(SignalDescriptions::validChartCandle)
                .filter(candle -> candle.getTimestamp() < firstIncompleteTimestamp)
                .forEach(candle -> completedCandles.put(candle.getTimestamp(), candle));

        Map<String, AlertEvent> firstEventByStage = new LinkedHashMap<>();
        for (AlertEvent event : events) {
            String key = event.getElliottCycleKey() + ':' + event.getElliottSignalStage();
            firstEventByStage.putIfAbsent(key, event);
        }
        return firstEventByStage.values().stream()
                .map(event -> toElliottWaveSignalCard(event, interval, completedCandles))
                .toList();
    }

    private ElliottWaveSignalCard toElliottWaveSignalCard(
            AlertEvent event,
            TimeInterval interval,
            TreeMap<Long, Candle> completedCandles) {
        Long signalTimestamp = event.getSignalCandleTimestamp();
        Candle signalCandle = signalTimestamp == null ? null : completedCandles.get(signalTimestamp);
        List<Candle> forwardCandles = signalTimestamp == null
                ? List.of()
                : completedCandles.tailMap(signalTimestamp, false).values().stream().toList();
        int availableForwardCandles = forwardCandles.size();
        boolean outcomeAvailable = validChartCandle(signalCandle)
                && availableForwardCandles >= MINIMUM_RESULT_CANDLES;
        Double bestDirectionalReturnPercent = null;
        Double windowEndDirectionalReturnPercent = null;
        String unavailableReason = null;

        if (outcomeAvailable) {
            double signalClose = signalCandle.getClosePrice();
            List<Candle> outcomeWindow = forwardCandles.subList(0, MINIMUM_RESULT_CANDLES);
            List<Double> returns = outcomeWindow.stream()
                    .map(candle -> directionalReturnPercent(
                            event.getTradeSignal(),
                            signalClose,
                            candle.getClosePrice()))
                    .toList();
            bestDirectionalReturnPercent = returns.stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
            windowEndDirectionalReturnPercent = returns.getLast();
        } else if (!validChartCandle(signalCandle)) {
            unavailableReason = "The completed signal candle is not available in the local cache.";
        } else {
            int remaining = MINIMUM_RESULT_CANDLES - availableForwardCandles;
            unavailableReason = "Waiting for " + remaining + " more completed "
                    + intervalLabel(interval) + " candle" + (remaining == 1 ? "" : "s") + ".";
        }

        ElliottSignalStage stage = event.getElliottSignalStage();
        SignalLifecycleStatus status = event.getLifecycleStatus();
        boolean sellSignal = event.getTradeSignal() == TradeSignal.SELL;
        return new ElliottWaveSignalCard(
                event.getId(),
                event.getElliottCycleKey(),
                stage,
                stage == ElliottSignalStage.CORRECTION_END
                        ? "ABC correction ending"
                        : "Wave V ending",
                event.getTradeSignal(),
                status,
                status.name().toLowerCase(Locale.ROOT),
                signalTimestamp,
                signalPeriodLabel(interval, signalTimestamp),
                outcomeAvailable,
                MINIMUM_RESULT_CANDLES,
                availableForwardCandles,
                bestDirectionalReturnPercent,
                windowEndDirectionalReturnPercent,
                sellSignal ? "Largest close-based loss avoided" : "Best close-based return",
                "Hypothetical hindsight over the first 10 completed " + intervalLabel(interval) + " candles.",
                unavailableReason,
                "/alerts/signals/" + event.getId()
        );
    }

    public SignalArchivePage getSignalArchive(User user,
                                               String requestedSort,
                                               String requestedDirection,
                                               int requestedPage) {
        return archive.getSignalArchive(user, requestedSort, requestedDirection, requestedPage);
    }

    public SignalArchivePage getSignalArchive(User user, String sort, String direction, int page,
                                               SignalArchiveFilter filter) {
        return archive.getSignalArchive(user, sort, direction, page, filter);
    }

    public CompanySignalArchive getCompanySignalArchive(User user, Long alertRuleId, String sort,
                                                         String direction, int page, SignalArchiveFilter filter) {
        return archive.getCompanySignalArchive(user, alertRuleId, sort, direction, page, filter);
    }

    public SignalArchiveQuery.Summary getSignalArchiveSummary(User user, SignalArchiveFilter filter) {
        return archive.getSignalArchiveSummary(user, filter);
    }

    public SignalArchiveQuery.Summary getCompanySignalArchiveSummary(User user, Long alertRuleId, SignalArchiveFilter filter) {
        return archive.getCompanySignalArchiveSummary(user, alertRuleId, filter);
    }

    public List<LatestSignalView> getSamePointSignals(User user, Long alertEventId) {
        return archive.getSamePointSignals(user, alertEventId);
    }

    public CompanySignalArchive getCompanySignalArchive(User user,
                                                         Long alertRuleId,
                                                         String requestedSort,
                                                         String requestedDirection,
                                                         int requestedPage) {
        return archive.getCompanySignalArchive(user, alertRuleId, requestedSort, requestedDirection, requestedPage);
    }

    public AlertRuleSignalHistory getSignalHistory(User user, Long alertRuleId) {
        AlertRule rule = alertRuleRepository.findByIdAndUserAndIsActiveTrue(alertRuleId, user)
                .orElseThrow(() -> new IllegalArgumentException("Active alert rule not found."));
        return toSignalHistory(rule);
    }

    public CompanySignalHistory getCompanySignalHistory(User user, Long alertRuleId) {
        AlertRule selectedRule = alertRuleRepository.findByIdAndUserAndIsActiveTrue(alertRuleId, user)
                .orElseThrow(() -> new IllegalArgumentException("Active alert rule not found."));
        List<AlertRuleSignalHistory> columns = alertRuleRepository
                .findByUserAndStockAssetAndIsActiveTrue(user, selectedRule.getStockAsset())
                .stream()
                .sorted(Comparator.comparing(AlertRule::getInterval)
                        .thenComparing(AlertRule::getPatternFamily)
                        .thenComparing(AlertRule::getTradeSignal))
                .map(this::toSignalHistory)
                .toList();
        long totalEventCount = columns.stream()
                .mapToLong(column -> column.events().size())
                .sum();
        return new CompanySignalHistory(
                selectedRule.getStockAsset().getTickerSymbol(),
                selectedRule.getStockAsset().getCompanyName(),
                columns.size(),
                totalEventCount,
                columns
        );
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
        details.setTransactions(manager);
    }

    public SignalDetailView getSignalDetail(User user, Long alertEventId) {
        return details.getSignalDetail(user, alertEventId);
    }

    /** Marks the signal read, with the other signals at its point: the archive showed them as one row. */
    @Transactional
    public boolean markSignalRead(User user, Long alertEventId) {
        return alertEventRepository.findOwnedByIdAndUser(alertEventId, user)
                .map(event -> {
                    LocalDateTime now = LocalDateTime.now();
                    event.markRead(now);
                    if (samePointSignals != null) {
                        List<Long> others = samePointSignals.others(List.of(alertEventId)).getOrDefault(alertEventId, List.of());
                        if (!others.isEmpty()) alertEventRepository.findOwnedArchiveIds(others, user).forEach(other -> other.markRead(now));
                    }
                    return true;
                })
                .orElse(false);
    }

    @Transactional
    public void backfillElliottProjection(Long alertEventId) {
        details.backfillElliottProjection(alertEventId);
    }

    private AlertRuleSignalHistory toSignalHistory(AlertRule rule) {
        List<AlertEventView> events = alertEventRepository.findByAlertRuleOrderBySignalCandleTimestampDesc(rule)
                .stream()
                .map(event -> toEventView(event, rule.getInterval(), normalizeFamily(rule.getPatternFamily())))
                .toList();
        TrackedAlertView alert = toTrackedAlertView(rule, events.size());
        return new AlertRuleSignalHistory(alert, events);
    }

    private TrackedCompanyView toTrackedCompanyView(List<AlertRule> rules, List<DashboardSubscription> outlooks) {
        StockAsset asset = rules.isEmpty() ? outlooks.getFirst().getStockAsset() : rules.getFirst().getStockAsset();
        InstrumentType instrumentType = asset.getInstrumentType() == null ? InstrumentType.EQUITY : asset.getInstrumentType();
        List<String> intervalLabels = java.util.stream.Stream.concat(
                        rules.stream().map(AlertRule::getInterval), outlooks.stream().map(DashboardSubscription::getInterval))
                .distinct().sorted().map(SignalDescriptions::intervalLabel).toList();
        List<String> familyLabels = new ArrayList<>(rules.stream()
                .map(rule -> familyLabel(rule.getPatternFamily())).distinct().toList());
        if (!outlooks.isEmpty()) familyLabels.add(AUTOMATED_ANALYSIS_LABEL);
        List<TradeSignal> tradeSignals = rules.stream().map(AlertRule::getTradeSignal).distinct().toList();
        long unreadSignalCount = rules.stream().mapToLong(alertEventRepository::countByAlertRuleAndReadAtIsNull).sum()
                + outlooks.stream().mapToLong(DashboardSubscription::getUnreadSignalCount).sum();
        return new TrackedCompanyView(rules.isEmpty() ? null : rules.getFirst().getId(),
                asset.getTickerSymbol(), asset.getCompanyName(), instrumentType,
                instrumentTypeLabel(instrumentType), instrumentGroup(instrumentType), rules.size() + outlooks.size(),
                intervalLabels, List.copyOf(familyLabels), tradeSignals, unreadSignalCount);
    }

    @Transactional
    public AlertRule setAlert(User user,
                              String rawSymbol,
                              TimeInterval interval,
                              TradeSignal signal,
                              AlertPatternFamily patternFamily,
                              boolean active) {
        AlertRuleChange change = validateAlertChange(
                new AlertRuleChange(interval, signal, patternFamily, active));

        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        StockAsset existing = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (existing == null && !active) {
            // Switching off an alert for an unknown listing creates nothing.
            AlertRule untracked = new AlertRule();
            StockAsset placeholder = new StockAsset();
            placeholder.setTickerSymbol(symbol);
            untracked.setUser(user);
            untracked.setStockAsset(placeholder);
            untracked.setInterval(change.interval());
            untracked.setTradeSignal(change.signal());
            untracked.setPatternFamily(change.patternFamily());
            untracked.setTargetPattern(defaultTargetPattern(change.signal(), change.patternFamily()));
            untracked.setActive(false);
            return untracked;
        }
        StockAsset stockAsset = existing != null ? existing
                : twelveDataService.upsertStockAsset(symbol, symbol, "UNKNOWN", "USD");

        if (active) {
            stockAsset = requireMarketData(stockAsset);
            enforceTrackedStockLimit(user, stockAsset);
        }

        return upsertAlertRule(user, stockAsset, change);
    }

    @Transactional
    public void applyAlertChanges(User user,
                                  String rawSymbol,
                                  List<AlertRuleChange> requestedChanges) {
        if (requestedChanges == null || requestedChanges.isEmpty()
                || requestedChanges.size() > MAX_ALERT_CHANGES_PER_REQUEST) {
            throw new IllegalArgumentException("An alert change batch must contain between 1 and "
                    + MAX_ALERT_CHANGES_PER_REQUEST + " entries.");
        }

        Map<AlertRuleKey, AlertRuleChange> changesByRule = new LinkedHashMap<>();
        for (AlertRuleChange requestedChange : requestedChanges) {
            AlertRuleChange change = validateAlertChange(requestedChange);
            AlertRuleKey key = new AlertRuleKey(
                    change.interval(), change.signal(), change.patternFamily());
            if (changesByRule.putIfAbsent(key, change) != null) {
                throw new IllegalArgumentException("Duplicate alert rule in change batch.");
            }
        }

        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        boolean activating = changesByRule.values().stream().anyMatch(AlertRuleChange::active);
        StockAsset existing = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (existing == null && !activating) {
            // Nothing can be switched off for a listing that was never tracked.
            return;
        }
        StockAsset resolved = existing != null ? existing
                : twelveDataService.upsertStockAsset(symbol, symbol, "UNKNOWN", "USD");

        if (activating) {
            resolved = requireMarketData(resolved);
            enforceTrackedStockLimit(user, resolved);
        }

        StockAsset stockAsset = resolved;
        changesByRule.values().forEach(change -> upsertAlertRule(user, stockAsset, change));
    }

    private StockAsset requireMarketData(StockAsset asset) {
        TrackedInstrumentGuard.requireExchangeSession(asset.getTickerSymbol());
        return trackedInstrumentGuard == null ? asset : trackedInstrumentGuard.requireMarketData(asset);
    }

    private AlertRuleChange validateAlertChange(AlertRuleChange change) {
        if (change == null || change.interval() == null || change.signal() == null) {
            throw new IllegalArgumentException("Alert interval and signal are required.");
        }
        if (change.signal() == TradeSignal.HOLD) {
            throw new IllegalArgumentException("Only BUY and SELL alert signals can be tracked.");
        }
        AlertPatternFamily family = normalizeFamily(change.patternFamily());
        validateFamilyInterval(family, change.interval());
        return new AlertRuleChange(change.interval(), change.signal(), family, change.active());
    }

    private AlertRule upsertAlertRule(User user,
                                      StockAsset stockAsset,
                                      AlertRuleChange change) {
        TimeInterval interval = change.interval();
        TradeSignal signal = change.signal();
        AlertPatternFamily family = change.patternFamily();

        AlertRule rule = alertRuleRepository
                .findByUserAndStockAssetAndIntervalAndTradeSignalAndPatternFamily(user, stockAsset, interval, signal, family)
                .orElseGet(AlertRule::new);

        rule.setUser(user);
        rule.setStockAsset(stockAsset);
        rule.setInterval(interval);
        rule.setTradeSignal(signal);
        rule.setPatternFamily(family);
        // Existing databases have a check constraint generated from the original enum values.
        // The tradeSignal column drives the new "any buy/sell pattern" behavior.
        rule.setTargetPattern(defaultTargetPattern(signal, family));
        rule.setActive(change.active());
        return alertRuleRepository.save(rule);
    }

    public Map<String, Object> checkLatestSignal(User user,
                                                 String rawSymbol,
                                                 TimeInterval interval,
                                                 TradeSignal signal,
                                                 AlertPatternFamily patternFamily) {
        if (signal == TradeSignal.HOLD) {
            throw new IllegalArgumentException("Only BUY and SELL signals can be checked.");
        }
        AlertPatternFamily family = normalizeFamily(patternFamily);
        validateFamilyInterval(family, interval);

        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        String apiInterval = toApiInterval(interval);
        MarketDataService.CandleSyncResult syncResult = marketDataService
                .syncCandles(symbol, apiInterval, null, true);
        if (!syncResult.successful()) {
            throw new MarketDataUnavailableException(symbol, apiInterval, syncResult.failureMessage());
        }

        int signalCandleCount = signalCandleCount(interval);
        // Same history and preparation as the scheduled check, so a manual check matches its alerts.
        int requiredHistory = family == AlertPatternFamily.ELLIOTT_WAVE
                ? SignalInputPreparation.elliottHistory(enrichmentService, interval)
                : enrichmentService.requiredInputCandles(signalCandleCount, interval);
        long firstIncompleteTimestamp =
                candleCompletionService.firstIncompleteCandleTimestamp(interval);
        List<Candle> latest = candleRepository
                .findBySymbolAndTimeIntervalAndTimestampLessThanOrderByTimestampDesc(
                symbol,
                apiInterval,
                firstIncompleteTimestamp,
                PageRequest.of(0, requiredHistory)
        );
        AnalysisPreferencesService.PreferencesView preferences = preferencesService == null
                ? AnalysisPreferencesService.factoryPreferences() : preferencesService.get(user);
        AnalysisPreferencesService.IntervalProfile profile = preferences.profile(interval);
        TechnicalIndicatorProfile technicalProfile = preferencesService == null
                ? TechnicalIndicatorProfile.forInterval(interval) : preferencesService.technicalProfile(profile);
        List<EnrichedCandle> enrichedCandles = enrichmentService.enrich(latest, signalCandleCount, technicalProfile);
        List<EnrichedCandle> elliottCandles = family == AlertPatternFamily.ELLIOTT_WAVE
                ? SignalInputPreparation.elliottInput(enrichmentService, latest, interval)
                : List.of();
        List<DetectedSignal> detectedSignals = detectSignals(
                latest,
                enrichedCandles,
                elliottCandles,
                interval,
                family,
                profile,
                user
        );
        List<Map<String, Object>> detected = detectedSignals.stream()
                .filter(detectedSignal -> signalFamily(detectedSignal) == family)
                .map(detectedSignal -> Map.<String, Object>of(
                        "pattern", detectedSignal.pattern().name(),
                        "patternFamily", family.name(),
                        "signal", detectedSignal.tradeSignal().name(),
                        "strength", detectedSignal.strength().name(),
                        "setupScore", detectedSignal.setupScore(),
                        "scoreVersion", scoreVersion(detectedSignal),
                        "reasons", detectedSignal.reasons(),
                        "timestamp", detectedSignal.candleTimestamp(),
                        "closePrice", detectedSignal.closePrice()
                ))
                .toList();

        List<String> matchingPatterns = detectedSignals.stream()
                .filter(detectedSignal -> signalFamily(detectedSignal) == family)
                .filter(detectedSignal -> detectedSignal.tradeSignal() == signal)
                .map(detectedSignal -> detectedSignal.pattern().name())
                .toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("symbol", symbol);
        response.put("interval", interval.name());
        response.put("signal", signal.name());
        response.put("patternFamily", family.name());
        response.put("analysisProfile", preferences.profileLabel());
        CandlestickHorizonGuidance.forSignal(family, interval).ifPresent(guidance -> {
            response.put("researchHorizonLabel", guidance.label());
            response.put("researchHorizonSummary", guidance.summary());
            response.put("researchHorizonDisclaimer", guidance.disclaimer());
        });
        response.put("candlesChecked", latest.size());
        response.put("enrichedCandlesChecked", enrichedCandles.size());
        response.put("matched", !matchingPatterns.isEmpty());
        response.put("matchingPatterns", matchingPatterns);
        response.put("detectedSignals", detected);
        response.put("firstIncompleteTimestamp", firstIncompleteTimestamp);
        if (!latest.isEmpty()) {
            Candle newest = latest.get(0);
            response.put("latestTimestamp", newest.getTimestamp());
            response.put("latestCompletedTimestamp", newest.getTimestamp());
            response.put("latestClosePrice", newest.getClosePrice());
        }
        return response;
    }

    public Map<String, Object> getAlertState(User user, String rawSymbol) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        StockAsset stockAsset = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("symbol", symbol);
        response.put("maxTrackedStocks", maxTrackedStocksPerUser);

        Map<String, Map<String, Boolean>> intervals = new LinkedHashMap<>();
        for (TimeInterval interval : List.of(TimeInterval.DAILY, TimeInterval.WEEKLY, TimeInterval.MONTHLY)) {
            Map<String, Boolean> signals = new LinkedHashMap<>();
            signals.put("BUY", false);
            signals.put("SELL", false);
            intervals.put(interval.name(), signals);
        }

        Map<String, Map<String, Map<String, Boolean>>> families = new LinkedHashMap<>();
        for (AlertPatternFamily family : AlertPatternFamily.values()) {
            Map<String, Map<String, Boolean>> familyIntervals = new LinkedHashMap<>();
            for (TimeInterval interval : List.of(TimeInterval.DAILY, TimeInterval.WEEKLY, TimeInterval.MONTHLY)) {
                Map<String, Boolean> signals = new LinkedHashMap<>();
                signals.put("BUY", false);
                signals.put("SELL", false);
                familyIntervals.put(interval.name(), signals);
            }
            families.put(family.name(), familyIntervals);
        }

        List<AlertRule> activeRules = stockAsset == null
                ? List.of()
                : alertRuleRepository.findByUserAndStockAssetAndIsActiveTrue(user, stockAsset);
        activeRules.forEach(rule -> {
                        if (intervals.containsKey(rule.getInterval().name())
                                && rule.getTradeSignal() != null
                                && rule.getTradeSignal() != TradeSignal.HOLD) {
                            intervals.get(rule.getInterval().name()).put(rule.getTradeSignal().name(), true);
                        }
                        AlertPatternFamily family = rule.getPatternFamily();
                        if (families.containsKey(family.name())
                                && families.get(family.name()).containsKey(rule.getInterval().name())
                                && rule.getTradeSignal() != null
                                && rule.getTradeSignal() != TradeSignal.HOLD) {
                            families.get(family.name())
                                    .get(rule.getInterval().name())
                                    .put(rule.getTradeSignal().name(), true);
                        }
                    });

        response.put("intervals", intervals);
        response.put("families", families);
        response.put("activeRules", activeRules.stream()
                .sorted(Comparator.comparing(AlertRule::getInterval)
                        .thenComparing(AlertRule::getPatternFamily)
                        .thenComparing(AlertRule::getTradeSignal))
                .map(rule -> new ActiveRuleSummary(
                        rule.getId(),
                        rule.getPatternFamily().name(),
                        familyLabel(rule.getPatternFamily()),
                        rule.getInterval().name(),
                        intervalLabel(rule.getInterval()),
                        rule.getTradeSignal().name()))
                .toList());
        response.put("outlookSubscriptions", activeOutlookSubscriptions(user, symbol).stream()
                .map(subscription -> new ActiveOutlookSummary(subscription.getId(), AUTOMATED_ANALYSIS_LABEL,
                        subscription.getInterval().name(), intervalLabel(subscription.getInterval())))
                .toList());
        response.put("trackedStocks", trackedInstrumentGuard == null
                ? alertRuleRepository.countDistinctActiveStocksByUser(user)
                : trackedInstrumentGuard.trackedCount(user));
        return response;
    }

    private void enforceTrackedStockLimit(User user, StockAsset stockAsset) {
        if (trackedInstrumentGuard != null) {
            // Alerts and automated outlooks share one definition of a tracked instrument.
            trackedInstrumentGuard.enforceCapacity(user, stockAsset);
            return;
        }
        // Serialize quota decisions so concurrent requests cannot race past either cap.
        jdbcTemplate.queryForObject(
                "select lock_name from security_resource_locks where lock_name = ? for update",
                String.class,
                "alert-stock-quota");

        if (alertRuleRepository.existsByUserAndStockAssetAndIsActiveTrue(user, stockAsset)) {
            return;
        }
        if (alertRuleRepository.countDistinctActiveStocksByUser(user) >= maxTrackedStocksPerUser) {
            throw new ConflictException(
                    "Per-user tracked market instrument limit reached (" + maxTrackedStocksPerUser + ").");
        }
        if (!alertRuleRepository.existsByStockAssetAndIsActiveTrue(stockAsset)
                && alertRuleRepository.countDistinctActiveStocks() >= maxGlobalTrackedStocks) {
            throw new ConflictException("Global market data capacity has been reached.");
        }
    }

    private List<DetectedSignal> detectSignals(List<Candle> candles,
                                               List<EnrichedCandle> enrichedCandles,
                                               List<EnrichedCandle> elliottCandles,
                                               TimeInterval interval,
                                               AlertPatternFamily family,
                                               AnalysisPreferencesService.IntervalProfile profile,
                                               User user) {
        if (family == AlertPatternFamily.CANDLESTICK) {
            var context = new CandlestickFormationIntegrity(candles).latestContext(enrichedCandles);
            return preferencesService == null
                    ? detectionService.detectAlertSignalsFactory(context, interval)
                    : detectionService.detectAlertSignals(
                    context,
                    preferencesService.trendDetectionRules(profile),
                    patternPreferencesService == null
                            ? CandlestickPatternPreferencesService.factoryPreferences()
                            : patternPreferencesService.get(user));
        }
        if (family == AlertPatternFamily.HARMONIC_FORMATION) {
            HarmonicPatternDetectionService detector = harmonicDetector(user).forAlerts();
            List<Candle> chronological = SignalInputPreparation.chronological(candles);
            // Alerts fire only for recent formations newly available on the latest completed candle.
            return detector.detectNewlyAvailable(chronological).stream()
                    .filter(formation -> HarmonicPatternDetectionService.stillActionable(formation, chronological,
                            interval, HarmonicPatternDetectionService.defaultAlertEndpointAge(interval)))
                    .map(formation -> {
                        Double closePrice = candles.stream()
                                .filter(candle -> candle.getTimestamp() != null
                                        && candle.getTimestamp() == formation.confirmationTimestamp())
                                .map(Candle::getClosePrice)
                                .findFirst()
                                .orElse(null);
                        return new DetectedSignal(
                                HarmonicPatternDetectionService.signalPattern(formation.pattern()),
                                formation.tradeSignal(),
                                harmonicStrength(formation.qualityScore()),
                                formation.qualityScore(),
                                formation.reasons(),
                                formation.confirmationTimestamp(),
                                closePrice);
                    })
                    .toList();
        }
        if (!isElliottEnabled(interval)) {
            return List.of();
        }
        return elliottDetector(user, interval).detectAlertSignals(elliottCandles).stream()
                .filter(this::isActionableElliottTurningPoint)
                .toList();
    }

    private ElliottWaveDetectionService elliottDetector(User user, TimeInterval interval) {
        if (user == null || elliottWavePreferencesService == null) {
            return elliottWaveDetectionService;
        }
        return elliottWaveDetectionService.configured(
                elliottWavePreferencesService.get(user).profile(interval).rules());
    }

    private HarmonicPatternDetectionService harmonicDetector(User user) {
        HarmonicPatternDetectionService fallback = harmonicPatternDetectionService == null
                ? new HarmonicPatternDetectionService() : harmonicPatternDetectionService;
        return user == null || harmonicPatternPreferencesService == null
                ? fallback
                : harmonicPatternPreferencesService.detector(user, fallback);
    }

    private SignalStength harmonicStrength(int score) {
        if (score >= 85) return SignalStength.HIGH_CONFIDENCE;
        if (score >= 75) return SignalStength.MEDIUM_CONFIDENCE;
        if (score > 0) return SignalStength.LOW_CONFIDENCE;
        return SignalStength.WEAK_IGNORE;
    }

    private int signalCandleCount(TimeInterval interval) {
        return isHigherInterval(interval) ? HIGHER_INTERVAL_SIGNAL_CANDLES : DEFAULT_SIGNAL_CANDLES;
    }

    private boolean isHigherInterval(TimeInterval interval) {
        return interval == TimeInterval.WEEKLY || interval == TimeInterval.MONTHLY;
    }

    private boolean isElliottEnabled(TimeInterval interval) {
        return interval == TimeInterval.DAILY && dailyElliottEnabled
                || interval == TimeInterval.WEEKLY && weeklyElliottEnabled
                || interval == TimeInterval.MONTHLY && monthlyElliottEnabled;
    }

    private void validateFamilyInterval(AlertPatternFamily family, TimeInterval interval) {
        if (normalizeFamily(family) == AlertPatternFamily.ELLIOTT_WAVE
                && interval != TimeInterval.DAILY
                && interval != TimeInterval.WEEKLY
                && interval != TimeInterval.MONTHLY) {
            throw new IllegalArgumentException("Elliott Wave alerts are available only for daily, weekly, and monthly intervals.");
        }
    }

    private CandlePattern defaultTargetPattern(TradeSignal signal, AlertPatternFamily family) {
        if (normalizeFamily(family) == AlertPatternFamily.HARMONIC_FORMATION) {
            return CandlePattern.ANY;
        }
        if (normalizeFamily(family) == AlertPatternFamily.ELLIOTT_WAVE) {
            return signal == TradeSignal.BUY
                    ? CandlePattern.ELLIOTT_BULLISH_CORRECTION
                    : CandlePattern.ELLIOTT_BEARISH_CORRECTION;
        }
        return signal == TradeSignal.BUY ? CandlePattern.BULLISH_ENGULFING : CandlePattern.BEARISH_ENGULFING;
    }

    private AlertPatternFamily signalFamily(DetectedSignal signal) {
        return AlertPatternFamily.forPattern(signal.pattern());
    }

    private boolean isElliottPattern(CandlePattern pattern) {
        return pattern != null && pattern.name().startsWith("ELLIOTT_");
    }

    private boolean isHarmonicPattern(CandlePattern pattern) {
        return pattern != null && pattern.name().startsWith("HARMONIC_");
    }

    private String scoreVersion(DetectedSignal signal) {
        if (isElliottPattern(signal.pattern())) return ElliottWaveDetectionService.SETUP_SCORE_VERSION;
        if (isHarmonicPattern(signal.pattern())) return HarmonicPatternDetectionService.RULE_VERSION;
        String active = detectionService == null ? null : detectionService.scoreVersion();
        return active == null ? CandlePatternDetectionService.SETUP_SCORE_VERSION : active;
    }

    private boolean isActionableElliottTurningPoint(DetectedSignal signal) {
        CandlePattern pattern = signal.pattern();
        return isElliottPattern(pattern)
                && (pattern.name().endsWith("WAVE_V_END") || pattern.name().endsWith("CORRECTION"));
    }

    private record AlertRuleKey(
            TimeInterval interval,
            TradeSignal signal,
            AlertPatternFamily patternFamily
    ) {
    }
}
