package org.example.stockwatch247.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.example.stockwatch247.market.MarketIndexCatalog;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.MarketDataProvider;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Service
public class TwelveDataService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TwelveDataService.class);
    private static final DateTimeFormatter PROVIDER_DATE_TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC);
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final StockAssetRepository stockAssetRepository;
    private final ProviderSymbolRegistry providerSymbolRegistry;
    private final String apiKey;
    private final String baseUrl;
    private final TickerSearchIndex tickerSearchIndex = new TickerSearchIndex();
    private final BoundedTtlCache<String, List<Map<String, Object>>> searchCache =
            new BoundedTtlCache<>(1_000, 86_400);

    @Autowired
    public TwelveDataService(RestTemplate restTemplate,
                             ObjectMapper objectMapper,
                             StockAssetRepository stockAssetRepository,
                             ProviderSymbolRegistry providerSymbolRegistry,
                             @Value("${twelve-data.api-key:${TWELVE_DATA_API_KEY:}}") String apiKey,
                             @Value("${twelve-data.base-url:https://api.twelvedata.com}") String baseUrl) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.stockAssetRepository = stockAssetRepository;
        this.providerSymbolRegistry = providerSymbolRegistry;
        this.apiKey = apiKey;
        this.baseUrl = stripTrailingSlash(baseUrl);
    }

    TwelveDataService(RestTemplate restTemplate,
                      ObjectMapper objectMapper,
                      StockAssetRepository stockAssetRepository,
                      String apiKey,
                      String baseUrl) {
        this(restTemplate, objectMapper, stockAssetRepository, null, apiKey, baseUrl);
    }

    /** Decision of 2026-12-20: Yahoo Finance's search when Twelve Data's can't answer. */
    private YahooFinanceService yahooFinanceService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void useYahooFinance(YahooFinanceService yahooFinanceService) {
        this.yahooFinanceService = yahooFinanceService;
    }

    @PostConstruct
    void initializeTickerSearchIndex() {
        refreshTickerSearchIndex();
    }

    private volatile long indexedAssetCount = -1;
    private volatile long indexBuiltAtNanos;

    @Scheduled(fixedDelayString = "${market-search.index-refresh-ms:60000}")
    void refreshTickerSearchIndex() {
        // Reload when listings were added, or every ten minutes for metadata corrections.
        long count = stockAssetRepository.count();
        boolean stale = System.nanoTime() - indexBuiltAtNanos > java.util.concurrent.TimeUnit.MINUTES.toNanos(10);
        if (count == indexedAssetCount && !stale) return;
        // Placeholders created for tickers nobody could price are not offered to other users.
        tickerSearchIndex.rebuild(stockAssetRepository.findAll().stream()
                .filter(asset -> asset.hasConfirmedListing() || asset.getMarketDataVerifiedAt() != null)
                .toList());
        indexedAssetCount = count;
        indexBuiltAtNanos = System.nanoTime();
    }

    public List<MarketDataBar> getTimeSeries(String rawSymbol, String interval, int outputSize) {
        return requestTimeSeries(rawSymbol, interval, outputSize, null);
    }

    public List<MarketDataBar> getTimeSeriesBefore(String rawSymbol,
                                                   String interval,
                                                   int outputSize,
                                                   long beforeExclusive) {
        if (beforeExclusive <= 0L) {
            throw new IllegalArgumentException("Invalid historical candle cursor.");
        }
        return requestTimeSeries(rawSymbol, interval, outputSize, beforeExclusive);
    }

    private List<MarketDataBar> requestTimeSeries(String rawSymbol,
                                                  String interval,
                                                  int outputSize,
                                                  Long beforeExclusive) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        ProviderSymbolRegistry.ProviderSymbolReference providerReference = providerReference(symbol, null);
        UriComponentsBuilder uriBuilder = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/time_series")
                .queryParam("symbol", providerReference.symbol())
                .queryParam("interval", interval)
                .queryParam("outputsize", outputSize)
                .queryParam("format", "JSON")
                .queryParam("timezone", "UTC")
                .queryParam("adjust", "splits");
        if (providerReference.micCode() != null) {
            uriBuilder.queryParam("mic_code", providerReference.micCode());
        }
        if (beforeExclusive != null) {
            String endDate = PROVIDER_DATE_TIME.format(
                    Instant.ofEpochSecond(beforeExclusive).minusSeconds(1L));
            uriBuilder.queryParam("end_date", endDate);
        }
        URI uri = uriBuilder
                .build()
                .encode()
                .toUri();

        JsonNode root = query(uri);
        String responseMic = normalizeMic(root.path("meta").path("mic_code").asText(""));
        if (providerReference.micCode() != null && responseMic != null
                && !providerReference.micCode().equalsIgnoreCase(responseMic)) {
            throw new IllegalStateException("Twelve Data returned a different exchange than requested.");
        }
        rejectConflictingListing(symbol, root.path("meta"));
        updateAssetFromMeta(symbol, providerReference.symbol(), root.path("meta"));
        JsonNode values = root.path("values");
        if (!values.isArray()) {
            return List.of();
        }

        java.util.ArrayList<MarketDataBar> bars = new java.util.ArrayList<>();
        for (JsonNode value : values) {
            Optional<MarketDataBar> bar = toBar(providerReference.symbol(), interval, value);
            bar.filter(candidate -> beforeExclusive == null || candidate.timestamp() < beforeExclusive)
                    .ifPresent(bars::add);
        }
        return bars;
    }

    /**
     * A same-named listing in another currency is a different instrument. Mixing its candles into
     * an established series would create fake price jumps, so the request falls back instead.
     */
    private void rejectConflictingListing(String symbol, JsonNode meta) {
        String responseCurrency = normalizeSymbol(meta.path("currency").asText(""));
        if (responseCurrency.isBlank()) return;
        stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).ifPresent(asset -> {
            boolean established = asset.hasConfirmedListing();
            String expected = normalizeSymbol(asset.getCurrency());
            if (established && !expected.isBlank() && !expected.equals(responseCurrency)) {
                throw new IllegalStateException("Twelve Data returned a " + responseCurrency
                        + " listing for a " + expected + " instrument.");
            }
        });
    }

    public StockAsset refreshStockAssetMetadata(String rawSymbol) {
        return refreshStockAssetMetadata(rawSymbol, null);
    }

    public StockAsset refreshStockAssetMetadata(String rawSymbol, String rawMicCode) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        String selectedMic = SecurityInputValidator.requireOptionalMicCode(rawMicCode);

        Optional<MarketIndexCatalog.IndexDefinition> knownIndex = MarketIndexCatalog.findBySymbol(symbol);
        if (knownIndex.isPresent()) {
            MarketIndexCatalog.IndexDefinition index = knownIndex.get();
            return upsertStockAsset(index.symbol(), index.name(), index.exchange(), index.currency(),
                    InstrumentType.INDEX);
        }

        try {
            Optional<StockAsset> seriesAsset = findTimeSeriesMetaAsset(symbol, selectedMic);
            if (seriesAsset.isPresent()) {
                return seriesAsset.get();
            }
        } catch (RuntimeException e) {
            log.warn("Twelve Data time-series metadata unavailable for " + symbol + ": " + e.getMessage());
        }

        try {
            Optional<StockAsset> providerAsset = findProviderAsset(symbol, selectedMic);
            if (providerAsset.isPresent()) {
                return providerAsset.get();
            }
        } catch (RuntimeException e) {
            log.warn("Twelve Data metadata refresh unavailable for " + symbol + ": " + e.getMessage());
        }

        return stockAssetRepository.findByTickerSymbolIgnoreCase(symbol)
                .orElseGet(() -> upsertStockAsset(symbol, symbol, "UNKNOWN", "USD"));
    }

    public Optional<TwelveDataQuote> getQuote(String rawSymbol) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        ProviderSymbolRegistry.ProviderSymbolReference providerReference = providerReference(symbol, null);
        URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/quote")
                .queryParam("symbol", providerReference.symbol())
                .queryParamIfPresent("mic_code", Optional.ofNullable(providerReference.micCode()))
                .build()
                .encode()
                .toUri();

        JsonNode root = query(uri);
        if (root.path("close").isMissingNode()) {
            return Optional.empty();
        }

        rememberProviderSymbol(symbol,
                normalizeSymbol(defaultIfBlank(root.path("symbol").asText(""), providerReference.symbol())),
                providerReference.micCode(),
                "QUOTE_SUCCESS");
        long sessionTimestamp = root.path("timestamp").asLong(Instant.now().getEpochSecond());
        return Optional.of(new TwelveDataQuote(
                symbol,
                parseDouble(root.path("close").asText("0")),
                parseDouble(root.path("percent_change").asText("0")),
                sessionTimestamp,
                root.path("is_market_open").isBoolean() ? root.path("is_market_open").asBoolean() : null,
                root.path("last_quote_at").asLong(sessionTimestamp)
        ));
    }

    public List<Map<String, Object>> searchSymbols(String rawQuery) {
        String query = normalizeSymbol(SecurityInputValidator.requireSearchQuery(rawQuery));
        if (query.isBlank()) {
            return List.of();
        }

        List<Map<String, Object>> builtInMatches = tickerSearchIndex.search(query, 8);
        // Typing into the search box must not spend the shared provider allowance when the
        // local index already answers the question.
        if (query.length() < 2 || builtInMatches.size() >= 3) {
            return builtInMatches;
        }

        long now = Instant.now().getEpochSecond();
        List<Map<String, Object>> cached = searchCache.get(query, now);
        if (cached != null) {
            return cached;
        }

        List<Map<String, Object>> results = builtInMatches;
        try {
            URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                    .path("/symbol_search")
                    .queryParam("symbol", query)
                    .build()
                    .encode()
                    .toUri();
            JsonNode data = query(uri).path("data");
            if (!data.isArray()) {
                results = mergeSuggestions(builtInMatches, yahooSuggestions(query));
            } else {
                Map<String, ProviderAssetCandidate> bestByListing = new LinkedHashMap<>();
                for (JsonNode item : data) {
                    String symbol = validProviderSymbol(item.path("symbol").asText(""));
                    if (symbol == null) {
                        continue;
                    }
                    ProviderAssetCandidate candidate = toCandidate(symbol, item);
                    String listingKey = symbol + '|' + defaultIfBlank(candidate.micCode(), candidate.exchange());
                    bestByListing.merge(listingKey, candidate, (existing, replacement) ->
                            candidateRank(query, replacement) < candidateRank(query, existing) ? replacement : existing);
                }
                List<Map<String, Object>> providerMatches = bestByListing.values().stream()
                        .sorted(Comparator.comparingInt(candidate -> candidateRank(query, candidate)))
                        .limit(8)
                        .map(this::toSuggestion)
                        .toList();
                results = mergeSuggestions(builtInMatches, providerMatches);
            }
        } catch (RuntimeException e) {
            log.warn("Twelve Data symbol search unavailable: " + e.getMessage());
            results = mergeSuggestions(builtInMatches, yahooSuggestions(query));
        }

        searchCache.put(query, results, now);
        return results;
    }

    private List<Map<String, Object>> yahooSuggestions(String query) {
        if (yahooFinanceService == null) return List.of();
        try {
            return yahooFinanceService.searchSymbols(query);
        } catch (RuntimeException e) {
            log.warn("Yahoo Finance symbol search unavailable: " + e.getMessage());
            return List.of();
        }
    }

    public List<Map<String, Object>> searchLocalSymbols(String rawQuery) {
        String query = normalizeSymbol(SecurityInputValidator.requireSearchQuery(rawQuery));
        return tickerSearchIndex.search(query, 8);
    }

    public StockAsset upsertStockAsset(String rawSymbol, String companyName, String exchange, String currency) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        InstrumentType inferredType = MarketIndexCatalog.isIndexSymbol(symbol)
                ? InstrumentType.INDEX
                : InstrumentType.EQUITY;
        return upsertStockAsset(symbol, companyName, exchange, currency, inferredType);
    }

    public StockAsset upsertStockAsset(String rawSymbol,
                                       String companyName,
                                       String exchange,
                                       String currency,
                                       InstrumentType instrumentType) {
        return upsertStockAsset(rawSymbol, companyName, exchange, currency, instrumentType,
                null, null, null, null, null, null);
    }

    private StockAsset upsertStockAsset(String rawSymbol,
                                        String companyName,
                                        String exchange,
                                        String currency,
                                        InstrumentType instrumentType,
                                        String micCode,
                                        String country,
                                        String figi,
                                        String isin,
                                        String providerSymbol,
                                        String resolutionSource) {
        String symbol = SecurityInputValidator.requireMarketSymbol(rawSymbol);
        Optional<StockAsset> existing = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol);
        StockAsset asset = existing.orElseGet(StockAsset::new);

        asset.setTickerSymbol(symbol);
        // Time-series metadata names no company and an exchange only sometimes. A missing value keeps what
        // an earlier lookup stored, so a candle sync cannot turn "Apple Inc." back into "AAPL".
        String safeName = safeProviderText(companyName, symbol, 255);
        if (!safeName.equalsIgnoreCase(symbol) || !StockAsset.hasRealName(asset)) asset.setCompanyName(safeName);
        String safeExchange = safeProviderText(exchange, "UNKNOWN", 255);
        if (!"UNKNOWN".equalsIgnoreCase(safeExchange) || asset.getExchange() == null || asset.getExchange().isBlank()) {
            asset.setExchange(safeExchange);
        }
        String safeCurrency = normalizeSymbol(defaultIfBlank(currency, "USD"));
        asset.setCurrency(safeCurrency.matches("[A-Z0-9]{1,10}") ? safeCurrency : "USD");
        InstrumentType resolvedType = MarketIndexCatalog.isIndexSymbol(symbol)
                ? InstrumentType.INDEX
                : instrumentType;
        if (resolvedType == null || resolvedType == InstrumentType.OTHER) {
            resolvedType = asset.getInstrumentType() == null ? InstrumentType.EQUITY : asset.getInstrumentType();
        }
        asset.setInstrumentType(resolvedType);

        String safeMic = normalizeMic(micCode);
        if (safeMic != null) {
            asset.setMicCode(safeMic);
        }
        if (country != null && !country.isBlank()) {
            asset.setCountry(safeProviderText(country, "", 100));
        }
        String safeFigi = safeIdentifier(figi, "[A-Z0-9]{12,32}");
        if (safeFigi != null) {
            asset.setFigi(safeFigi);
        }
        String safeIsin = safeIdentifier(isin, "[A-Z]{2}[A-Z0-9]{10,14}");
        if (safeIsin != null) {
            asset.setIsin(safeIsin);
        }

        StockAsset saved = stockAssetRepository.save(asset);
        if (providerSymbol != null && !providerSymbol.isBlank()) {
            rememberProviderSymbol(saved, providerSymbol, safeMic, resolutionSource);
        }
        return saved;
    }

    public String normalizeSymbol(String symbol) {
        return symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
    }

    @Value("${twelve-data.enabled:true}")
    private boolean providerEnabled = true;
    private MarketDataProviderRequestBudget requestBudget;
    @Autowired
    void setRequestBudget(MarketDataProviderRequestBudget requestBudget) { this.requestBudget = requestBudget; }

    private final BoundedTtlCache<String, Boolean> unavailableListings = new BoundedTtlCache<>(2048, 21_600);

    private JsonNode query(URI uri) {
        if (!providerEnabled) throw new IllegalStateException("Twelve Data is disabled.");
        validateApiKey();
        var parameters = org.springframework.web.util.UriComponentsBuilder.fromUri(uri).build().getQueryParams();
        String listing = parameters.getFirst("symbol") + ":" + parameters.getFirst("mic_code");
        boolean series = uri.getPath().endsWith("/time_series");
        if (series && unavailableListings.get(listing, java.time.Instant.now().getEpochSecond()) != null)
            throw new IllegalStateException("Twelve Data listing coverage is unavailable; revalidation is deferred for up to six hours.");
        if (requestBudget != null) requestBudget.reserveTwelveDataRequest();
        try {
            // The key goes in the Authorization header, never the URL, so it stays out of proxy and access logs.
            String response = restTemplate.exchange(org.springframework.http.RequestEntity.get(uri)
                    .header(org.springframework.http.HttpHeaders.AUTHORIZATION, "apikey " + apiKey)
                    .build(), String.class).getBody();
            JsonNode root = objectMapper.readTree(response);
            failOnApiError(root);
            return root;
        } catch (RestClientResponseException e) {
            if (series && e.getStatusCode().value() == 404 && persistentCoverageFailure(e.getResponseBodyAsString()))
                unavailableListings.put(listing, true, java.time.Instant.now().getEpochSecond());
            if (requestBudget != null) requestBudget.recordTwelveDataFailure(describeHttpError(e));
            throw new IllegalStateException("Twelve Data request failed: " + describeHttpError(e), e);
        } catch (RestClientException e) {
            throw new IllegalStateException(
                    "Twelve Data response could not be read: " + describeClientFailure(e), e);
        } catch (RuntimeException e) {
            if (series && persistentCoverageFailure(e.getMessage()))
                unavailableListings.put(listing, true, java.time.Instant.now().getEpochSecond());
            if (requestBudget != null) requestBudget.recordTwelveDataFailure(e.getMessage());
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Twelve Data response could not be parsed: " + describeClientFailure(e), e);
        }
    }

    private static boolean persistentCoverageFailure(String message) {
        if (message == null) return false;
        String normalized = message.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("available starting with") || normalized.contains("symbol")
                && normalized.contains("missing or invalid");
    }

    private void failOnApiError(JsonNode root) {
        if (root == null || root.isMissingNode()) {
            throw new IllegalStateException("Twelve Data returned an empty response.");
        }
        String status = root.path("status").asText("");
        if ("error".equalsIgnoreCase(status)) {
            throw new IllegalStateException(root.path("message").asText("Twelve Data request failed."));
        }
    }

    private Optional<MarketDataBar> toBar(String fallbackSymbol, String interval, JsonNode value) {
        String datetime = value.path("datetime").asText("");
        if (datetime.isBlank()) {
            return Optional.empty();
        }

        // Missing prices must never become zero-priced candles.
        double open = parsePrice(value.path("open"));
        double high = parsePrice(value.path("high"));
        double low = parsePrice(value.path("low"));
        double close = parsePrice(value.path("close"));
        if (!MarketDataBar.validPrices(open, high, low, close)) {
            return Optional.empty();
        }
        return Optional.of(new MarketDataBar(
                normalizeSymbol(fallbackSymbol),
                canonicalTimestamp(parseTimestamp(datetime), interval),
                open, high, low, close,
                Math.max(0L, parseLong(value.path("volume").asText("0")))
        ));
    }

    private double parsePrice(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return Double.NaN;
        String text = node.asText("").trim();
        if (text.isEmpty()) return Double.NaN;
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private Optional<StockAsset> findProviderAsset(String symbol, String selectedMic) {
        var reference = providerReference(symbol, selectedMic);
        URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/symbol_search")
                .queryParam("symbol", reference.symbol())
                .build()
                .encode()
                .toUri();
        JsonNode data = query(uri).path("data");
        if (!data.isArray()) {
            return Optional.empty();
        }

        java.util.ArrayList<ProviderAssetCandidate> candidates = new java.util.ArrayList<>();
        for (JsonNode item : data) {
            String providerSymbol = validProviderSymbol(item.path("symbol").asText(""));
            if (providerSymbol == null) {
                continue;
            }
            candidates.add(toCandidate(providerSymbol, item));
        }

        return candidates.stream()
                .filter(candidate -> reference.micCode() == null
                        || reference.micCode().equalsIgnoreCase(candidate.micCode()))
                .min(Comparator.comparingInt(candidate -> candidateRank(reference.symbol(), reference.micCode(), candidate)))
                .map(candidate -> upsertStockAsset(
                        symbol,
                        candidate.name(),
                        candidate.exchange(),
                        candidate.currency(),
                        candidate.instrumentType(),
                        candidate.micCode(),
                        candidate.country(),
                        candidate.figi(),
                        candidate.isin(),
                        candidate.symbol(),
                        "SYMBOL_SEARCH"
                ));
    }

    private Map<String, Object> toSuggestion(JsonNode item) {
        String symbol = normalizeSymbol(item.path("symbol").asText(""));
        return toSuggestion(toCandidate(symbol, item));
    }

    private Map<String, Object> toSuggestion(ProviderAssetCandidate candidate) {
        Map<String, Object> suggestion = new HashMap<>();
        suggestion.put("symbol", org.example.stockwatch247.market.MarketListingSymbols.canonical(candidate.symbol(), candidate.micCode()));
        suggestion.put("name", candidate.name());
        suggestion.put("region", candidate.exchange());
        suggestion.put("micCode", defaultIfBlank(candidate.micCode(), ""));
        suggestion.put("country", defaultIfBlank(candidate.country(), ""));
        suggestion.put("currency", candidate.currency());
        suggestion.put("instrumentType", candidate.instrumentType().name());
        suggestion.put("provider", MarketDataProvider.TWELVE_DATA.name());
        suggestion.put("initials", initials(candidate.symbol()));
        return suggestion;
    }

    private ProviderAssetCandidate toCandidate(String symbol, JsonNode item) {
        return new ProviderAssetCandidate(
                symbol,
                defaultIfBlank(item.path("instrument_name").asText(""), symbol),
                defaultIfBlank(item.path("exchange").asText(""), item.path("mic_code").asText("UNKNOWN")),
                item.path("mic_code").asText(""),
                item.path("country").asText(""),
                defaultIfBlank(item.path("currency").asText(""), "USD"),
                instrumentTypeFor(symbol, defaultIfBlank(
                        item.path("instrument_type").asText(""), item.path("type").asText(""))),
                defaultIfBlank(item.path("figi_code").asText(""), item.path("figi").asText("")),
                item.path("isin").asText("")
        );
    }

    private String validProviderSymbol(String rawSymbol) {
        try {
            return SecurityInputValidator.requireMarketSymbol(rawSymbol);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String safeProviderText(String rawValue, String fallback, int maximumLength) {
        String value = defaultIfBlank(rawValue, fallback).replaceAll("\\p{Cntrl}", " ").trim();
        if (value.isBlank()) {
            value = fallback;
        }
        return value.length() <= maximumLength ? value : value.substring(0, maximumLength);
    }

    private Optional<StockAsset> findTimeSeriesMetaAsset(String symbol, String selectedMic) {
        ProviderSymbolRegistry.ProviderSymbolReference providerReference = providerReference(symbol, selectedMic);
        UriComponentsBuilder uriBuilder = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/time_series")
                .queryParam("symbol", providerReference.symbol())
                .queryParam("interval", "1day")
                .queryParam("outputsize", 1)
                .queryParam("format", "JSON");
        if (providerReference.micCode() != null) {
            uriBuilder.queryParam("mic_code", providerReference.micCode());
        }
        URI uri = uriBuilder
                .build()
                .encode()
                .toUri();

        JsonNode meta = query(uri).path("meta");
        if (meta == null || meta.isMissingNode() || meta.path("currency").asText("").isBlank()) {
            return Optional.empty();
        }

        return Optional.of(upsertStockAsset(
                symbol,
                meta.path("name").asText(""),
                defaultIfBlank(meta.path("exchange").asText(""), meta.path("mic_code").asText("UNKNOWN")),
                meta.path("currency").asText(),
                instrumentTypeFor(symbol, defaultIfBlank(
                        meta.path("instrument_type").asText(""), meta.path("type").asText(""))),
                defaultIfBlank(meta.path("mic_code").asText(""), providerReference.micCode()),
                meta.path("country").asText(""),
                defaultIfBlank(meta.path("figi_code").asText(""), meta.path("figi").asText("")),
                meta.path("isin").asText(""),
                normalizeSymbol(defaultIfBlank(meta.path("symbol").asText(""), providerReference.symbol())),
                "TIME_SERIES_META"
        ));
    }

    private void updateAssetFromMeta(String canonicalSymbol, String requestedProviderSymbol, JsonNode meta) {
        if (meta == null || meta.isMissingNode()) {
            return;
        }

        String providerSymbol = normalizeSymbol(defaultIfBlank(
                meta.path("symbol").asText(""), requestedProviderSymbol));
        if (providerSymbol.isBlank()) {
            return;
        }

        String name = meta.path("name").asText("");
        String exchange = defaultIfBlank(meta.path("exchange").asText(""), meta.path("mic_code").asText("UNKNOWN"));
        String currency = defaultIfBlank(meta.path("currency").asText(""), "");
        if (currency.isBlank()) {
            return;
        }

        upsertStockAsset(canonicalSymbol, name, exchange, currency,
                instrumentTypeFor(canonicalSymbol, defaultIfBlank(
                        meta.path("instrument_type").asText(""), meta.path("type").asText(""))),
                meta.path("mic_code").asText(""),
                meta.path("country").asText(""),
                defaultIfBlank(meta.path("figi_code").asText(""), meta.path("figi").asText("")),
                meta.path("isin").asText(""),
                providerSymbol,
                "TIME_SERIES_META");
    }

    private Map<String, Object> toSuggestion(StockAsset asset) {
        String symbol = normalizeSymbol(asset.getTickerSymbol());
        Map<String, Object> suggestion = new HashMap<>();
        suggestion.put("symbol", symbol);
        suggestion.put("name", defaultIfBlank(asset.getCompanyName(), symbol));
        suggestion.put("region", defaultIfBlank(asset.getExchange(), "UNKNOWN"));
        suggestion.put("micCode", defaultIfBlank(asset.getMicCode(), ""));
        suggestion.put("country", defaultIfBlank(asset.getCountry(), ""));
        suggestion.put("currency", defaultIfBlank(asset.getCurrency(), "USD"));
        suggestion.put("instrumentType", asset.getInstrumentType() == null
                ? InstrumentType.EQUITY.name()
                : asset.getInstrumentType().name());
        suggestion.put("initials", initials(symbol));
        return suggestion;
    }

    private Map<String, Object> toSuggestion(MarketIndexCatalog.IndexDefinition index) {
        Map<String, Object> suggestion = new HashMap<>();
        suggestion.put("symbol", index.symbol());
        suggestion.put("name", index.name());
        suggestion.put("region", index.exchange());
        suggestion.put("micCode", "");
        suggestion.put("country", "");
        suggestion.put("currency", index.currency());
        suggestion.put("instrumentType", InstrumentType.INDEX.name());
        suggestion.put("initials", initials(index.symbol()));
        return suggestion;
    }

    @SafeVarargs
    private final List<Map<String, Object>> mergeSuggestions(List<Map<String, Object>>... groups) {
        Map<String, Map<String, Object>> bySymbol = new LinkedHashMap<>();
        for (List<Map<String, Object>> group : groups) {
            for (Map<String, Object> suggestion : group) {
                String symbol = String.valueOf(suggestion.getOrDefault("symbol", ""));
                String micCode = String.valueOf(suggestion.getOrDefault("micCode", ""));
                if (!symbol.isBlank()) {
                    String genericKey = symbol + '|';
                    if (!micCode.isBlank() && bySymbol.containsKey(genericKey)) {
                        // Enrich the existing local/catalog result without moving it behind
                        // lower-ranked provider matches in the insertion-ordered map.
                        bySymbol.put(genericKey, suggestion);
                        continue;
                    }
                    bySymbol.putIfAbsent(symbol + '|' + micCode, suggestion);
                }
            }
        }
        return bySymbol.values().stream().limit(8).toList();
    }

    private InstrumentType instrumentTypeFor(String symbol, String providerValue) {
        if (MarketIndexCatalog.isIndexSymbol(symbol)) {
            return InstrumentType.INDEX;
        }
        return InstrumentType.fromProviderValue(providerValue);
    }

    private long parseTimestamp(String datetime) {
        String normalized = datetime.contains(" ")
                ? datetime.replace(' ', 'T')
                : datetime;
        if (!normalized.contains("T")) {
            normalized = normalized + "T00:00:00";
        }
        return java.time.LocalDateTime.parse(normalized)
                .atZone(java.time.ZoneOffset.UTC)
                .toEpochSecond();
    }

    private long canonicalTimestamp(long timestamp, String interval) {
        LocalDate date = Instant.ofEpochSecond(timestamp).atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate canonicalDate = switch (interval) {
            case "1day" -> date;
            case "1week" -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "1month" -> date.withDayOfMonth(1);
            default -> null;
        };
        return canonicalDate == null
                ? timestamp
                : canonicalDate.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    private double parseDouble(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private void validateApiKey() {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Twelve Data API key is not configured.");
        }
    }

    private String describeHttpError(RestClientResponseException e) {
        String response = e.getResponseBodyAsString();
        if (response == null || response.isBlank()) {
            return e.getStatusCode().value() + " " + e.getStatusText();
        }
        return e.getStatusCode().value() + " " + sanitizeDiagnostic(response);
    }

    private String describeClientFailure(Throwable failure) {
        Throwable rootCause = failure;
        while (rootCause.getCause() != null && rootCause.getCause() != rootCause) {
            rootCause = rootCause.getCause();
        }

        String type = rootCause.getClass().getSimpleName();
        String message = sanitizeDiagnostic(rootCause.getMessage());
        return message.isBlank() ? type : type + ": " + message;
    }

    private String sanitizeDiagnostic(String message) {
        if (message == null || message.isBlank()) {
            return "";
        }
        String sanitized = message.replaceAll("(?i)(apikey=)[^&\\s\\\"]+", "$1[redacted]");
        if (apiKey != null && !apiKey.isBlank()) {
            sanitized = sanitized.replace(apiKey, "[redacted]");
        }
        sanitized = sanitized.replaceAll("\\s+", " ").trim();
        return sanitized.length() <= 300 ? sanitized : sanitized.substring(0, 297) + "...";
    }

    private String stripTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private String initials(String symbol) {
        String displaySymbol = symbol.startsWith("^") ? symbol.substring(1) : symbol;
        return displaySymbol.length() > 1 ? displaySymbol.substring(0, 2) : displaySymbol;
    }

    private int candidateRank(String requestedSymbol, ProviderAssetCandidate candidate) {
        return candidateRank(requestedSymbol, null, candidate);
    }

    private int candidateRank(String requestedSymbol,
                              String selectedMic,
                              ProviderAssetCandidate candidate) {
        int rank = 0;
        if (!candidate.symbol().equals(requestedSymbol)) {
            rank += 100;
        }
        if (selectedMic != null && !selectedMic.equalsIgnoreCase(candidate.micCode())) {
            rank += 1_000;
        }
        if (isPlainTicker(requestedSymbol) && !isUsExchange(candidate.exchange())) {
            rank += 10;
        }
        if (isPlainTicker(requestedSymbol) && "USD".equalsIgnoreCase(candidate.currency())) {
            rank -= 3;
        }
        return rank;
    }

    private ProviderSymbolRegistry.ProviderSymbolReference providerReference(String canonicalSymbol,
                                                                              String selectedMic) {
        String mic = normalizeMic(selectedMic);
        Optional<StockAsset> asset = stockAssetRepository.findByTickerSymbolIgnoreCase(canonicalSymbol);
        if (providerSymbolRegistry != null && asset.isPresent()) {
            Optional<ProviderSymbolRegistry.ProviderSymbolReference> alias = providerSymbolRegistry.find(
                    asset.get(), MarketDataProvider.TWELVE_DATA);
            if (alias.isPresent()) {
                ProviderSymbolRegistry.ProviderSymbolReference reference = alias.get();
                return new ProviderSymbolRegistry.ProviderSymbolReference(
                        reference.symbol(),
                        mic == null ? reference.micCode() : mic
                );
            }
        }
        if (mic == null && asset.isPresent()) {
            mic = normalizeMic(asset.get().getMicCode());
        }
        String listingMic = org.example.stockwatch247.market.MarketListingSymbols.mic(canonicalSymbol);
        return new ProviderSymbolRegistry.ProviderSymbolReference(
                listingMic == null ? canonicalSymbol : org.example.stockwatch247.market.MarketListingSymbols.localSymbol(canonicalSymbol),
                mic == null ? listingMic : mic);
    }

    private void rememberProviderSymbol(String canonicalSymbol,
                                        String providerSymbol,
                                        String micCode,
                                        String resolutionSource) {
        stockAssetRepository.findByTickerSymbolIgnoreCase(canonicalSymbol)
                .ifPresent(asset -> rememberProviderSymbol(
                        asset, providerSymbol, micCode, resolutionSource));
    }

    private void rememberProviderSymbol(StockAsset asset,
                                        String providerSymbol,
                                        String micCode,
                                        String resolutionSource) {
        if (providerSymbolRegistry != null) {
            providerSymbolRegistry.remember(
                    asset,
                    MarketDataProvider.TWELVE_DATA,
                    providerSymbol,
                    micCode,
                    resolutionSource
            );
        }
    }

    private String normalizeMic(String rawMic) {
        String mic = normalizeSymbol(rawMic);
        return mic.matches("[A-Z0-9]{4,12}") ? mic : null;
    }

    private String safeIdentifier(String rawIdentifier, String pattern) {
        String identifier = normalizeSymbol(rawIdentifier);
        return identifier.matches(pattern) ? identifier : null;
    }

    private boolean isPlainTicker(String symbol) {
        return symbol != null && symbol.matches("[A-Z0-9-]+");
    }

    private boolean isUsExchange(String exchange) {
        String normalized = normalizeSymbol(exchange);
        return normalized.contains("NASDAQ")
                || normalized.contains("NYSE")
                || normalized.contains("AMEX")
                || normalized.contains("CBOE")
                || normalized.contains("IEX")
                || normalized.contains("OTC");
    }

    /**
     * {@code marketOpen} is null when the provider did not say whether the exchange is trading.
     * {@code timestamp} is the quote's session candle; {@code quotedAt} is when the price was last updated.
     */
    public record TwelveDataQuote(String symbol, double price, double percentChange, long timestamp, Boolean marketOpen,
                                  long quotedAt) {
        public TwelveDataQuote(String symbol, double price, double percentChange, long timestamp, Boolean marketOpen) {
            this(symbol, price, percentChange, timestamp, marketOpen, timestamp);
        }

        public TwelveDataQuote(String symbol, double price, double percentChange, long timestamp) {
            this(symbol, price, percentChange, timestamp, null);
        }
    }

    private record ProviderAssetCandidate(String symbol,
                                          String name,
                                          String exchange,
                                          String micCode,
                                          String country,
                                          String currency,
                                          InstrumentType instrumentType,
                                          String figi,
                                          String isin) {
    }
}
