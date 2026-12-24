package org.example.stockwatch247.service;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.market.MarketIndexCatalog;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.MarketDataProvider;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Service
public class MarketDataService {

    private static final Logger log = LoggerFactory.getLogger(MarketDataService.class);
    private static final long FAILED_SYNC_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30L);
    static final String PUBLIC_FAILURE_MESSAGE = "Market data is temporarily unavailable. Try again in a few minutes.";
    private static final int ADAPTIVE_OUTPUT_SIZE = -1;
    /** How long a chart's first page waits for a provider when stored candles can be shown instead. */
    private static final long INTERACTIVE_REFRESH_WAIT_MILLIS = 8_000L;
    private final java.util.concurrent.ExecutorService interactiveRefreshes = new java.util.concurrent.ThreadPoolExecutor(
            2, 4, 60, TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(64),
            Thread.ofPlatform().daemon(true).name("candle-refresh-", 0).factory(),
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    private final CandleRepository candleRepository;
    private final StockAssetRepository stockAssetRepository;
    private final TwelveDataService twelveDataService;
    private final YahooFinanceService yahooFinanceService;
    private final long intradayCooldownSeconds;
    private final long dailyCooldownSeconds;
    private final long higherIntervalCooldownSeconds;
    private final long syncLeaseSeconds;
    private final MarketDataSyncCoordinator syncCoordinator;
    private final MarketDataHistoryStateStore historyStateStore;
    private final CandleBatchStore candleBatchStore;
    private final ApplicationEventPublisher eventPublisher;
    private final BoundedTtlCache<SyncKey, FailedSync> recentFailedSyncs = new BoundedTtlCache<>(1024, 300);
    private final BoundedTtlCache<SyncKey, Integer> bootstraps = new BoundedTtlCache<>(1024, 86_400);
    @Autowired
    private MarketDataAnalysisState analysisState;
    private CorporateActionService corporateActions;
    private CandleCompletionService candleCompletion;

    @Autowired
    void configureHistoryMaintenance(CorporateActionService corporateActions,
                                     CandleCompletionService candleCompletion) {
        this.corporateActions = corporateActions;
        this.candleCompletion = candleCompletion;
    }

    @Autowired
    public MarketDataService(CandleRepository candleRepository,
                             StockAssetRepository stockAssetRepository,
                             TwelveDataService twelveDataService,
                             YahooFinanceService yahooFinanceService,
                             MarketDataSyncCoordinator syncCoordinator,
                             MarketDataHistoryStateStore historyStateStore,
                             CandleBatchStore candleBatchStore,
                             ApplicationEventPublisher eventPublisher,
                             MarketDataProviderRequestBudget providerRequestBudget,
                             @Value("${market-data.refresh-cooldown.intraday-seconds:60}") long intradayCooldownSeconds,
                             @Value("${market-data.refresh-cooldown.daily-seconds:600}") long dailyCooldownSeconds,
                             @Value("${market-data.refresh-cooldown.higher-interval-seconds:3600}") long higherIntervalCooldownSeconds,
                             @Value("${market-data.sync-lease-seconds:180}") long syncLeaseSeconds) {
        this.candleRepository = candleRepository;
        this.stockAssetRepository = stockAssetRepository;
        this.twelveDataService = twelveDataService;
        this.yahooFinanceService = yahooFinanceService;
        this.syncCoordinator = syncCoordinator;
        this.historyStateStore = historyStateStore;
        this.candleBatchStore = candleBatchStore;
        this.eventPublisher = eventPublisher;
        this.intradayCooldownSeconds = Math.max(0L, intradayCooldownSeconds);
        this.dailyCooldownSeconds = Math.max(0L, dailyCooldownSeconds);
        this.higherIntervalCooldownSeconds = Math.max(0L, higherIntervalCooldownSeconds);
        this.syncLeaseSeconds = Math.max(1L, syncLeaseSeconds);
    }

    /** Test/backward-compatible constructor; production uses the batched store above. */
    MarketDataService(CandleRepository candleRepository,
                      StockAssetRepository stockAssetRepository,
                      TwelveDataService twelveDataService,
                      YahooFinanceService yahooFinanceService,
                      MarketDataSyncCoordinator syncCoordinator,
                      MarketDataHistoryStateStore historyStateStore,
                      long intradayCooldownSeconds,
                      long dailyCooldownSeconds,
                      long higherIntervalCooldownSeconds,
                      long syncLeaseSeconds) {
        this(candleRepository, stockAssetRepository, twelveDataService, yahooFinanceService,
                syncCoordinator, historyStateStore, null, null, null, intradayCooldownSeconds, dailyCooldownSeconds,
                higherIntervalCooldownSeconds, syncLeaseSeconds);
    }

    MarketDataService(CandleRepository candleRepository,
                      StockAssetRepository stockAssetRepository,
                      TwelveDataService twelveDataService,
                      YahooFinanceService yahooFinanceService,
                      MarketDataSyncCoordinator syncCoordinator,
                      MarketDataHistoryStateStore historyStateStore,
                      MarketDataProviderRequestBudget providerRequestBudget,
                      long intradayCooldownSeconds,
                      long dailyCooldownSeconds,
                      long higherIntervalCooldownSeconds,
                      long syncLeaseSeconds) {
        this(candleRepository, stockAssetRepository, twelveDataService, yahooFinanceService,
                syncCoordinator, historyStateStore, null, null, providerRequestBudget,
                intradayCooldownSeconds, dailyCooldownSeconds, higherIntervalCooldownSeconds, syncLeaseSeconds);
    }

    public CandleSyncResult syncCandles(String rawSymbol, String interval, Long beforeTimestamp) {
        return syncCandles(rawSymbol, interval, beforeTimestamp, false);
    }

    public CandleSyncResult syncCandles(String rawSymbol, String interval, Long beforeTimestamp, boolean forceRefresh) {
        return syncCandles(rawSymbol, interval, beforeTimestamp, forceRefresh, ADAPTIVE_OUTPUT_SIZE, false);
    }

    /**
     * Bars to ask a provider for in a normal refresh: a full first page while the cache holds less than
     * one, otherwise only the periods since the newest stored bar plus a few overlapping ones, which
     * still reveal revised or split-adjusted bars.
     */
    int refreshOutputSize(String symbol, String interval) {
        if (candleRepository.countBySymbolAndTimeInterval(symbol, interval) < 1_000) return 1_000;
        List<Candle> newest = candleRepository.findBySymbolAndTimeIntervalOrderByTimestampDesc(
                symbol, interval, PageRequest.of(0, 1));
        if (newest.isEmpty() || newest.getFirst().getTimestamp() == null) return 1_000;
        long since = expectedPeriodsBetween(interval, newest.getFirst().getTimestamp(), java.time.Instant.now().getEpochSecond());
        return (int) Math.min(1_000, Math.max(10, since + 5));
    }

    /**
     * Bootstraps only enough history to warm the selected analysis profile. Once that
     * history exists, normal refreshes ask providers for a small latest-candle delta.
     */
    public CandleSyncResult syncCandlesForAnalysis(String rawSymbol,
                                                   String rawInterval,
                                                   int requiredCandles) {
        CheckTimings.count("candle syncs");
        try (var stage = CheckTimings.enter("candle download")) {
            DownloadWait wait = DOWNLOAD_WAIT.get();
            if (wait == null) return syncAnalysisCandles(rawSymbol, rawInterval, requiredCandles);
            var download = download(rawSymbol, rawInterval, requiredCandles);
            long started = System.nanoTime();
            try {
                return download.get(Math.max(0, wait.remainingNanos), TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException slow) {
                log.info("Candle download for {} {} still running after the check's wait; it continues in the background",
                        rawSymbol, rawInterval);
                return new CandleSyncResult(CandleSource.DOWNLOAD_CONTINUES, 0, null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new CandleSyncResult(CandleSource.DOWNLOAD_CONTINUES, 0, null);
            } catch (java.util.concurrent.ExecutionException failed) {
                if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failed.getCause() instanceof Error error) throw error;
                throw new IllegalStateException("Candle refresh failed.", failed.getCause());
            } finally {
                wait.remainingNanos -= System.nanoTime() - started;
            }
        }
    }

    /**
     * Downloads ahead of the check that will read the candles (the scheduled checks' prefetch lane), and waits for
     * the download to finish. A check asking for the same candles meanwhile waits for this download instead of
     * starting another.
     */
    public CandleSyncResult prefetchForAnalysis(String rawSymbol, String rawInterval, int requiredCandles) {
        try {
            return download(rawSymbol, rawInterval, requiredCandles).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new CandleSyncResult(CandleSource.DOWNLOAD_CONTINUES, 0, null);
        } catch (java.util.concurrent.ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failed.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("Candle refresh failed.", failed.getCause());
        }
    }

    /**
     * Within a scheduled check: every candle download together waits for the providers for at most {@code limit}.
     * A download still running then continues in the background and stores its candles; the caller is told
     * {@link CandleSource#DOWNLOAD_CONTINUES} and decides whether the candles already stored will do.
     */
    public static DownloadWait waitForDownloadsAtMost(java.time.Duration limit) {
        DownloadWait wait = new DownloadWait(limit.toNanos(), DOWNLOAD_WAIT.get());
        DOWNLOAD_WAIT.set(wait);
        return wait;
    }

    private static final ThreadLocal<DownloadWait> DOWNLOAD_WAIT = new ThreadLocal<>();

    public static final class DownloadWait implements AutoCloseable {
        private long remainingNanos;
        private final DownloadWait previous;

        private DownloadWait(long remainingNanos, DownloadWait previous) {
            this.remainingNanos = remainingNanos;
            this.previous = previous;
        }

        @Override public void close() {
            if (previous == null) DOWNLOAD_WAIT.remove(); else DOWNLOAD_WAIT.set(previous);
        }
    }

    /** Downloads of checks and of the prefetch lane, one per series at a time; finished ones leave {@link #inFlight}. */
    private final java.util.concurrent.ExecutorService analysisDownloads = java.util.concurrent.Executors.newFixedThreadPool(4,
            Thread.ofPlatform().daemon(true).name("analysis-download-", 0).factory());
    private final java.util.concurrent.ConcurrentMap<SyncKey, java.util.concurrent.CompletableFuture<CandleSyncResult>> inFlight =
            new java.util.concurrent.ConcurrentHashMap<>();

    private java.util.concurrent.Future<CandleSyncResult> download(String rawSymbol, String rawInterval, int requiredCandles) {
        SyncKey key = new SyncKey(SecurityInputValidator.requireMarketSymbol(rawSymbol), SecurityInputValidator.requireInterval(rawInterval));
        var mine = new java.util.concurrent.CompletableFuture<CandleSyncResult>();
        var running = inFlight.putIfAbsent(key, mine);
        if (running != null) return running;
        boolean background = MarketDataProviderRequestBudget.isBackground();
        try {
            analysisDownloads.execute(() -> {
                try (var priority = background ? MarketDataProviderRequestBudget.background() : null) {
                    mine.complete(syncAnalysisCandles(rawSymbol, rawInterval, requiredCandles));
                } catch (Throwable failure) {
                    mine.completeExceptionally(failure);
                } finally {
                    inFlight.remove(key, mine);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            inFlight.remove(key, mine);
            mine.completeExceptionally(stopping);
        }
        return mine;
    }

    private CandleSyncResult syncAnalysisCandles(String rawSymbol, String rawInterval, int requiredCandles) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        String interval = SecurityInputValidator.requireInterval(rawInterval);
        int required = Math.max(2, Math.min(1_000, requiredCandles));
        long cached = candleRepository.countBySymbolAndTimeInterval(symbol, interval);
        Integer attempted = bootstraps.get(new SyncKey(symbol, interval), java.time.Instant.now().getEpochSecond());
        boolean covered = attempted != null && attempted >= required;
        if (!covered && cached > 0 && cached < required && analysisState != null)
            covered = analysisState.recentlyBootstrapped(symbol, interval, required);
        boolean bootstrapRequired = cached == 0 || cached < required && !covered;
        int outputSize = bootstrapRequired ? required : 10;
        if (!bootstrapRequired) {
            // A fixed ten-bar delta cannot repair an outage or an interior hole.
            int needed = barsNeededToCloseGaps(symbol, interval, required);
            // A hole the providers cannot fill is retried at most once a day, not on every run.
            if (needed > outputSize && (attempted == null || attempted < needed)) {
                outputSize = Math.min(1_000, needed);
                bootstrapRequired = true;
            }
        }
        return syncCandles(symbol, interval, null, false, outputSize, bootstrapRequired);
    }

    /**
     * Bars to request so the newest {@code required} periods are contiguous: everything since the
     * newest stored bar, or the whole window when expected trading periods are missing inside it.
     * Weekends are not trading periods; up to two missing weekdays in a row are treated as holidays.
     */
    int barsNeededToCloseGaps(String symbol, String interval, int required) {
        List<Candle> newest = candleRepository.findBySymbolAndTimeIntervalOrderByTimestampDesc(
                symbol, interval, PageRequest.of(0, Math.max(2, required)));
        if (newest.isEmpty()) return 10;
        long now = java.time.Instant.now().getEpochSecond();
        long sinceNewest = expectedPeriodsBetween(interval, newest.getFirst().getTimestamp(), now);
        int needed = (int) Math.min(1_000, sinceNewest + 5);
        // Intraday sessions have overnight and weekend breaks, so only calendar series are checked for holes.
        if (!java.util.Set.of("1d", "1wk", "1mo").contains(interval)) return needed;
        for (int index = 0; index + 1 < newest.size(); index++) {
            long gap = expectedPeriodsBetween(interval, newest.get(index + 1).getTimestamp(),
                    newest.get(index).getTimestamp());
            if (gap > 3) {
                needed = Math.max(needed, required);
                break;
            }
        }
        return needed;
    }

    /**
     * Trading periods strictly after {@code from} and up to {@code to} (weekdays for daily bars). Intraday bars are
     * counted around the clock: asking for a few too many costs nothing, one too few leaves a hole nothing fills.
     */
    static long expectedPeriodsBetween(String interval, long from, long to) {
        if (to <= from) return 0;
        java.time.LocalDate start = java.time.Instant.ofEpochSecond(from).atZone(java.time.ZoneOffset.UTC).toLocalDate();
        java.time.LocalDate end = java.time.Instant.ofEpochSecond(to).atZone(java.time.ZoneOffset.UTC).toLocalDate();
        return switch (interval) {
            case "1wk" -> java.time.temporal.ChronoUnit.WEEKS.between(start, end);
            case "1mo" -> java.time.temporal.ChronoUnit.MONTHS.between(start.withDayOfMonth(1), end.withDayOfMonth(1));
            case "1d" -> {
                long weekdays = 0;
                for (java.time.LocalDate day = start.plusDays(1); !day.isAfter(end) && weekdays <= 1_000; day = day.plusDays(1)) {
                    if (day.getDayOfWeek().getValue() <= 5) weekdays++;
                }
                yield weekdays;
            }
            default -> (to - from) / intradaySeconds(interval);
        };
    }

    private static long intradaySeconds(String interval) {
        return switch (interval) {
            case "1min" -> 60L;
            case "5min" -> 300L;
            case "15min" -> 900L;
            case "30min" -> 1_800L;
            default -> 3_600L;
        };
    }

    private long completedBefore(String interval, List<MarketDataBar> bars) {
        if (candleCompletion != null && java.util.Set.of("1d", "1wk", "1mo").contains(interval)) {
            org.example.stockwatch247.model.enums.TimeInterval timeInterval = switch (interval) {
                case "1wk" -> org.example.stockwatch247.model.enums.TimeInterval.WEEKLY;
                case "1mo" -> org.example.stockwatch247.model.enums.TimeInterval.MONTHLY;
                default -> org.example.stockwatch247.model.enums.TimeInterval.DAILY;
            };
            return candleCompletion.firstIncompleteCandleTimestamp(timeInterval);
        }
        // Without a calendar, the newest bar may still be forming.
        return bars.stream().mapToLong(MarketDataBar::timestamp).max().orElse(Long.MAX_VALUE);
    }

    private CandleSyncResult syncCandles(String rawSymbol,
                                         String interval,
                                         Long beforeTimestamp,
                                         boolean forceRefresh,
                                         int requestedOutputSize,
                                         boolean bootstrapRequired) {
        long syncStarted = System.nanoTime();
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        interval = SecurityInputValidator.requireInterval(interval);
        boolean adaptiveSize = requestedOutputSize == ADAPTIVE_OUTPUT_SIZE;
        int outputSize = adaptiveSize ? 1_000 : Math.max(1, Math.min(1_000, requestedOutputSize));
        SyncKey syncKey = new SyncKey(symbol, interval);

        if (!forceRefresh) {
            CandleSyncResult recentFailure = recentFailedSync(syncKey);
            if (recentFailure != null) {
                return recentFailure;
            }
        }

        // Older chart scrolling reads from the database cache. The normal refresh keeps
        // the most recent page current without burning provider calls during pagination.
        if (beforeTimestamp != null) {
            return new CandleSyncResult(CandleSource.CACHE, 0, null);
        }

        MarketDataSyncCoordinator.Claim claim = syncCoordinator.tryClaim(
                symbol, interval, bootstrapRequired ? 0L : getProviderCooldownSeconds(interval), syncLeaseSeconds);
        if (!claim.acquired()) {
            String reason = claim.status() == MarketDataSyncCoordinator.ClaimStatus.RECENT_SUCCESS
                    ? "recent successful sync"
                    : "sync already running on another worker";
            log.debug("Reused candle data for " + symbol + " " + interval + " from CACHE (" + reason + ").");
            CandleSource cacheSource = claim.status() == MarketDataSyncCoordinator.ClaimStatus.IN_PROGRESS
                    ? CandleSource.CACHE_REFRESH_IN_PROGRESS
                    : CandleSource.CACHE;
            return new CandleSyncResult(cacheSource, 0, null);
        }

        boolean successful = false;
        try {
                // Sized only once this worker owns the refresh, so cache hits cost no extra queries.
                if (adaptiveSize) outputSize = refreshOutputSize(symbol, interval);
                List<MarketDataBar> bars;
                CandleSource source;
                String twelveDataFailure = null;
                try {
                    String timeframe = toTwelveDataInterval(interval);
                    bars = twelveDataService.getTimeSeries(symbol, timeframe, outputSize);
                    if (bars.isEmpty()) {
                        throw new IllegalStateException("Twelve Data returned no candles.");
                    }
                    source = CandleSource.TWELVE_DATA;
                } catch (Exception e) {
                    twelveDataFailure = failureMessage(e);
                    if (e instanceof MarketDataProviderRequestBudget.BudgetUnavailableException) {
                        log.info("Twelve Data candle sync skipped for {} {}: {} Trying Yahoo Finance.",
                                symbol, interval, twelveDataFailure);
                    } else {
                        log.warn("Twelve Data candle sync unavailable for {} {}: {}. Trying Yahoo Finance.",
                                symbol, interval, twelveDataFailure);
                    }
                    try {
                        bars = yahooFinanceService.getTimeSeries(symbol, interval, outputSize);
                        if (bars.isEmpty()) {
                            throw new IllegalStateException("Yahoo Finance returned no candles.");
                        }
                        source = CandleSource.YAHOO_FINANCE;
                    } catch (Exception yahooFailure) {
                        String failure = "Twelve Data: " + twelveDataFailure
                                + "; Yahoo Finance: " + yahooFailure.getMessage();
                        log.error("Failed syncing candles for {} {} from all providers: {}", symbol, interval, failure);
                        rememberFailedSync(syncKey, failure);
                        return new CandleSyncResult(CandleSource.NONE, 0, failure);
                    }
                }

                ensureAsset(symbol);
                long persistenceStarted = System.nanoTime();
                Persisted persisted = persistChangedCandles(symbol, interval, bars, source, false);
                int persistedCandles = persisted.changed();
                if (bootstrapRequired) {
                    if (analysisState != null) analysisState.record(symbol, interval, outputSize, bars.size());
                    bootstraps.put(syncKey, outputSize, java.time.Instant.now().getEpochSecond());
                    if (bars.size() < outputSize) log.info(
                            "Analysis history is partial: symbol={} interval={} requested={} received={} source={}; using available history and delta refreshes",
                            symbol, interval, outputSize, bars.size(), source);
                }
                long persistenceMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                        System.nanoTime() - persistenceStarted);
                syncCoordinator.markSuccessful(claim);
                recentFailedSyncs.removeIf(syncKey::equals);
                successful = true;
                if (persistedCandles > 0 && eventPublisher != null) {
                    eventPublisher.publishEvent(new CandleDataChangedEvent(symbol, interval, persistedCandles));
                }
                log.debug("Fetched " + bars.size() + " " + interval + " candles for " + symbol + " from "
                        + source + "; persisted " + persistedCandles + " new or changed candles.");
                log.info("Market data sync timing symbol={} interval={} requested={} returned={} source={} persisted={} relabelled={} keptTwelveData={} persistenceMs={} totalMs={}",
                        symbol, interval, outputSize, bars.size(), source, persistedCandles,
                        persisted.relabelled(), persisted.keptTwelveData(),
                        persistenceMillis, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - syncStarted));
                return new CandleSyncResult(source, persistedCandles, null);
        } finally {
            if (!successful) {
                syncCoordinator.release(claim);
            }
        }
    }

    /**
     * The screener's nightly refresh (docs/market-screener-plan.md §2.5) from Twelve Data, inside the screener's
     * request windows; {@link #refreshForScreensFromYahoo} is its fallback. {@code outputSize} goes up to 1,200 daily bars, so one credit replaces a whole
     * 1,199-row window whose rows came from elsewhere, and up to 5,000 intraday bars. With {@code respectCooldown}, a stock another worker synced recently is
     * read from the database instead (the probe). A refused reservation is thrown, so the job can stop its slice.
     */
    public CandleSyncResult refreshForScreens(String rawSymbol, String rawInterval, int outputSize, boolean respectCooldown) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        String interval = SecurityInputValidator.requireInterval(rawInterval);
        int size = Math.max(1, Math.min(interval.endsWith("min") ? SCREEN_REFRESH_MAX_INTRADAY_BARS : SCREEN_REFRESH_MAX_BARS, outputSize));
        MarketDataSyncCoordinator.Claim claim = syncCoordinator.tryClaim(
                symbol, interval, respectCooldown ? getProviderCooldownSeconds(interval) : 0L, syncLeaseSeconds);
        if (!claim.acquired()) {
            return new CandleSyncResult(claim.status() == MarketDataSyncCoordinator.ClaimStatus.IN_PROGRESS
                    ? CandleSource.CACHE_REFRESH_IN_PROGRESS : CandleSource.CACHE, 0, null);
        }
        boolean successful = false;
        try (MarketDataProviderRequestBudget.Scope ignored = MarketDataProviderRequestBudget.screener()) {
            List<MarketDataBar> bars;
            try {
                bars = twelveDataService.getTimeSeries(symbol, toTwelveDataInterval(interval), size);
            } catch (MarketDataProviderRequestBudget.BudgetUnavailableException refused) {
                throw refused;
            } catch (Exception failure) {
                return new CandleSyncResult(CandleSource.NONE, 0, "Twelve Data: " + failureMessage(failure));
            }
            if (bars.isEmpty()) return new CandleSyncResult(CandleSource.NONE, 0, "Twelve Data returned no candles.");
            ensureAsset(symbol);
            Persisted persisted = persistChangedCandles(symbol, interval, bars, CandleSource.TWELVE_DATA, false);
            syncCoordinator.markSuccessful(claim);
            successful = true;
            if (persisted.changed() > 0 && eventPublisher != null) {
                eventPublisher.publishEvent(new CandleDataChangedEvent(symbol, interval, persisted.changed()));
            }
            log.info("Screen refresh symbol={} interval={} requested={} returned={} persisted={} relabelled={}",
                    symbol, interval, size, bars.size(), persisted.changed(), persisted.relabelled());
            return new CandleSyncResult(CandleSource.TWELVE_DATA, persisted.changed(), null);
        } finally {
            if (!successful) syncCoordinator.release(claim);
        }
    }

    /**
     * The screener's fallback (decision of 2026-12-20): the same refresh from Yahoo Finance, for when Twelve Data can't
     * serve it (the night's credits are used, or it has no data for the stock). Rows are stored as YAHOO_FINANCE, so
     * screens tag them as fallback data, and stored Twelve Data rows are never replaced by them (N5). No credits; a
     * Yahoo Finance that refuses requests (429, 5xx) throws {@link YahooFinanceService.ProviderUnavailableException},
     * so the job can wait instead of asking again at once.
     */
    public CandleSyncResult refreshForScreensFromYahoo(String rawSymbol, String rawInterval, int outputSize) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        String interval = SecurityInputValidator.requireInterval(rawInterval);
        int size = Math.max(1, Math.min(interval.endsWith("min") ? SCREEN_REFRESH_MAX_INTRADAY_BARS : SCREEN_REFRESH_MAX_BARS, outputSize));
        MarketDataSyncCoordinator.Claim claim = syncCoordinator.tryClaim(symbol, interval, 0L, syncLeaseSeconds);
        if (!claim.acquired()) {
            return new CandleSyncResult(claim.status() == MarketDataSyncCoordinator.ClaimStatus.IN_PROGRESS
                    ? CandleSource.CACHE_REFRESH_IN_PROGRESS : CandleSource.CACHE, 0, null);
        }
        boolean successful = false;
        try {
            List<MarketDataBar> bars;
            try {
                bars = yahooFinanceService.getTimeSeries(symbol, interval, size);
            } catch (YahooFinanceService.ProviderUnavailableException unavailable) {
                throw unavailable;
            } catch (Exception failure) {
                return new CandleSyncResult(CandleSource.NONE, 0, "Yahoo Finance: " + failureMessage(failure));
            }
            if (bars.isEmpty()) return new CandleSyncResult(CandleSource.NONE, 0, "Yahoo Finance returned no candles.");
            ensureAsset(symbol);
            Persisted persisted = persistChangedCandles(symbol, interval, bars, CandleSource.YAHOO_FINANCE, false);
            syncCoordinator.markSuccessful(claim);
            successful = true;
            if (persisted.changed() > 0 && eventPublisher != null) {
                eventPublisher.publishEvent(new CandleDataChangedEvent(symbol, interval, persisted.changed()));
            }
            log.info("Screen refresh (fallback) symbol={} interval={} requested={} returned={} source=YAHOO_FINANCE persisted={} keptTwelveData={}",
                    symbol, interval, size, bars.size(), persisted.changed(), persisted.keptTwelveData());
            return new CandleSyncResult(CandleSource.YAHOO_FINANCE, persisted.changed(), null);
        } finally {
            if (!successful) syncCoordinator.release(claim);
        }
    }

    /**
     * The newest daily candle before {@code before} that Yahoo Finance has now, or empty when it can't be asked. Nothing
     * is stored: while the US market is open, Yahoo Finance can leave the previous day empty (seen on 2026-12-23), and
     * stored rows from Twelve Data would hide that.
     */
    public java.util.OptionalLong newestYahooDay(String rawSymbol, long before) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        try {
            return yahooFinanceService.getTimeSeries(symbol, "1d", 10).stream().mapToLong(MarketDataBar::timestamp)
                    .filter(timestamp -> timestamp < before).max();
        } catch (RuntimeException failure) {
            log.info("Yahoo Finance could not say which day it has for {}: {}", symbol, failureMessage(failure));
            return java.util.OptionalLong.empty();
        }
    }

    /** One more bar than a screen reads (1,199), so a re-download replaces the whole window. */
    public static final int SCREEN_REFRESH_MAX_BARS = 1_200;
    /** Hourly rows behind an Elliott key: Twelve Data's most per request. */
    public static final int SCREEN_REFRESH_MAX_INTRADAY_BARS = 5_000;

    public CandlePage loadCandlePage(String rawSymbol, String rawInterval, Long beforeTimestamp, int requestedLimit) {
        return loadCandlePage(rawSymbol, rawInterval, beforeTimestamp, requestedLimit, false);
    }

    /**
     * A page of candles. With {@code background}, a first page that has stored candles never waits for the provider:
     * the refresh is queued on the interactive executor and the stored page comes back at once (multi-chart slots after
     * the first, docs/charting-multichart-replay-sharing-plan.md §4.2, R17). An empty cache still waits, as it has
     * nothing to show.
     */
    public CandlePage loadCandlePage(String rawSymbol, String rawInterval, Long beforeTimestamp, int requestedLimit,
                                     boolean background) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        String interval = SecurityInputValidator.requireInterval(rawInterval);
        Long before = SecurityInputValidator.requireBeforeTimestamp(beforeTimestamp);
        int limit = Math.max(1, Math.min(1_000, requestedLimit));

        CandleSyncResult syncResult;
        if (before == null) {
            syncResult = refreshForFirstPage(symbol, interval, background);
        } else {
            List<Candle> cached = queryDescending(symbol, interval, before, limit + 1);
            if (cached.size() <= limit && !historyStateStore.isEndReached(symbol, interval)) {
                long providerCursor = cached.isEmpty()
                        ? before
                        : cached.getLast().getTimestamp();
                syncResult = syncHistoricalCandles(symbol, interval, providerCursor, limit);
            } else {
                syncResult = new CandleSyncResult(CandleSource.CACHE, 0, null);
            }
        }

        List<Candle> descending = queryDescending(symbol, interval, before, limit + 1);
        boolean moreCached = descending.size() > limit;
        List<Candle> page = new ArrayList<>(descending.subList(0, Math.min(limit, descending.size())));
        Collections.reverse(page);
        boolean endReached = historyStateStore.isEndReached(symbol, interval);
        boolean hasMore = moreCached || !endReached && (before != null || !page.isEmpty());
        Long nextCursor = page.isEmpty() ? null : page.getFirst().getTimestamp();
        // Provider diagnostics (HTTP bodies, quota text) are already logged by the sync; pages and
        // JSON responses only ever get a generic, translatable message.
        String failure = syncResult.failureMessage() == null ? null
                : org.example.stockwatch247.i18n.ServerMessages.translate(PUBLIC_FAILURE_MESSAGE);
        return new CandlePage(List.copyOf(page), nextCursor, hasMore, syncResult.source(), failure);
    }

    /**
     * With stored candles to show, a slow or failing provider does not hold the chart: after a short
     * wait the stored page is returned and the refresh finishes in the background for the next load.
     * An empty cache has nothing to show, so it waits for the providers as before.
     */
    private CandleSyncResult refreshForFirstPage(String symbol, String interval, boolean background) {
        boolean cached = !candleRepository.findBySymbolAndTimeIntervalOrderByTimestampDesc(
                symbol, interval, PageRequest.of(0, 1)).isEmpty();
        if (!cached) return syncCandles(symbol, interval, null);
        java.util.concurrent.Future<CandleSyncResult> refresh;
        try {
            refresh = interactiveRefreshes.submit(() -> syncCandles(symbol, interval, null));
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            // A background page never queues a second time: the stored candles are enough until the next load.
            return background ? new CandleSyncResult(CandleSource.CACHE, 0, null) : syncCandles(symbol, interval, null);
        }
        if (background) return new CandleSyncResult(CandleSource.CACHE_REFRESH_IN_PROGRESS, 0, null);
        try {
            return refresh.get(INTERACTIVE_REFRESH_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException slow) {
            log.info("Serving stored {} {} candles while the provider refresh continues", symbol, interval);
            return new CandleSyncResult(CandleSource.CACHE_REFRESH_IN_PROGRESS, 0, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new CandleSyncResult(CandleSource.CACHE_REFRESH_IN_PROGRESS, 0, null);
        } catch (java.util.concurrent.ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Candle refresh failed.", failed.getCause());
        }
    }

    @jakarta.annotation.PreDestroy
    void stopInteractiveRefreshes() {
        interactiveRefreshes.shutdownNow();
        analysisDownloads.shutdownNow();
    }

    private List<Candle> queryDescending(String symbol, String interval, Long before, int limit) {
        PageRequest page = PageRequest.of(0, limit);
        List<Candle> candles = before == null
                ? candleRepository.findBySymbolAndTimeIntervalOrderByTimestampDesc(symbol, interval, page)
                : candleRepository.findBySymbolAndTimeIntervalAndTimestampLessThanOrderByTimestampDesc(
                        symbol, interval, before, page);
        return candles.stream()
                .filter(this::hasValidTimestamp)
                .toList();
    }

    private CandleSyncResult syncHistoricalCandles(String symbol,
                                                   String interval,
                                                   long beforeExclusive,
                                                   int outputSize) {
        String coordinationInterval = interval + "-history";
        MarketDataSyncCoordinator.Claim claim = syncCoordinator.tryClaim(
                symbol, coordinationInterval, 0L, syncLeaseSeconds);
        if (!claim.acquired()) {
            CandleSource source = claim.status() == MarketDataSyncCoordinator.ClaimStatus.IN_PROGRESS
                    ? CandleSource.CACHE_REFRESH_IN_PROGRESS
                    : CandleSource.CACHE;
            return new CandleSyncResult(source, 0, null);
        }

        boolean successful = false;
        try {
            List<MarketDataBar> twelveDataBars = null;
            List<MarketDataBar> yahooBars = null;
            String twelveDataFailure = null;
            String yahooFailure = null;
            try {
                twelveDataBars = historicalBarsBefore(twelveDataService.getTimeSeriesBefore(
                        symbol, toTwelveDataInterval(interval), outputSize, beforeExclusive), beforeExclusive);
            } catch (Exception twelveDataError) {
                twelveDataFailure = twelveDataError.getMessage();
            }

            if (twelveDataBars == null || twelveDataBars.size() < outputSize) {
                try {
                    yahooBars = historicalBarsBefore(yahooFinanceService.getTimeSeriesBefore(
                            symbol, interval, outputSize, beforeExclusive), beforeExclusive);
                } catch (Exception yahooError) {
                    yahooFailure = yahooError.getMessage();
                }
            }

            if (twelveDataBars == null && yahooBars == null) {
                String failure = "Twelve Data: " + twelveDataFailure
                        + "; Yahoo Finance: " + yahooFailure;
                return new CandleSyncResult(CandleSource.NONE, 0, failure);
            }
            if (twelveDataBars != null && twelveDataBars.isEmpty() && yahooBars == null) {
                String failure = "Twelve Data returned no historical candles; Yahoo Finance: " + yahooFailure;
                return new CandleSyncResult(CandleSource.NONE, 0, failure);
            }

            boolean useYahoo = yahooBars != null
                    && (twelveDataBars == null || twelveDataBars.isEmpty()
                    || yahooBars.size() > twelveDataBars.size());
            List<MarketDataBar> historicalBars = useYahoo ? yahooBars : twelveDataBars;
            CandleSource source = useYahoo ? CandleSource.YAHOO_FINANCE : CandleSource.TWELVE_DATA;
            long oldestTimestamp = historicalBars.stream()
                    .mapToLong(MarketDataBar::timestamp)
                    .min()
                    .orElse(beforeExclusive);
            boolean endReached = historicalBars.size() < outputSize && yahooBars != null;
            historyStateStore.recordProgress(symbol, interval, oldestTimestamp, endReached);

            ensureAsset(symbol);
            int persisted = persistChangedCandles(symbol, interval, historicalBars, source, true).changed();
            syncCoordinator.markSuccessful(claim);
            successful = true;
            return new CandleSyncResult(source, persisted, null);
        } finally {
            if (!successful) {
                syncCoordinator.release(claim);
            }
        }
    }

    private List<MarketDataBar> historicalBarsBefore(List<MarketDataBar> bars, long beforeExclusive) {
        Map<Long, MarketDataBar> uniqueByTimestamp = new LinkedHashMap<>();
        if (bars != null) {
            bars.stream()
                    .filter(this::hasValidTimestamp)
                    .filter(bar -> bar.timestamp() < beforeExclusive)
                    .forEach(bar -> uniqueByTimestamp.put(bar.timestamp(), bar));
        }
        return List.copyOf(uniqueByTimestamp.values());
    }

    private long getProviderCooldownSeconds(String interval) {
        return switch (interval) {
            case "1wk", "1mo" -> higherIntervalCooldownSeconds;
            case "1min", "5min", "15min", "30min", "60min" -> intradayCooldownSeconds;
            default -> dailyCooldownSeconds;
        };
    }

    private String toTwelveDataInterval(String interval) {
        return switch (interval) {
            case "1wk" -> "1week";
            case "1mo" -> "1month";
            case "1min" -> "1min";
            case "5min" -> "5min";
            case "15min" -> "15min";
            case "30min" -> "30min";
            case "60min" -> "1h";
            default -> "1day";
        };
    }

    private String failureMessage(Exception failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.getClass().getSimpleName()
                : message.replaceAll("\\s+", " ").trim();
    }

    private void ensureAsset(String symbol) {
        if (stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).isPresent()) {
            return;
        }

        StockAsset asset = new StockAsset();
        asset.setTickerSymbol(symbol);
        MarketIndexCatalog.findBySymbol(symbol).ifPresentOrElse(index -> {
            asset.setCompanyName(index.name());
            asset.setExchange(index.exchange());
            asset.setCurrency(index.currency());
            asset.setInstrumentType(InstrumentType.INDEX);
        }, () -> {
            asset.setCompanyName(symbol);
            asset.setExchange("UNKNOWN");
            asset.setCurrency("USD");
            asset.setInstrumentType(InstrumentType.EQUITY);
        });
        stockAssetRepository.save(asset);
    }

    /**
     * What one provider batch changed: {@code changed} rows got new prices or are new; {@code relabelled} rows kept
     * their prices and only took the new provider as their source; {@code keptTwelveData} completed Twelve Data rows
     * were not overwritten by a Yahoo fallback.
     */
    record Persisted(int changed, int relabelled, int keptTwelveData) {
        static final Persisted NONE = new Persisted(0, 0, 0);
    }

    /**
     * Stores the provider's bars that are new or differ from the stored rows, and records their source (V112).
     * Rules for the source:
     * <ul>
     *     <li>a row with the same prices but another source is rewritten, so a Twelve Data refresh relabels Yahoo
     *     and unknown (null) rows; it does not count as a price change, so no change event fires for it;</li>
     *     <li>a Yahoo fallback never overwrites a <em>completed</em> Twelve Data row (Yahoo's prices almost never
     *     match exactly, so without this every fallback would turn the newest Twelve Data rows into Yahoo rows,
     *     which screens cannot use). Yahoo still fills gaps and the forming candle.</li>
     * </ul>
     *
     * @param olderHistory the bars are a page from before the oldest stored candle, so none of them is forming
     */
    private Persisted persistChangedCandles(String symbol, String interval, List<MarketDataBar> bars, CandleSource from,
                                            boolean olderHistory) {
        MarketDataProvider provider = from == CandleSource.YAHOO_FINANCE
                ? MarketDataProvider.YAHOO_FINANCE : MarketDataProvider.TWELVE_DATA;
        List<MarketDataBar> validBars = bars.stream()
                .filter(this::hasValidTimestamp)
                .filter(MarketDataBar::hasValidPrices)
                .toList();
        if (validBars.size() < bars.size()) {
            log.warn("Skipped {} malformed {} {} bars from the provider", bars.size() - validBars.size(), symbol, interval);
        }
        if (validBars.isEmpty()) {
            return Persisted.NONE;
        }
        long completedBefore = completedBefore(interval, validBars);
        List<Long> timestamps = validBars.stream()
                .map(MarketDataBar::timestamp)
                .distinct()
                .toList();
        Map<Long, Candle> existingByTimestamp = new LinkedHashMap<>();
        candleRepository.findBySymbolAndTimeIntervalAndTimestampIn(symbol, interval, timestamps)
                .forEach(candle -> existingByTimestamp.put(candle.getTimestamp(), candle));
        if (corporateActions != null) {
            var split = CorporateActionService.detect(validBars, existingByTimestamp, completedBefore);
            if (split.isPresent() && corporateActions.apply(symbol, interval, split.get())) {
                // Older stored bars are now on the provider's adjusted basis; compare against them.
                existingByTimestamp.clear();
                candleRepository.findBySymbolAndTimeIntervalAndTimestampIn(symbol, interval, timestamps)
                        .forEach(candle -> existingByTimestamp.put(candle.getTimestamp(), candle));
            }
        }

        Map<Long, Candle> changedByTimestamp = new LinkedHashMap<>();
        java.util.Set<Long> relabelled = new java.util.HashSet<>();
        int keptTwelveData = 0;
        for (MarketDataBar bar : validBars) {
            Candle candle = existingByTimestamp.get(bar.timestamp());
            if (candle != null) {
                if (provider == MarketDataProvider.YAHOO_FINANCE
                        && candle.getSource() == MarketDataProvider.TWELVE_DATA
                        && (olderHistory || bar.timestamp() < completedBefore)) {
                    keptTwelveData++;
                    continue;
                }
                if (hasSameValues(candle, bar)) {
                    if (candle.getSource() == provider) continue;
                    if (!changedByTimestamp.containsKey(bar.timestamp())) relabelled.add(bar.timestamp());
                } else {
                    relabelled.remove(bar.timestamp());
                }
            }
            if (candle == null) {
                candle = new Candle();
                existingByTimestamp.put(bar.timestamp(), candle);
            }
            applyBar(candle, symbol, interval, bar);
            candle.setSource(provider);
            changedByTimestamp.put(bar.timestamp(), candle);
        }

        if (!changedByTimestamp.isEmpty()) {
            List<Candle> changed = List.copyOf(changedByTimestamp.values());
            if (candleBatchStore == null) candleRepository.saveAll(changed);
            else candleBatchStore.upsert(changed);
        }
        return new Persisted(changedByTimestamp.size() - relabelled.size(), relabelled.size(), keptTwelveData);
    }

    private boolean hasValidTimestamp(MarketDataBar bar) {
        return bar != null && bar.timestamp() > 0L;
    }

    private boolean hasValidTimestamp(Candle candle) {
        return candle != null && candle.getTimestamp() != null && candle.getTimestamp() > 0L;
    }

    private void applyBar(Candle candle, String symbol, String interval, MarketDataBar bar) {
        candle.setSymbol(symbol);
        candle.setTimestamp(bar.timestamp());
        candle.setTimeInterval(interval);
        candle.setOpenPrice(bar.open());
        candle.setHighPrice(bar.high());
        candle.setLowPrice(bar.low());
        candle.setClosePrice(bar.close());
        candle.setVolume(bar.volume());
    }

    private boolean hasSameValues(Candle candle, MarketDataBar bar) {
        return sameDouble(candle.getOpenPrice(), bar.open())
                && sameDouble(candle.getHighPrice(), bar.high())
                && sameDouble(candle.getLowPrice(), bar.low())
                && sameDouble(candle.getClosePrice(), bar.close())
                && Objects.equals(candle.getVolume(), bar.volume());
    }

    private boolean sameDouble(Double stored, double fetched) {
        return stored != null && Double.compare(stored, fetched) == 0;
    }

    private CandleSyncResult recentFailedSync(SyncKey key) {
        FailedSync failure = recentFailedSyncs.get(key, System.nanoTime() / 1_000_000_000L);
        if (failure == null) {
            return null;
        }
        if (System.nanoTime() < failure.retryAfterNanos()) {
            return new CandleSyncResult(CandleSource.NONE, 0, failure.message());
        }
        recentFailedSyncs.removeIf(key::equals);
        return null;
    }

    private void rememberFailedSync(SyncKey key, String failureMessage) {
        recentFailedSyncs.put(key, new FailedSync(
                failureMessage,
                System.nanoTime() + FAILED_SYNC_COOLDOWN_NANOS), System.nanoTime() / 1_000_000_000L);
    }

    public enum CandleSource {
        TWELVE_DATA,
        YAHOO_FINANCE,
        CACHE,
        CACHE_REFRESH_IN_PROGRESS,
        /** A check stopped waiting for the provider; the download finishes in the background (see {@link MarketDataService#waitForDownloadsAtMost}). */
        DOWNLOAD_CONTINUES,
        NONE
    }

    public record CandleSyncResult(CandleSource source, int candlesSynced, String failureMessage) {
        public boolean successful() {
            return source != CandleSource.NONE;
        }
    }

    private record SyncKey(String symbol, String interval) {
    }

    private record FailedSync(String message, long retryAfterNanos) {
    }

    public record CandlePage(List<Candle> candles,
                             Long nextCursor,
                             boolean hasMore,
                             CandleSource source,
                             String failureMessage) {
    }
}
