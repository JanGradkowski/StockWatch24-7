package org.example.stockwatch247.controller;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.example.stockwatch247.service.LivePricingService;
import org.example.stockwatch247.service.MarketDataService;
import org.example.stockwatch247.service.ElliottWaveDetectionService;
import org.example.stockwatch247.service.ElliottWavePreferencesService;
import org.example.stockwatch247.service.HarmonicPatternDetectionService;
import org.example.stockwatch247.service.HarmonicPatternPreferencesService;
import org.example.stockwatch247.service.HistoricalSignalCacheService;
import org.example.stockwatch247.service.HistoricalPatternInputs;
import org.example.stockwatch247.service.TechnicalIndicatorEnrichmentService;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService;
import org.example.stockwatch247.service.CorporateActionService;
import org.example.stockwatch247.service.TwelveDataService;
import org.example.stockwatch247.service.YahooFinanceService;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;

@RestController
@RequestMapping("/api/stocks")
public class ChartController {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChartController.class);
    private static final int LATEST_WAVE_CANDLES = 100;
    private static final int HARMONIC_CONTEXT_CANDLES = 750;
    private static final java.time.Duration METADATA_REUSE = java.time.Duration.ofDays(30);
    private static final java.time.Duration UNNAMED_METADATA_RETRY = java.time.Duration.ofDays(1);

    private final MarketDataService marketDataService;
    private final CandleRepository candleRepository;
    private final StockAssetRepository stockAssetRepository;
    private final LivePricingService livePricingService;
    private final TwelveDataService twelveDataService;
    private final YahooFinanceService yahooFinanceService;
    private final TechnicalIndicatorEnrichmentService enrichmentService;
    private final ElliottWaveDetectionService elliottWaveDetectionService;
    private UserRepository userRepository;
    private ElliottWavePreferencesService elliottWavePreferencesService;
    private HarmonicPatternDetectionService harmonicPatternDetectionService =
            new HarmonicPatternDetectionService();
    private HarmonicPatternPreferencesService harmonicPatternPreferencesService;
    private HistoricalSignalCacheService historicalSignalCacheService;
    private ChartTechnicalIndicatorService chartTechnicalIndicatorService;
    @Autowired
    private HistoricalPatternInputs patternInputs;

    public ChartController(CandleRepository candleRepository,
                           LivePricingService livePricingService, MarketDataService marketDataService,
                           StockAssetRepository stockAssetRepository,
                           TwelveDataService twelveDataService,
                           YahooFinanceService yahooFinanceService,
                           TechnicalIndicatorEnrichmentService enrichmentService,
                           ElliottWaveDetectionService elliottWaveDetectionService) {
        this.candleRepository = candleRepository;
        this.livePricingService = livePricingService;
        this.marketDataService = marketDataService;
        this.stockAssetRepository = stockAssetRepository;
        this.twelveDataService = twelveDataService;
        this.yahooFinanceService = yahooFinanceService;
        this.enrichmentService = enrichmentService;
        this.elliottWaveDetectionService = elliottWaveDetectionService;
    }

    @Autowired
    void configureElliottWavePreferences(UserRepository userRepository,
                                         ElliottWavePreferencesService elliottWavePreferencesService) {
        this.userRepository = userRepository;
        this.elliottWavePreferencesService = elliottWavePreferencesService;
    }

    @Autowired
    void configureHarmonicPatterns(HarmonicPatternDetectionService harmonicPatternDetectionService) {
        if (harmonicPatternDetectionService != null) {
            this.harmonicPatternDetectionService = harmonicPatternDetectionService;
        }
    }

    @Autowired
    void configureHarmonicPatternPreferences(HarmonicPatternPreferencesService preferencesService) {
        this.harmonicPatternPreferencesService = preferencesService;
    }

    @Autowired
    void configureHistoricalSignalCache(HistoricalSignalCacheService cacheService) {
        this.historicalSignalCacheService = cacheService;
    }

    @Autowired
    void configureChartTechnicalIndicators(ChartTechnicalIndicatorService service) {
        this.chartTechnicalIndicatorService = service;
    }

    private CorporateActionService corporateActionService;

    @Autowired
    void configureCorporateActions(CorporateActionService service) {
        this.corporateActionService = service;
    }

    private org.example.stockwatch247.service.customalert.SharedAnalysisStore sharedAnalysis;

    @Autowired(required = false)
    void configureSharedAnalysis(org.example.stockwatch247.service.customalert.SharedAnalysisStore sharedAnalysis) {
        this.sharedAnalysis = sharedAnalysis;
    }

    private org.example.stockwatch247.config.ChartFeatures chartFeatures;
    private org.example.stockwatch247.service.ReplayDates replayDates;

    @Autowired(required = false)
    void configureReplay(org.example.stockwatch247.config.ChartFeatures chartFeatures,
                         org.example.stockwatch247.service.ReplayDates replayDates) {
        this.chartFeatures = chartFeatures;
        this.replayDates = replayDates;
    }

    /**
     * The candle replay day of a request, checked; {@code null} for the live chart. Candle replay answers 404 while
     * {@code charts.replay.enabled} is off.
     */
    private java.time.LocalDate replayDay(String asOf, String symbol, String interval) {
        if (asOf == null) return null;
        requireReplayEnabled(asOf);
        return replayDates.requireReplayable(SecurityInputValidator.requireAsOfDate(asOf), symbol, interval);
    }

    /** Checked before any other input, so a request with {@code asOf} learns nothing while replay is off. */
    private void requireReplayEnabled(String asOf) {
        if (asOf != null && (chartFeatures == null || !chartFeatures.replay() || replayDates == null)) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
    }

    /**
     * {@code refresh=background}: the page comes from storage at once and the provider refresh runs behind it (the
     * extra charts of a multi-chart layout, plan §4.2). It answers 404 while {@code charts.multi.enabled} is off.
     */
    static boolean backgroundRefresh(String refresh, org.example.stockwatch247.config.ChartFeatures chartFeatures) {
        if (refresh == null) return false;
        if (chartFeatures == null || !chartFeatures.multiChart()) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        if (!"background".equals(refresh)) {
            throw new org.example.stockwatch247.service.UserInputException("refresh can only be background.");
        }
        return true;
    }

    public List<CorporateActionService.SplitView> getSplits(String symbol, String interval) {
        return getSplits(symbol, interval, null);
    }

    /**
     * Splits found in the stored history, for split markers on the price chart. With {@code asOf}, only the splits a
     * candle replay standing on that day may show.
     */
    @GetMapping("/{symbol}/splits")
    public List<CorporateActionService.SplitView> getSplits(@PathVariable String symbol,
                                                            @RequestParam(defaultValue = "1d") String interval,
                                                            @RequestParam(required = false) String asOf) {
        requireReplayEnabled(asOf);
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        interval = asOf == null ? SecurityInputValidator.requireInterval(interval)
                : SecurityInputValidator.requireChartInterval(interval);
        java.time.LocalDate day = replayDay(asOf, symbol, interval);
        if (corporateActionService == null) return List.of();
        return day == null ? corporateActionService.splits(symbol, interval)
                : corporateActionService.splitsAsOf(symbol, interval,
                        org.example.stockwatch247.service.CandleCompletionService.asOfCutoff(interval, day));
    }

    public CandlePageResponse getHistoricalCandles(String symbol, String interval, Long before, int limit) {
        return getHistoricalCandles(symbol, interval, before, limit, null, null, null);
    }

    public CandlePageResponse getHistoricalCandles(String symbol, String interval, Long before, int limit,
                                                   Principal principal) {
        return getHistoricalCandles(symbol, interval, before, limit, null, null, principal);
    }

    public CandlePageResponse getHistoricalCandles(String symbol, String interval, Long before, int limit, String asOf,
                                                   Principal principal) {
        return getHistoricalCandles(symbol, interval, before, limit, asOf, null, principal);
    }

    /**
     * A page of candles, newest first page by default. With {@code asOf} (an ISO date), the page of a candle replay
     * standing at the end of that day: only candles complete by then, read from storage without a provider refresh.
     */
    @GetMapping("/{symbol}/candles")
    public CandlePageResponse getHistoricalCandles(
            @PathVariable String symbol,
            @RequestParam(defaultValue = "1d") String interval,
            @RequestParam(required = false) Long before,
            @RequestParam(defaultValue = "1000") int limit,
            @RequestParam(required = false) String asOf,
            @RequestParam(required = false) String refresh,
            Principal principal) {
        requireReplayEnabled(asOf);
        boolean background = backgroundRefresh(refresh, chartFeatures);
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        interval = asOf == null ? SecurityInputValidator.requireInterval(interval)
                : SecurityInputValidator.requireChartInterval(interval);
        before = SecurityInputValidator.requireBeforeTimestamp(before);
        java.time.LocalDate day = replayDay(asOf, symbol, interval);
        if (day != null) {
            MarketDataService.CandlePage page = marketDataService.loadCandlePageAsOf(symbol, interval, before, limit,
                    org.example.stockwatch247.service.CandleCompletionService.asOfCutoff(interval, day));
            return new CandlePageResponse(page.candles().stream().map(CandleResponse::from).toList(),
                    page.nextCursor(), page.hasMore(), page.source().name(), page.failureMessage());
        }
        MarketDataService.CandlePage page = background
                ? marketDataService.loadCandlePage(symbol, interval, before, limit, true)
                : marketDataService.loadCandlePage(symbol, interval, before, limit);
        // A stock opened with its daily candles stored gets its analysis prepared in the background (not followed).
        if (before == null && "1d".equals(interval) && principal != null && sharedAnalysis != null && userRepository != null) {
            String opened = symbol;
            org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName()).ifPresent(user ->
                    stockAssetRepository.findByTickerSymbolIgnoreCase(opened).ifPresent(asset -> sharedAnalysis.lookup(user, asset)));
        }
        return new CandlePageResponse(
                page.candles().stream().map(CandleResponse::from).toList(),
                page.nextCursor(),
                page.hasMore(),
                page.source().name(),
                page.failureMessage());
    }

    @PostMapping("/{symbol}/chart-indicators")
    public ChartTechnicalIndicatorService.IndicatorBatchView getChartIndicators(
            @PathVariable String symbol,
            @RequestParam(defaultValue = "1d") String interval,
            @RequestBody ChartTechnicalIndicatorService.IndicatorBatchRequest request) {
        String asOf = request == null ? null : request.asOf();
        requireReplayEnabled(asOf);
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        interval = asOf == null ? SecurityInputValidator.requireInterval(interval)
                : SecurityInputValidator.requireChartInterval(interval);
        java.time.LocalDate day = replayDay(asOf, symbol, interval);
        if (chartTechnicalIndicatorService == null) {
            throw new IllegalStateException("Configurable chart indicators are unavailable.");
        }
        return day == null ? chartTechnicalIndicatorService.calculate(symbol, interval, request)
                : chartTechnicalIndicatorService.calculateAsOf(symbol, interval, request, day);
    }

    @GetMapping("/{symbol}/live")
    public Map<String, Object> getLivePrices(@PathVariable String symbol) {
        return livePricingService.getLatestPrice(SecurityInputValidator.requireMarketSymbol(symbol));
    }

    @GetMapping("/{symbol}/elliott-waves")
    public ElliottWaveOverlay getElliottWaves(@PathVariable String symbol,
                                              @RequestParam String interval,
                                              Principal principal) {
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String validatedInterval = SecurityInputValidator.requireInterval(interval);
        TimeInterval waveInterval = elliottInterval(validatedInterval);

        MarketDataService.CandleSyncResult syncResult = marketDataService.syncCandles(symbol, validatedInterval, null);
        if (!syncResult.successful()) {
            throw new org.example.stockwatch247.service.MarketDataUnavailableException(symbol, validatedInterval, syncResult.failureMessage());
        }
        List<Candle> candles = candleRepository
                .findBySymbolAndTimeIntervalOrderByTimestampDesc(
                        symbol,
                        validatedInterval,
                        PageRequest.of(
                                0,
                                enrichmentService.requiredElliottInputCandles(
                                        LATEST_WAVE_CANDLES,
                                        waveInterval
                                )
                        )
                );
        // Overlays use finished candles only, like the alert engine, so they do not repaint intraday.
        candles = completedOnly(candles, waveInterval);
        ElliottWaveDetectionService detector = detector(principal, waveInterval);
        var structure = detector
                .findLatestWaveStructure(
                        enrichmentService.enrichForElliott(
                                candles,
                                LATEST_WAVE_CANDLES,
                                waveInterval
                        )
                );
        if (structure.isEmpty()) {
            return new ElliottWaveOverlay(validatedInterval, labelStyle(validatedInterval), "none", null, null,
                    false, List.of(), null, 0, 0.0, false, 0.0, 0.0,
                    ElliottWaveDetectionService.ImpulseVariant.STANDARD,
                    ElliottWaveDetectionService.CorrectionVariant.NONE, 0.0, 0.0, List.of());
        }

        ElliottWaveDetectionService.ElliottWaveStructure detected = structure.get();
        List<ElliottWavePointView> points = detected.points().stream()
                .map(point -> new ElliottWavePointView(
                        formatWaveLabel(point.label(), validatedInterval),
                        point.timestamp(),
                        point.price(),
                        point.pivotType()))
                .toList();
        return new ElliottWaveOverlay(
                validatedInterval,
                labelStyle(validatedInterval),
                structureId(detected),
                detector.lifecycleCycleKey(detected).orElse(null),
                detected.direction(),
                detected.correctionComplete(),
                points,
                detected.confirmationTimestamp(),
                detected.qualityScore(),
                detected.waveTwoRetracement(),
                detected.deepWaveTwo(),
                detected.waveThreeToOneRatio(),
                detected.waveFourRetracement(),
                detected.impulseVariant(),
                detected.correctionVariant(),
                detected.correctionRetracement(),
                detected.waveCToARatio(),
                detected.qualityWarnings());
    }

    public ElliottWaveOverlay getElliottWaves(String symbol, String interval) {
        return getElliottWaves(symbol, interval, null);
    }

    @Autowired
    private org.example.stockwatch247.service.CandleCompletionService candidateCandleCompletion;

    @GetMapping("/{symbol}/elliott-waves/history")
    public ElliottWaveHistoryOverlay getHistoricalElliottWaves(@PathVariable String symbol,
                                                               @RequestParam String interval,
                                                               @RequestParam(required = false) Long from,
                                                               Principal principal) {
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String cacheSymbol = symbol;
        String validatedInterval = SecurityInputValidator.requireInterval(interval);
        from = SecurityInputValidator.requireBeforeTimestamp(from);
        TimeInterval waveInterval = elliottInterval(validatedInterval);
        var settings = elliottPreferences(principal).profile(waveInterval).rules();
        var historicalDetector = elliottWaveDetectionService.configured(settings);
        if (historicalSignalCacheService == null) {
            return calculateHistoricalElliottWaves(symbol, validatedInterval, from, detector(principal, waveInterval), waveInterval);
        }
        marketDataService.syncCandles(symbol, validatedInterval, null);
        ElliottWaveHistoryOverlay completeHistory = historicalSignalCacheService.getOrCompute(
                HistoricalSignalCacheService.Family.ELLIOTT_WAVE,
                symbol,
                validatedInterval,
                ElliottWaveDetectionService.DETECTION_RULE_VERSION,
                // The completed candles are fingerprinted by the store: one entry per profile, replaced as candles complete.
                java.util.Arrays.asList(settings),
                ElliottWaveHistoryOverlay.class,
                () -> calculateHistoricalElliottWaves(
                        cacheSymbol, validatedInterval, null, historicalDetector, waveInterval));
        if (from == null) {
            return completeHistory;
        }
        long requestedFrom = from;
        List<ElliottWaveOverlay> requestedStructures = completeHistory.structures().stream()
                .filter(structure -> !structure.points().isEmpty()
                        && structure.points().getFirst().timestamp() >= requestedFrom)
                .toList();
        return new ElliottWaveHistoryOverlay(
                validatedInterval, labelStyle(validatedInterval), from, requestedStructures);
    }

    private ElliottWaveHistoryOverlay calculateHistoricalElliottWaves(
            String symbol,
            String validatedInterval,
            Long from,
            ElliottWaveDetectionService detector,
            TimeInterval waveInterval) {
        List<Candle> candles = completedOnly(from == null
                ? candleRepository.findBySymbolAndTimeIntervalOrderByTimestampAsc(symbol, validatedInterval)
                : candleRepository.findBySymbolAndTimeIntervalAndTimestampGreaterThanEqualOrderByTimestampAsc(
                        symbol, validatedInterval, from), waveInterval);
        List<ElliottWaveOverlay> structures = detector
                .findHistoricalWaveStructures(
                        enrichmentService.enrichForElliott(
                                candles,
                                candles.size(),
                                waveInterval
                        )
                )
                .stream()
                .map(structure -> new ElliottWaveOverlay(
                        validatedInterval,
                        labelStyle(validatedInterval),
                        structureId(structure),
                        detector.lifecycleCycleKey(structure).orElse(null),
                        structure.direction(),
                        structure.correctionComplete(),
                        structure.points().stream()
                                .map(point -> new ElliottWavePointView(
                                        formatWaveLabel(point.label(), validatedInterval),
                                        point.timestamp(),
                                        point.price(),
                                        point.pivotType()))
                                .toList(),
                        structure.confirmationTimestamp(),
                        structure.qualityScore(),
                        structure.waveTwoRetracement(),
                        structure.deepWaveTwo(),
                        structure.waveThreeToOneRatio(),
                        structure.waveFourRetracement(),
                        structure.impulseVariant(),
                        structure.correctionVariant(),
                        structure.correctionRetracement(),
                        structure.waveCToARatio(),
                        structure.qualityWarnings()))
                .toList();
        return new ElliottWaveHistoryOverlay(
                validatedInterval,
                labelStyle(validatedInterval),
                from,
                structures);
    }

    public ElliottWaveHistoryOverlay getHistoricalElliottWaves(String symbol, String interval, Long from) {
        return getHistoricalElliottWaves(symbol, interval, from, null);
    }

    @GetMapping("/{symbol}/elliott-waves/history/range")
    public ElliottWaveHistoryOverlay getElliottRange(@PathVariable String symbol, @RequestParam String interval,
                                                    @RequestParam long from, @RequestParam long to, Principal principal) {
        String validSymbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String validInterval = SecurityInputValidator.requireInterval(interval);
        HistoricalPatternInputs.validateChunk(validInterval, from, to);
        TimeInterval timeframe = elliottInterval(validInterval);
        var settings = elliottPreferences(principal).profile(timeframe).rules();
        var detector = elliottWaveDetectionService.configured(settings);
        return cachedRange(HistoricalSignalCacheService.Family.ELLIOTT_WAVE, validSymbol, validInterval,
                ElliottWaveDetectionService.DETECTION_RULE_VERSION, List.of("structures", settings, from, to,
                        patternInputs.cutoff(timeframe)), ElliottWaveHistoryOverlay.class, () -> {
                    var structures = patternInputs.load(validSymbol, validInterval, timeframe).structures(detector, settings)
                            .stream().filter(structure -> structure.points().getLast().timestamp() >= from
                                    && structure.points().getFirst().timestamp() <= to)
                            .map(structure -> rangeWaveOverlay(validInterval, detector, structure)).toList();
                    return new ElliottWaveHistoryOverlay(validInterval, labelStyle(validInterval), from, structures);
                });
    }

    @GetMapping("/{symbol}/elliott-waves/candidates/range")
    public ElliottCandidateRange getElliottCandidateRange(@PathVariable String symbol, @RequestParam String interval,
                                                         @RequestParam long from, @RequestParam long to, Principal principal) {
        String validSymbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String validInterval = SecurityInputValidator.requireInterval(interval);
        HistoricalPatternInputs.validateChunk(validInterval, from, to);
        TimeInterval timeframe = elliottInterval(validInterval);
        var settings = elliottPreferences(principal).profile(timeframe).rules();
        return cachedRange(HistoricalSignalCacheService.Family.ELLIOTT_WAVE, validSymbol, validInterval,
                ElliottWaveDetectionService.DETECTION_RULE_VERSION, List.of("candidates-v2", settings, from, to,
                        patternInputs.cutoff(timeframe)), ElliottCandidateRange.class,
                () -> new ElliottCandidateRange(elliottWaveDetectionService.configured(settings).findPatternCandidates(
                        patternInputs.load(validSymbol, validInterval, timeframe).waves(), from, to)));
    }

    @GetMapping("/{symbol}/harmonic-formations/history/range")
    public HarmonicHistoryOverlay getHarmonicRange(@PathVariable String symbol, @RequestParam String interval,
                                                  @RequestParam long from, @RequestParam long to, Principal principal) {
        String validSymbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String validInterval = SecurityInputValidator.requireInterval(interval);
        HistoricalPatternInputs.validateChunk(validInterval, from, to);
        TimeInterval timeframe = harmonicInterval(validInterval);
        var preferences = harmonicPreferences(principal);
        return cachedRange(HistoricalSignalCacheService.Family.HARMONIC_FORMATION, validSymbol, validInterval,
                HarmonicPatternDetectionService.RULE_VERSION, List.of(preferences.version(), preferences.rules(),
                        preferences.patternRules(), from, to, patternInputs.cutoff(timeframe)), HarmonicHistoryOverlay.class,
                () -> new HarmonicHistoryOverlay(validInterval, from, HarmonicPatternDetectionService.RULE_VERSION,
                        harmonicPatternDetectionService.configured(preferences.rules(), preferences.patternRules())
                                .detectRange(patternInputs.load(validSymbol, validInterval, timeframe).raw(), from, to)));
    }

    private <T> T cachedRange(HistoricalSignalCacheService.Family family, String symbol, String interval,
                              String version, Object settings, Class<T> type, java.util.function.Supplier<T> calculation) {
        return historicalSignalCacheService == null ? calculation.get()
                : historicalSignalCacheService.getOrCompute(family, symbol, interval, "RANGE_V1:" + version, settings, type, calculation);
    }

    // ---- signal overlays as of a candle replay day (plan §4.1): 202 while the scan runs, then the stored result

    private org.example.stockwatch247.service.ReplayPatternRanges replayRanges;

    @Autowired(required = false)
    void configureReplayOverlays(org.example.stockwatch247.service.ReplayPatternRanges replayRanges) {
        this.replayRanges = replayRanges;
    }

    private org.example.stockwatch247.service.ReplayPatternRanges.Range replayRange(String symbol, String interval,
                                                                                String asOf, long from, long to) {
        requireReplayEnabled(asOf);
        if (replayRanges == null) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        return replayRanges.range(symbol, interval, asOf, from, to);
    }

    @GetMapping(value = "/{symbol}/elliott-waves/history/range", params = "asOf")
    public ResponseEntity<Object> getElliottRangeAsOf(@PathVariable String symbol, @RequestParam String interval,
                                                      @RequestParam long from, @RequestParam long to,
                                                      @RequestParam String asOf, Principal principal) {
        var range = replayRange(symbol, interval, asOf, from, to);
        TimeInterval timeframe = elliottInterval(range.interval());
        var settings = elliottPreferences(principal).profile(timeframe).rules();
        var detector = elliottWaveDetectionService.configured(settings);
        return replayRanges.answer(HistoricalSignalCacheService.Family.ELLIOTT_WAVE, range,
                ElliottWaveDetectionService.DETECTION_RULE_VERSION, List.of("structures", settings, from, to),
                ElliottWaveHistoryOverlay.class, principal, () -> {
                    var structures = range.inputs().get().structures(detector, settings).stream()
                            .filter(structure -> structure.points().getLast().timestamp() >= from
                                    && structure.points().getFirst().timestamp() <= to)
                            .map(structure -> rangeWaveOverlay(range.interval(), detector, structure)).toList();
                    return new ElliottWaveHistoryOverlay(range.interval(), labelStyle(range.interval()), from, structures);
                });
    }

    @GetMapping(value = "/{symbol}/elliott-waves/candidates/range", params = "asOf")
    public ResponseEntity<Object> getElliottCandidateRangeAsOf(@PathVariable String symbol, @RequestParam String interval,
                                                               @RequestParam long from, @RequestParam long to,
                                                               @RequestParam String asOf, Principal principal) {
        var range = replayRange(symbol, interval, asOf, from, to);
        var settings = elliottPreferences(principal).profile(elliottInterval(range.interval())).rules();
        return replayRanges.answer(HistoricalSignalCacheService.Family.ELLIOTT_WAVE, range,
                ElliottWaveDetectionService.DETECTION_RULE_VERSION, List.of("candidates-v2", settings, from, to),
                ElliottCandidateRange.class, principal,
                () -> new ElliottCandidateRange(elliottWaveDetectionService.configured(settings)
                        .findPatternCandidates(range.inputs().get().waves(), from, to)));
    }

    @GetMapping(value = "/{symbol}/harmonic-formations/history/range", params = "asOf")
    public ResponseEntity<Object> getHarmonicRangeAsOf(@PathVariable String symbol, @RequestParam String interval,
                                                       @RequestParam long from, @RequestParam long to,
                                                       @RequestParam String asOf, Principal principal) {
        var range = replayRange(symbol, interval, asOf, from, to);
        var preferences = harmonicPreferences(principal);
        return replayRanges.answer(HistoricalSignalCacheService.Family.HARMONIC_FORMATION, range,
                HarmonicPatternDetectionService.RULE_VERSION,
                List.of(preferences.version(), preferences.rules(), preferences.patternRules(), from, to),
                HarmonicHistoryOverlay.class, principal,
                () -> new HarmonicHistoryOverlay(range.interval(), from, HarmonicPatternDetectionService.RULE_VERSION,
                        harmonicPatternDetectionService.configured(preferences.rules(), preferences.patternRules())
                                .detectRange(range.inputs().get().raw(), from, to)));
    }

    private ElliottWaveOverlay rangeWaveOverlay(String interval, ElliottWaveDetectionService detector,
                                                ElliottWaveDetectionService.ElliottWaveStructure structure) {
        return new ElliottWaveOverlay(interval, labelStyle(interval), structureId(structure),
                detector.lifecycleCycleKey(structure).orElse(null), structure.direction(), structure.correctionComplete(),
                structure.points().stream().map(point -> new ElliottWavePointView(formatWaveLabel(point.label(), interval),
                        point.timestamp(), point.price(), point.pivotType())).toList(),
                structure.confirmationTimestamp(), structure.qualityScore(), structure.waveTwoRetracement(), structure.deepWaveTwo(),
                structure.waveThreeToOneRatio(), structure.waveFourRetracement(), structure.impulseVariant(), structure.correctionVariant(),
                structure.correctionRetracement(), structure.waveCToARatio(), structure.qualityWarnings());
    }

    public record ElliottCandidateRange(List<ElliottWaveDetectionService.ElliottPatternCandidate> candidates) { }

    @GetMapping("/{symbol}/harmonic-formations/history")
    public HarmonicHistoryOverlay getHistoricalHarmonicFormations(
            @PathVariable String symbol,
            @RequestParam String interval,
            @RequestParam(required = false) Long from,
            Principal principal) {
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        String cacheSymbol = symbol;
        String validatedInterval = SecurityInputValidator.requireInterval(interval);
        harmonicInterval(validatedInterval);
        from = SecurityInputValidator.requireBeforeTimestamp(from);
        var preferences = harmonicPreferences(principal);
        var historicalDetector = harmonicPatternDetectionService.configured(preferences.rules(), preferences.patternRules());
        if (historicalSignalCacheService == null) {
            return calculateHistoricalHarmonicFormations(symbol, validatedInterval, from, harmonicDetector(principal));
        }
        marketDataService.syncCandles(symbol, validatedInterval, null);
        HarmonicHistoryOverlay completeHistory = historicalSignalCacheService.getOrCompute(
                HistoricalSignalCacheService.Family.HARMONIC_FORMATION,
                symbol,
                validatedInterval,
                HarmonicPatternDetectionService.RULE_VERSION,
                java.util.Arrays.asList(preferences.version(), preferences.rules(), preferences.patternRules()),
                HarmonicHistoryOverlay.class,
                () -> calculateHistoricalHarmonicFormations(
                        cacheSymbol, validatedInterval, null, historicalDetector));
        if (from == null) {
            return completeHistory;
        }
        long requestedFrom = from;
        return new HarmonicHistoryOverlay(
                validatedInterval,
                from,
                HarmonicPatternDetectionService.RULE_VERSION,
                completeHistory.formations().stream()
                        .filter(formation -> formation.points().getLast().timestamp() >= requestedFrom)
                        .toList());
    }

    private HarmonicHistoryOverlay calculateHistoricalHarmonicFormations(
            String symbol,
            String validatedInterval,
            Long from,
            HarmonicPatternDetectionService historicalDetector) {
        Long requestedFrom = from;
        List<Candle> candles = completedOnly(harmonicDetectionCandles(symbol, validatedInterval, from),
                harmonicInterval(validatedInterval));
        List<HarmonicPatternDetectionService.HarmonicFormation> formations =
                historicalDetector.detectHistorical(candles).stream()
                        .filter(formation -> requestedFrom == null
                                || formation.points().getLast().timestamp() >= requestedFrom)
                        .toList();
        return new HarmonicHistoryOverlay(
                validatedInterval,
                from,
                HarmonicPatternDetectionService.RULE_VERSION,
                formations
        );
    }

    public HarmonicHistoryOverlay getHistoricalHarmonicFormations(
            String symbol, String interval, Long from) {
        return getHistoricalHarmonicFormations(symbol, interval, from, null);
    }

    private Long completionCutoff(TimeInterval interval) {
        return candidateCandleCompletion == null || interval == null
                ? null : candidateCandleCompletion.firstIncompleteCandleTimestamp(interval);
    }

    /** Drops the candle that is still forming; ascending or descending order is preserved. */
    private List<Candle> completedOnly(List<Candle> candles, TimeInterval interval) {
        Long cutoff = completionCutoff(interval);
        if (cutoff == null || candles == null) return candles;
        return candles.stream()
                .filter(candle -> candle != null && candle.getTimestamp() != null && candle.getTimestamp() < cutoff)
                .toList();
    }

    private List<Candle> harmonicDetectionCandles(String symbol, String interval, Long from) {
        if (from == null) {
            return candleRepository.findBySymbolAndTimeIntervalOrderByTimestampAsc(symbol, interval);
        }
        List<Candle> context = candleRepository
                .findBySymbolAndTimeIntervalAndTimestampLessThanOrderByTimestampDesc(
                        symbol, interval, from, PageRequest.of(0, HARMONIC_CONTEXT_CANDLES));
        List<Candle> requested = candleRepository
                .findBySymbolAndTimeIntervalAndTimestampGreaterThanEqualOrderByTimestampAsc(
                        symbol, interval, from);
        List<Candle> combined = new ArrayList<>(context.size() + requested.size());
        combined.addAll(context);
        combined.addAll(requested);
        combined.sort(Comparator.comparing(Candle::getTimestamp));
        return List.copyOf(combined);
    }

    private HarmonicPatternDetectionService harmonicDetector(Principal principal) {
        if (principal == null || userRepository == null || harmonicPatternPreferencesService == null) {
            return harmonicPatternDetectionService;
        }
        return org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName())
                .map(user -> harmonicPatternPreferencesService.detector(
                        user, harmonicPatternDetectionService))
                .orElse(harmonicPatternDetectionService);
    }

    private HarmonicPatternPreferencesService.PreferencesView harmonicPreferences(Principal principal) {
        if (principal == null || userRepository == null || harmonicPatternPreferencesService == null)
            return HarmonicPatternPreferencesService.factoryPreferences();
        return org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName())
                .map(harmonicPatternPreferencesService::get).orElseGet(HarmonicPatternPreferencesService::factoryPreferences);
    }

    private ElliottWavePreferencesService.PreferencesView elliottPreferences(Principal principal) {
        if (principal == null || userRepository == null || elliottWavePreferencesService == null)
            return ElliottWavePreferencesService.factoryPreferences();
        return org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName())
                .map(elliottWavePreferencesService::get).orElseGet(ElliottWavePreferencesService::factoryPreferences);
    }

    private ElliottWaveDetectionService detector(Principal principal, TimeInterval interval) {
        if (principal == null || userRepository == null || elliottWavePreferencesService == null) {
            return elliottWaveDetectionService;
        }
        return org.example.stockwatch247.security.CurrentAccount.find(userRepository, principal.getName())
                .map(user -> elliottWaveDetectionService.configured(
                        elliottWavePreferencesService.get(user).profile(interval).rules()))
                .orElse(elliottWaveDetectionService);
    }

    @GetMapping("/search")
    public List<Map<String, Object>> searchTickers(@RequestParam String q) {
        return twelveDataService.searchSymbols(SecurityInputValidator.requireSearchQuery(q));
    }

    @GetMapping("/search/local")
    public List<Map<String, Object>> searchLocalTickers(@RequestParam String q) {
        return twelveDataService.searchLocalSymbols(SecurityInputValidator.requireSearchQuery(q));
    }

    @GetMapping("/{symbol}/meta")
    public Map<String, String> getStockMetadata(@PathVariable String symbol,
                                                @RequestParam(required = false) String micCode) {
        symbol = SecurityInputValidator.requireMarketSymbol(symbol);
        micCode = SecurityInputValidator.requireOptionalMicCode(micCode);
        String requestedSymbol = symbol;
        String requestedMic = micCode;
        StockAsset stored = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        // A listing no provider could name is retried once a day, not on every page view.
        boolean fresh = stored != null
                && !isInconsistentUsMetadata(stored, symbol)
                && stored.getMetadataRefreshedAt() != null
                && stored.getMetadataRefreshedAt().isAfter(java.time.Instant.now().minus(
                        stored.hasConfirmedListing() ? METADATA_REUSE : UNNAMED_METADATA_RETRY))
                && (requestedMic == null || requestedMic.equalsIgnoreCase(stored.getMicCode()));
        // Every stock page view used to spend one or two credits from the shared provider allowance.
        StockAsset asset = fresh ? stored : twelveDataService.refreshStockAssetMetadata(requestedSymbol, requestedMic);
        if (!fresh && (isGenericMetadata(asset, symbol) || isInconsistentUsMetadata(asset, symbol))) {
            try {
                asset = yahooFinanceService.refreshStockAssetMetadata(symbol);
            } catch (RuntimeException e) {
                log.warn("Yahoo Finance metadata refresh unavailable for " + symbol + ": " + e.getMessage());
            }
        }
        if (!fresh && asset.getId() != null) {
            asset.setMetadataRefreshedAt(java.time.Instant.now());
            StockAsset saved = stockAssetRepository.save(asset);
            if (saved != null) asset = saved;
        }
        return Map.of(
                "symbol", asset.getTickerSymbol(),
                "name", asset.getCompanyName(),
                "exchange", asset.getExchange(),
                "micCode", asset.getMicCode() == null ? "" : asset.getMicCode(),
                "country", asset.getCountry() == null ? "" : asset.getCountry(),
                "currency", asset.getCurrency() != null ? asset.getCurrency() : "USD",
                "instrumentType", asset.getInstrumentType() != null
                        ? asset.getInstrumentType().name()
                        : org.example.stockwatch247.model.enums.InstrumentType.EQUITY.name()
        );
    }

    public Map<String, String> getStockMetadata(String symbol) {
        return getStockMetadata(symbol, null);
    }

    private boolean isGenericMetadata(StockAsset asset, String symbol) {
        String name = asset.getCompanyName();
        String exchange = asset.getExchange();
        return name == null || name.isBlank() || name.equalsIgnoreCase(symbol)
                || exchange == null || exchange.isBlank() || "UNKNOWN".equalsIgnoreCase(exchange);
    }

    private boolean isInconsistentUsMetadata(StockAsset asset, String symbol) {
        if (asset == null || symbol == null || !symbol.matches("[A-Z0-9-]+")) {
            return false;
        }
        String mic = asset.getMicCode() == null
                ? ""
                : asset.getMicCode().trim().toUpperCase(Locale.ROOT);
        String country = asset.getCountry() == null
                ? ""
                : asset.getCountry().trim().toUpperCase(Locale.ROOT);
        boolean usIdentity = Set.of(
                "XNAS", "XNCM", "XNMS", "XNGS", "XNYS",
                "XASE", "ARCX", "BATS", "IEXG", "OTCM").contains(mic)
                || country.equals("US")
                || country.equals("USA")
                || country.contains("UNITED STATES");
        return usIdentity && !"USD".equalsIgnoreCase(asset.getCurrency());
    }

    private String formatWaveLabel(String label, String interval) {
        if ("1wk".equals(interval)) return label.toLowerCase(Locale.ROOT);
        if (!"1d".equals(interval)) return label;
        return switch (label == null ? "" : label.toUpperCase(Locale.ROOT)) {
            case "I" -> "1";
            case "II" -> "2";
            case "III" -> "3";
            case "IV" -> "4";
            case "V" -> "5";
            default -> label;
        };
    }

    private String labelStyle(String interval) {
        return switch (interval) {
            case "1d" -> "NUMERIC";
            case "1wk" -> "LOWERCASE";
            default -> "UPPERCASE";
        };
    }

    private TimeInterval elliottInterval(String interval) {
        return switch (interval) {
            case "1d" -> TimeInterval.DAILY;
            case "1wk" -> TimeInterval.WEEKLY;
            case "1mo" -> TimeInterval.MONTHLY;
            default -> throw new IllegalArgumentException(
                    "Elliott Wave overlays require a daily, weekly, or monthly interval.");
        };
    }

    private TimeInterval harmonicInterval(String interval) {
        return switch (interval) {
            case "1d" -> TimeInterval.DAILY;
            case "1wk" -> TimeInterval.WEEKLY;
            case "1mo" -> TimeInterval.MONTHLY;
            default -> throw new IllegalArgumentException(
                    "Harmonic overlays require a daily, weekly, or monthly interval.");
        };
    }

    private String structureId(ElliottWaveDetectionService.ElliottWaveStructure structure) {
        ElliottWaveDetectionService.ElliottWavePoint first = structure.points().getFirst();
        ElliottWaveDetectionService.ElliottWavePoint last = structure.points().getLast();
        return structure.direction() + ':' + first.timestamp() + ':' + last.label() + ':' + last.timestamp();
    }

    public record ElliottWavePointView(String label, Long timestamp, double price, String pivotType) {
    }

    public record CandlePageResponse(List<CandleResponse> candles,
                                     Long nextCursor,
                                     boolean hasMore,
                                     String source,
                                     String failureMessage) {
    }

    public record ElliottWaveOverlay(String interval,
                                     String labelStyle,
                                     String structureId,
                                     String cycleKey,
                                     String direction,
                                     boolean correctionComplete,
                                     List<ElliottWavePointView> points,
                                     Long confirmationTimestamp,
                                     int qualityScore,
                                     double waveTwoRetracement,
                                     boolean deepWaveTwo,
                                     double waveThreeToOneRatio,
                                     double waveFourRetracement,
                                     ElliottWaveDetectionService.ImpulseVariant impulseVariant,
                                     ElliottWaveDetectionService.CorrectionVariant correctionVariant,
                                     double correctionRetracement,
                                     double waveCToARatio,
                                     List<String> qualityWarnings) {
    }

    public record ElliottWaveHistoryOverlay(String interval,
                                             String labelStyle,
                                             Long fromTimestamp,
                                             List<ElliottWaveOverlay> structures) {
    }

    public record HarmonicHistoryOverlay(
            String interval,
            Long fromTimestamp,
            String ruleVersion,
            List<HarmonicPatternDetectionService.HarmonicFormation> formations) {
    }
}
