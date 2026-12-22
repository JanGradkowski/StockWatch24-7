package org.example.stockwatch247.service.insider;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.InsiderActivityRefreshState;
import org.example.stockwatch247.model.InsiderTrade;
import org.example.stockwatch247.model.InsiderTradeDelivery;
import org.example.stockwatch247.model.InsiderTradeSubscription;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.InsiderDeliveryStatus;
import org.example.stockwatch247.model.enums.InsiderTradeType;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.InsiderActivityRefreshStateRepository;
import org.example.stockwatch247.repository.InsiderTradeDeliveryRepository;
import org.example.stockwatch247.repository.InsiderTradeRepository;
import org.example.stockwatch247.repository.InsiderTradeSubscriptionRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.service.AlertNotificationService;
import org.example.stockwatch247.service.CandleCompletionService;
import org.example.stockwatch247.service.MarketDataService;
import org.example.stockwatch247.service.insider.InsiderTradeProvider.ProviderTrade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class InsiderActivityService {
    private static final Logger log = LoggerFactory.getLogger(InsiderActivityService.class);

    private final StockAssetRepository stockAssetRepository;
    private final InsiderTradeRepository tradeRepository;
    private final InsiderTradeSubscriptionRepository subscriptionRepository;
    private final InsiderTradeDeliveryRepository deliveryRepository;
    private final InsiderActivityRefreshStateRepository refreshStateRepository;
    private final CandleRepository candleRepository;
    private final CandleCompletionService candleCompletionService;
    private final MarketDataService marketDataService;
    private final InsiderTradeProvider provider;
    private final AlertNotificationService notificationService;
    private final boolean enabled;
    private final int historyDays;
    private final int maximumFollows;
    private final Object[] assetLocks = java.util.stream.IntStream.range(0, 256).mapToObj(i -> new Object()).toArray();
    /** Stocks no one follows for filings but whose filings a custom alert reads; optional so tests can leave it out. */
    private org.example.stockwatch247.service.customalert.CustomAlertActivityTargets customAlertTargets;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCustomAlertTargets(org.example.stockwatch247.service.customalert.CustomAlertActivityTargets customAlertTargets) {
        this.customAlertTargets = customAlertTargets;
    }

    public InsiderActivityService(
            StockAssetRepository stockAssetRepository,
            InsiderTradeRepository tradeRepository,
            InsiderTradeSubscriptionRepository subscriptionRepository,
            InsiderTradeDeliveryRepository deliveryRepository,
            InsiderActivityRefreshStateRepository refreshStateRepository,
            CandleRepository candleRepository,
            CandleCompletionService candleCompletionService,
            MarketDataService marketDataService,
            InsiderTradeProvider provider,
            AlertNotificationService notificationService,
            @Value("${insider-activity.enabled:true}") boolean enabled,
            @Value("${insider-activity.history-days:730}") int historyDays,
            @Value("${insider-activity.maximum-follows-per-user:50}") int maximumFollows) {
        this.stockAssetRepository = stockAssetRepository;
        this.tradeRepository = tradeRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.deliveryRepository = deliveryRepository;
        this.refreshStateRepository = refreshStateRepository;
        this.candleRepository = candleRepository;
        this.candleCompletionService = candleCompletionService;
        this.marketDataService = marketDataService;
        this.provider = provider;
        this.notificationService = notificationService;
        this.enabled = enabled;
        this.historyDays = Math.max(30, historyDays);
        this.maximumFollows = Math.max(1, maximumFollows);
    }

    @Transactional(readOnly = true)
    public ActivityState getState(User user, String symbol) {
        return stateFor(user, requireEligibleStock(symbol));
    }

    public ActivityState setFollowing(User user, String symbol, boolean following) {
        StockAsset asset = requireEligibleStock(symbol);
        InsiderTradeSubscription subscription = subscriptionRepository
                .findByUserAndStockAsset(user, asset)
                .orElse(null);
        Instant now = Instant.now();
        boolean needsBaseline = false;

        if (following) {
            if (subscription == null || !subscription.isActive()) {
                if (subscriptionRepository.countByUserAndActiveTrue(user) >= maximumFollows) {
                    throw new org.example.stockwatch247.service.ConflictException(
                            "The maximum number of insider activity follows has been reached.");
                }
                if (subscription == null) {
                    subscription = new InsiderTradeSubscription();
                    subscription.setUser(user);
                    subscription.setStockAsset(asset);
                    subscription.setCreatedAt(now);
                }
                subscription.setActive(true);
                subscription.setActivatedAt(now);
                subscription.setBaselineCompletedAt(null);
                needsBaseline = true;
            }
        } else if (subscription != null && subscription.isActive()) {
            subscription.setActive(false);
        }

        if (subscription != null) {
            subscription.setUpdatedAt(now);
            subscription = subscriptionRepository.save(subscription);
        }

        if (following && needsBaseline && subscription != null) {
            try {
                refreshAsset(asset);
                subscription.setBaselineCompletedAt(Instant.now());
                subscription.setUpdatedAt(Instant.now());
                subscriptionRepository.save(subscription);
            } catch (RuntimeException exception) {
                log.warn("Insider baseline for {} remains pending after {}.",
                        asset.getTickerSymbol(), exception.getClass().getSimpleName());
            }
        }
        return stateFor(user, asset);
    }

    public HistoryResponse getHistory(User user, String symbol) {
        StockAsset asset = requireEligibleStock(symbol);
        return historyResponse(user, asset, RefreshStatus.CACHE);
    }

    public HistoryResponse refreshHistory(User user, String symbol) {
        StockAsset asset = requireEligibleStock(symbol);
        InsiderActivityRefreshState stateBefore =
                refreshStateRepository.findById(asset.getId()).orElse(null);
        RefreshStatus refreshStatus;
        try {
            refreshAsset(asset);
            refreshStatus = RefreshStatus.REFRESHED;
        } catch (RuntimeException exception) {
            if (stateBefore == null || stateBefore.getLastSuccessAt() == null) {
                throw exception;
            }
            refreshStatus = RefreshStatus.STALE;
        }
        return historyResponse(user, asset, refreshStatus);
    }

    private HistoryResponse historyResponse(
            User user,
            StockAsset asset,
            RefreshStatus refreshStatus) {
        LocalDate windowStart = todayUtc().minusDays(historyDays - 1L);
        List<InsiderTrade> storedTrades = tradeRepository
                .findByStockAssetAndTransactionDateGreaterThanEqualOrderByFilingDateDescTransactionDateDescIdDesc(
                        asset, windowStart);
        Map<Long, Long> deliveryIds = ownedDeliveryIds(user, storedTrades);
        List<TradeView> trades = storedTrades.stream()
                .map(trade -> toTradeView(trade, deliveryIds.get(trade.getId())))
                .toList();
        ActivityState activityState = stateFor(user, asset);
        Instant cachedAt = refreshStateRepository.findById(asset.getId())
                .map(InsiderActivityRefreshState::getLastSuccessAt)
                .orElse(null);
        return new HistoryResponse(
                activityState.eligible(),
                activityState.following(),
                activityState.baselinePending(),
                activityState.followedStocks(),
                activityState.maximumFollowedStocks(),
                historyDays,
                windowStart,
                todayUtc(),
                refreshStatus,
                cachedAt,
                trades,
                "Each check adds up to 10 recent filings to your chosen history period. "
                        + "API Ninjas provides filing dates, not trade dates, on this plan. Returns "
                        + "compare the reported price with the latest completed daily close.",
                "Alerts cover new filings found after you start following. Checks can miss "
                        + "activity if more than 10 filings arrive between checks.");
    }

    public void pollFollowedActivity() {
        if (!enabled || subscriptionRepository.countByActiveTrue() == 0) {
            return;
        }
        Map<Long, StockAsset> assets = new LinkedHashMap<>();
        subscriptionRepository.findByActiveTrueOrderByStockAsset_TickerSymbolAsc()
                .forEach(subscription -> assets.putIfAbsent(
                        subscription.getStockAsset().getId(), subscription.getStockAsset()));
        log.info("Insider activity check started for {} followed stock(s).", assets.size());
        int successfulChecks = 0;
        int failedChecks = 0;
        for (StockAsset asset : assets.values()) {
            try {
                marketDataService.syncCandles(asset.getTickerSymbol(), "1d", null);
                refreshAsset(asset);
                successfulChecks++;
            } catch (RuntimeException exception) {
                failedChecks++;
                log.warn("Daily insider activity check for {} failed after {}.",
                        asset.getTickerSymbol(), exception.getClass().getSimpleName());
            }
        }
        log.info("Insider activity check completed: {} stock(s) checked successfully and {} failed.",
                successfulChecks, failedChecks);
    }

    public boolean pollScheduledActivity(long stockAssetId, String expectedTickerSymbol) {
        if (!enabled) {
            return false;
        }
        StockAsset asset = stockAssetRepository.findById(stockAssetId).orElse(null);
        if (asset == null
                || !asset.getTickerSymbol().equalsIgnoreCase(expectedTickerSymbol)
                || subscriptionRepository.findByStockAssetAndActiveTrue(asset).isEmpty()
                && (customAlertTargets == null || !customAlertTargets.needs(asset.getId(), "INSIDER"))) {
            return false;
        }

        log.info("Insider activity check started for {}.", asset.getTickerSymbol());
        MarketDataService.CandleSyncResult priceRefresh = marketDataService.syncCandles(asset.getTickerSymbol(), "1d", null);
        if (priceRefresh != null && !priceRefresh.successful()) {
            // Disclosures are independent of price enrichment. Keep delivering them,
            // but do not imply that the failed price refresh succeeded.
            log.warn("Insider activity price refresh unavailable for {}; continuing disclosure check: {}",
                    asset.getTickerSymbol(), priceRefresh.failureMessage());
        }
        refreshAsset(asset);
        log.info("Insider activity check completed for {}.", asset.getTickerSymbol());
        return true;
    }

    @Transactional(readOnly = true)
    public List<FollowedStockView> getFollowedStocks(User user) {
        return subscriptionRepository.findByUserAndActiveTrueOrderByStockAsset_TickerSymbolAsc(user)
                .stream()
                .map(subscription -> new FollowedStockView(
                        subscription.getStockAsset().getTickerSymbol(),
                        subscription.getStockAsset().getCompanyName(),
                        subscription.getBaselineCompletedAt() == null))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<DashboardActivityView> getLatestDashboardActivity(User user, int limit) {
        LocalDate earliest = todayUtc().minusDays(historyDays - 1L);
        return deliveryRepository.findLatestUnreadForUser(
                        user,
                        earliest,
                        PageRequest.of(0, Math.max(1, Math.min(limit, 50))))
                .stream()
                .map(this::toDashboardView)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<DashboardActivityView> getAllActivity(User user) {
        Map<String, Optional<Candle>> latestCandles = new LinkedHashMap<>();
        return deliveryRepository.findAllForUser(user)
                .stream()
                .map(delivery -> toArchiveDashboardView(delivery, latestCandles))
                .toList();
    }

    /** The user's notifications with these ids (one archive page), in no particular order. */
    @Transactional(readOnly = true)
    public List<DashboardActivityView> getActivity(User user, java.util.Collection<Long> deliveryIds) {
        if (deliveryIds.isEmpty()) return List.of();
        Map<String, Optional<Candle>> latestCandles = new LinkedHashMap<>();
        return deliveryRepository.findAllForUserByIdIn(user, deliveryIds)
                .stream()
                .map(delivery -> toArchiveDashboardView(delivery, latestCandles))
                .toList();
    }

    @Transactional
    public void markActivityRead(User user, Long deliveryId) {
        InsiderTradeDelivery delivery = deliveryRepository
                .findOwnedByIdAndUser(deliveryId, user)
                .orElseThrow(() -> new IllegalArgumentException("Activity notification not found."));
        delivery.markRead(Instant.now());
    }

    @Transactional(readOnly = true)
    public long unreadActivityCount(User user) {
        LocalDate earliest = todayUtc().minusDays(historyDays - 1L);
        return deliveryRepository.countUnreadForUser(user, earliest);
    }

    @Transactional
    public int markAllActivityRead(User user) {
        return deliveryRepository.markAllUnreadForUser(user, Instant.now());
    }

    /**
     * Stores what the provider reports and tells the stock's followers about it, whoever caused the check: someone
     * starting to follow the stock must not use up the filings the others are waiting for. Their own follow has no
     * baseline yet, so they are not told about what was already there.
     */
    private void refreshAsset(StockAsset asset) {
        synchronized (assetLocks[Math.floorMod(asset.getId().hashCode(), assetLocks.length)]) {
            updateRefreshAttempt(asset.getId(), null);
            try {
                LocalDate earliest = todayUtc().minusDays(historyDays - 1L);
                List<InsiderTrade> reported = new ArrayList<>();
                for (ProviderTrade providerTrade : provider.fetchTickerTrades(asset.getTickerSymbol())) {
                    if (!asset.getTickerSymbol().equalsIgnoreCase(providerTrade.ticker())
                            || providerTrade.transactionDate().isBefore(earliest)
                            || providerTrade.transactionDate().isAfter(todayUtc())) {
                        continue;
                    }
                    org.example.stockwatch247.service.JobLeaseGuard.requireOwnership();
                    reported.add(storeTrade(asset, providerTrade));
                }
                updateRefreshSuccess(asset.getId());
                createFollowerDeliveries(asset, reported);
                completePendingBaselines(asset);
            } catch (RuntimeException exception) {
                updateRefreshAttempt(asset.getId(), exception.getClass().getSimpleName());
                throw exception;
            }
        }
    }

    private InsiderTrade storeTrade(StockAsset asset, ProviderTrade source) {
        String fingerprint = fingerprint(source);
        InsiderTrade trade = tradeRepository
                .findByProviderAndProviderFingerprint(provider.providerName(), fingerprint)
                .orElse(null);
        Instant now = Instant.now();
        if (trade == null) {
            trade = new InsiderTrade();
            trade.setStockAsset(asset);
            trade.setProvider(provider.providerName());
            trade.setProviderFingerprint(fingerprint);
            trade.setFirstSeenAt(now);
        }
        trade.setTickerSymbol(source.ticker());
        trade.setInsiderName(source.insiderName());
        trade.setOwnerRole(source.ownerRole());
        trade.setTransactionType(source.transactionType());
        trade.setTransactionCode(source.transactionCode());
        trade.setTransactionDate(source.transactionDate());
        trade.setFilingDate(source.filingDate());
        trade.setShares(source.shares());
        trade.setTransactionPrice(source.transactionPrice());
        trade.setSecuritiesOwned(source.securitiesOwned());
        trade.setSecurityName(source.securityName());
        trade.setSourceUrl(source.sourceUrl());
        trade.setLastSeenAt(now);
        try {
            return tradeRepository.save(trade);
        } catch (DataIntegrityViolationException race) {
            return tradeRepository
                    .findByProviderAndProviderFingerprint(provider.providerName(), fingerprint)
                    .orElseThrow(() -> race);
        }
    }

    /** How long after it was first seen a filing is still announced, when the check that found it could not do it. */
    private static final java.time.Duration ANNOUNCE_WITHIN = java.time.Duration.ofDays(7);

    /**
     * Announces each filing first seen after a follower's baseline, once per follower. Going by when it was first seen,
     * not by whether this check stored it, also covers a check that stopped between storing and announcing.
     */
    private void createFollowerDeliveries(StockAsset asset, List<InsiderTrade> reported) {
        Instant oldest = Instant.now().minus(ANNOUNCE_WITHIN);
        List<InsiderTrade> recent = reported.stream()
                .filter(trade -> trade.getFirstSeenAt() != null && !trade.getFirstSeenAt().isBefore(oldest)).toList();
        if (recent.isEmpty()) return;
        List<InsiderTradeSubscription> followers = subscriptionRepository.findByStockAssetAndActiveTrue(asset);
        for (InsiderTrade trade : recent) announce(trade, followers);
    }

    private void announce(InsiderTrade trade, List<InsiderTradeSubscription> followers) {
        for (InsiderTradeSubscription subscription : followers) {
            if (subscription.getBaselineCompletedAt() == null
                    || trade.getFirstSeenAt().isBefore(subscription.getBaselineCompletedAt())
                    || deliveryRepository.existsBySubscriptionAndTrade(subscription, trade)) {
                continue;
            }
            InsiderTradeDelivery delivery = new InsiderTradeDelivery();
            delivery.setSubscription(subscription);
            delivery.setTrade(trade);
            delivery.setStatus(InsiderDeliveryStatus.PENDING);
            delivery.setCreatedAt(Instant.now());
            delivery.setUpdatedAt(Instant.now());
            try {
                delivery = deliveryRepository.save(delivery);
            } catch (DataIntegrityViolationException race) {
                continue;
            }
            if (notificationService.deliversActivityAlerts()) {
                try {
                    org.example.stockwatch247.service.JobLeaseGuard.requireOwnership();
                    notificationService.sendInsiderTradeEmail(delivery);
                    delivery.setStatus(InsiderDeliveryStatus.SENT);
                    delivery.setSentAt(Instant.now());
                } catch (RuntimeException exception) {
                    delivery.setStatus(InsiderDeliveryStatus.FAILED);
                    delivery.setLastError(exception.getClass().getSimpleName());
                }
                delivery.setUpdatedAt(Instant.now());
                deliveryRepository.save(delivery);
            }
        }
    }

    private void completePendingBaselines(StockAsset asset) {
        Instant now = Instant.now();
        for (InsiderTradeSubscription subscription
                : subscriptionRepository.findByStockAssetAndActiveTrue(asset)) {
            if (subscription.getBaselineCompletedAt() == null) {
                subscription.setBaselineCompletedAt(now);
                subscription.setUpdatedAt(now);
                subscriptionRepository.save(subscription);
            }
        }
    }

    private ActivityState stateFor(User user, StockAsset asset) {
        InsiderTradeSubscription subscription = subscriptionRepository
                .findByUserAndStockAsset(user, asset)
                .orElse(null);
        boolean following = subscription != null && subscription.isActive();
        return new ActivityState(
                true,
                following,
                following && subscription.getBaselineCompletedAt() == null,
                subscriptionRepository.countByUserAndActiveTrue(user),
                maximumFollows,
                historyDays);
    }

    private StockAsset requireEligibleStock(String symbol) {
        if (!enabled) {
            throw new org.example.stockwatch247.service.ConflictException("Insider activity tracking is disabled.");
        }
        String normalized = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        StockAsset asset = stockAssetRepository.findByTickerSymbolIgnoreCase(normalized)
                .orElseThrow(() -> new IllegalArgumentException("Unknown stock."));
        if (asset.getInstrumentType() != InstrumentType.EQUITY) {
            throw new IllegalArgumentException("Insider activity is only available for stocks.");
        }
        return asset;
    }

    private Map<Long, Long> ownedDeliveryIds(User user, List<InsiderTrade> trades) {
        if (trades.isEmpty()) {
            return Map.of();
        }
        return deliveryRepository.findOwnedByTradeIds(
                        user,
                        trades.stream().map(InsiderTrade::getId).toList())
                .stream()
                .collect(java.util.stream.Collectors.toMap(
                        delivery -> delivery.getTrade().getId(),
                        InsiderTradeDelivery::getId,
                        (first, ignored) -> first));
    }

    private TradeView toTradeView(InsiderTrade trade) {
        return toTradeView(trade, null);
    }

    private TradeView toTradeView(InsiderTrade trade, Long notificationId) {
        ReturnSnapshot snapshot = calculateReturn(trade);
        BigDecimal transactionValue = trade.getShares() != null && trade.getTransactionPrice() != null
                ? trade.getShares().multiply(trade.getTransactionPrice())
                : null;
        return new TradeView(
                trade.getId(),
                notificationId,
                trade.getTickerSymbol(),
                trade.getInsiderName(),
                trade.getOwnerRole(),
                trade.getTransactionType().name(),
                trade.getTransactionType().getLabel(),
                trade.getTransactionDate(),
                trade.getFilingDate(),
                trade.getShares(),
                trade.getTransactionPrice(),
                transactionValue,
                trade.getSecuritiesOwned(),
                trade.getSecurityName(),
                snapshot.returnPercent(),
                snapshot.latestClose(),
                snapshot.asOf(),
                trade.getSourceUrl());
    }

    private DashboardActivityView toDashboardView(InsiderTradeDelivery delivery) {
        TradeView trade = toTradeView(delivery.getTrade());
        return new DashboardActivityView(
                delivery.getId(),
                trade.ticker(),
                delivery.getTrade().getStockAsset().getCompanyName(),
                trade.insiderName(),
                trade.ownerRole(),
                trade.transactionType(),
                trade.transactionTypeLabel(),
                trade.transactionDate(),
                trade.filingDate(),
                trade.shares(),
                trade.transactionPrice(),
                trade.transactionValue(),
                trade.returnPercent(),
                trade.returnAsOf(),
                delivery.getCreatedAt(),
                deliveryStatusLabel(delivery.getStatus()),
                trade.sourceUrl(),
                delivery.getReadAt());
    }

    private DashboardActivityView toArchiveDashboardView(
            InsiderTradeDelivery delivery,
            Map<String, Optional<Candle>> latestCandles) {
        InsiderTrade trade = delivery.getTrade();
        ReturnSnapshot snapshot = calculateReturn(
                trade,
                latestCandles.computeIfAbsent(
                        trade.getTickerSymbol(),
                        this::latestCompletedCandle).orElse(null));
        BigDecimal transactionValue = trade.getShares() != null && trade.getTransactionPrice() != null
                ? trade.getShares().multiply(trade.getTransactionPrice())
                : null;
        return new DashboardActivityView(
                delivery.getId(),
                trade.getTickerSymbol(),
                trade.getStockAsset().getCompanyName(),
                trade.getInsiderName(),
                trade.getOwnerRole(),
                trade.getTransactionType().name(),
                trade.getTransactionType().getLabel(),
                trade.getTransactionDate(),
                trade.getFilingDate(),
                trade.getShares(),
                trade.getTransactionPrice(),
                transactionValue,
                snapshot.returnPercent(),
                snapshot.asOf(),
                delivery.getCreatedAt(),
                deliveryStatusLabel(delivery.getStatus()),
                trade.getSourceUrl(),
                delivery.getReadAt());
    }

    private ReturnSnapshot calculateReturn(InsiderTrade trade) {
        return calculateReturn(trade, latestCompletedCandle(trade.getTickerSymbol()).orElse(null));
    }

    /** The first completed daily close after the filing became public. */
    private Candle firstCompletedCloseAfter(String symbol, LocalDate filingDate) {
        long afterFilingDay = filingDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond() - 1;
        return candleRepository.findBySymbolAndTimeIntervalAndTimestampGreaterThanAndTimestampLessThanOrderByTimestampAsc(
                        symbol, "1d", afterFilingDay, Long.MAX_VALUE, PageRequest.of(0, 5))
                .stream()
                .filter(candle -> candle.getClosePrice() != null && candle.getClosePrice() > 0)
                .filter(candle -> candleCompletionService.isComplete(candle.getTimestamp(), TimeInterval.DAILY))
                .findFirst()
                .orElse(null);
    }

    private Optional<Candle> latestCompletedCandle(String symbol) {
        return candleRepository
                .findBySymbolAndTimeIntervalOrderByTimestampDesc(
                        symbol, "1d", PageRequest.of(0, 10))
                .stream()
                .filter(candle -> candle.getClosePrice() != null && candle.getClosePrice() > 0)
                .filter(candle -> candleCompletionService.isComplete(
                        candle.getTimestamp(), TimeInterval.DAILY))
                .findFirst();
    }

    /**
     * Followers can act only once the filing is public, so the return is measured from the first
     * completed close after the filing date rather than from the insider's own transaction price.
     */
    private ReturnSnapshot calculateReturn(InsiderTrade trade, Candle latest) {
        if (latest == null || trade.getFilingDate() == null) {
            return ReturnSnapshot.unavailable();
        }
        Candle entry = firstCompletedCloseAfter(trade.getTickerSymbol(), trade.getFilingDate());
        if (entry == null || latest.getTimestamp() < entry.getTimestamp()) {
            return ReturnSnapshot.unavailable();
        }
        LocalDate asOf = Instant.ofEpochSecond(latest.getTimestamp())
                .atZone(ZoneOffset.UTC)
                .toLocalDate();
        BigDecimal price = BigDecimal.valueOf(entry.getClosePrice());
        BigDecimal latestClose = BigDecimal.valueOf(latest.getClosePrice());
        BigDecimal rawReturn = latestClose.subtract(price)
                .divide(price, 8, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
        if (trade.getTransactionType() == InsiderTradeType.SALE) {
            rawReturn = rawReturn.negate();
        }
        return new ReturnSnapshot(rawReturn.setScale(2, RoundingMode.HALF_UP), latestClose, asOf);
    }

    private void updateRefreshAttempt(long assetId, String error) {
        InsiderActivityRefreshState state = refreshStateRepository.findById(assetId)
                .orElseGet(InsiderActivityRefreshState::new);
        state.setStockAssetId(assetId);
        state.setLastAttemptAt(Instant.now());
        state.setLastError(error);
        refreshStateRepository.save(state);
    }

    private void updateRefreshSuccess(long assetId) {
        InsiderActivityRefreshState state = refreshStateRepository.findById(assetId)
                .orElseGet(InsiderActivityRefreshState::new);
        state.setStockAssetId(assetId);
        state.setLastAttemptAt(Instant.now());
        state.setLastSuccessAt(Instant.now());
        state.setLastError(null);
        refreshStateRepository.save(state);
    }

    private String fingerprint(ProviderTrade trade) {
        String identity = String.join("|",
                trade.ticker(),
                trade.insiderName().toUpperCase(Locale.ROOT),
                trade.transactionCode(),
                trade.transactionDate().toString(),
                trade.filingDate().toString(),
                trade.shares() == null ? "" : trade.shares().toPlainString(),
                trade.transactionPrice() == null ? "" : trade.transactionPrice().toPlainString(),
                trade.sourceUrl() == null ? "" : trade.sourceUrl());
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    private String deliveryStatusLabel(InsiderDeliveryStatus status) {
        return switch (status) {
            case PENDING -> "Email queued";
            case SENT -> "Email sent";
            case FAILED -> "Email delivery issue";
            case CANCELLED -> "Email cancelled";
        };
    }

    private LocalDate todayUtc() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private record ReturnSnapshot(BigDecimal returnPercent, BigDecimal latestClose, LocalDate asOf) {
        private static ReturnSnapshot unavailable() {
            return new ReturnSnapshot(null, null, null);
        }
    }

    public enum RefreshStatus {
        CACHE,
        REFRESHED,
        STALE
    }

    public record ActivityState(
            boolean eligible,
            boolean following,
            boolean baselinePending,
            long followedStocks,
            int maximumFollowedStocks,
            int historyDays) {
    }

    public record HistoryResponse(
            boolean eligible,
            boolean following,
            boolean baselinePending,
            long followedStocks,
            int maximumFollowedStocks,
            int historyDays,
            LocalDate windowStart,
            LocalDate windowEnd,
            RefreshStatus refreshStatus,
            Instant cachedAt,
            List<TradeView> trades,
            String returnMethodology,
            String alertBaselineNotice) {
    }

    public record TradeView(
            long id,
            Long notificationId,
            String ticker,
            String insiderName,
            String ownerRole,
            String transactionType,
            String transactionTypeLabel,
            LocalDate transactionDate,
            LocalDate filingDate,
            BigDecimal shares,
            BigDecimal transactionPrice,
            BigDecimal transactionValue,
            BigDecimal securitiesOwned,
            String securityName,
            BigDecimal returnPercent,
            BigDecimal latestCompletedClose,
            LocalDate returnAsOf,
            String sourceUrl) {
    }

    public record FollowedStockView(String symbol, String companyName, boolean baselinePending) {
    }

    public record DashboardActivityView(
            long id,
            String symbol,
            String companyName,
            String insiderName,
            String ownerRole,
            String transactionType,
            String transactionTypeLabel,
            LocalDate transactionDate,
            LocalDate filingDate,
            BigDecimal shares,
            BigDecimal transactionPrice,
            BigDecimal transactionValue,
            BigDecimal returnPercent,
            LocalDate returnAsOf,
            Instant detectedAt,
            String deliveryStatus,
            String sourceUrl,
            Instant readAt) {
        public boolean hasBeenRead() {
            return readAt != null;
        }
    }
}
