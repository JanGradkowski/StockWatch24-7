package org.example.stockwatch247.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.VirtualTrade;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.model.enums.VirtualTradeSide;
import org.example.stockwatch247.model.enums.VirtualTradeStatus;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.VirtualTradeRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class VirtualTradeService {
    private VirtualTradeArchiveQuery archiveQuery;
    @org.springframework.beans.factory.annotation.Autowired
    void setArchiveQuery(VirtualTradeArchiveQuery archiveQuery) { this.archiveQuery = archiveQuery; }

    private static final MathContext MONEY_CONTEXT = new MathContext(18, RoundingMode.HALF_UP);
    private static final BigDecimal MAX_SIZE = new BigDecimal("1000000000000");
    private static final String SNAPSHOT_VERSION = "TECHNICAL_OUTLOOK_V1";

    private final VirtualTradeRepository tradeRepository;
    private final StockAssetRepository stockAssetRepository;
    private final CandleRepository candleRepository;
    private final LivePricingService livePricingService;
    private final TechnicalOutlookService outlookService;
    private final ObjectMapper objectMapper;
    private static final Duration MAX_LIVE_QUOTE_AGE = Duration.ofMinutes(20);
    private CandleCompletionService completion;
    private java.time.Clock clock = java.time.Clock.systemUTC();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCompletion(CandleCompletionService completion) { this.completion = completion; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setClock(java.time.Clock clock) { this.clock = clock; }

    private org.example.stockwatch247.repository.AlertEventRepository alertEvents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAlertEvents(org.example.stockwatch247.repository.AlertEventRepository alertEvents) { this.alertEvents = alertEvents; }

    /** Opening and closing ask providers for a price and an outlook, so their transactions start only afterwards. */
    private org.springframework.transaction.support.TransactionOperations transactions =
            org.springframework.transaction.support.TransactionOperations.withoutTransaction();

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager manager) {
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    public VirtualTradeService(VirtualTradeRepository tradeRepository,
                               StockAssetRepository stockAssetRepository,
                               CandleRepository candleRepository,
                               LivePricingService livePricingService,
                               TechnicalOutlookService outlookService,
                               ObjectMapper objectMapper) {
        this.tradeRepository = tradeRepository;
        this.stockAssetRepository = stockAssetRepository;
        this.candleRepository = candleRepository;
        this.livePricingService = livePricingService;
        this.outlookService = outlookService;
        this.objectMapper = objectMapper;
    }

    public TradeView create(User user, String symbol, CreateCommand command) {
        String requestId = requireRequestId(command.clientRequestId());
        TradeView repeated = transactions.execute(status -> alreadyCreated(user, requestId));
        if (repeated != null) return repeated;
        VirtualTradeSide side = requireSide(command.side());
        Interval interval = Interval.parse(command.interval());
        StockAsset asset = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol)
                .orElseThrow(() -> new UserInputException(
                        "Open the stock workspace once so its market metadata can be resolved before creating a demo trade."));
        Quote quote = liveQuote(asset.getTickerSymbol());
        TechnicalOutlookService.OutlookView outlook = outlookService.getOutlook(
                user, asset.getTickerSymbol(), interval.apiValue());
        if (!outlook.available() || outlook.candleTimestamp() == null) {
            throw new ConflictException("Completed technical data is not available for this demo trade.");
        }
        return transactions.execute(status -> {
            // The same request may have been stored while the price was fetched.
            TradeView stored = alreadyCreated(user, requestId);
            return stored != null ? stored : store(user, asset, side, interval, command, requestId, quote, outlook);
        });
    }

    private TradeView alreadyCreated(User user, String requestId) {
        return tradeRepository.findByUserAndClientRequestId(user, requestId)
                .map(trade -> toTradeView(trade, cachedQuote(trade.getStockAsset().getTickerSymbol()))).orElse(null);
    }

    private TradeView store(User user, StockAsset asset, VirtualTradeSide side, Interval interval, CreateCommand command,
                            String requestId, Quote quote, TechnicalOutlookService.OutlookView outlook) {
        BigDecimal quantity = optionalPositive(command.quantity(), "Quantity");
        BigDecimal notional = optionalPositive(command.notionalValue(), "Virtual investment");
        if (quantity != null && notional != null) {
            throw new UserInputException("Choose either a quantity or a virtual investment amount, not both.");
        }
        if (quantity == null && notional != null) {
            quantity = notional.divide(quote.price(), 8, RoundingMode.HALF_UP);
        } else if (quantity != null) {
            notional = quantity.multiply(quote.price(), MONEY_CONTEXT).setScale(8, RoundingMode.HALF_UP);
        }

        BigDecimal stop = optionalPositive(command.stopPrice(), "Stop loss");
        BigDecimal target = optionalPositive(command.targetPrice(), "Target");
        requirePlanAround(side, quote.price(), stop, target);
        Long sourceSignal = sourceSignal(user, asset, command.sourceSignalId());

        Instant now = Instant.now();
        VirtualTrade trade = new VirtualTrade();
        trade.setUser(user);
        trade.setStopPrice(stop);
        trade.setTargetPrice(target);
        trade.setSourceAlertEventId(sourceSignal);
        trade.setStockAsset(asset);
        trade.setSide(side);
        trade.setStatus(VirtualTradeStatus.TRACKING);
        trade.setAnalysisInterval(interval.timeInterval());
        trade.setEntryPrice(quote.price());
        trade.setEntryAt(now);
        trade.setEntryQuoteTimestamp(quote.timestamp());
        trade.setEntryCandleTimestamp(outlook.candleTimestamp());
        trade.setEntryQuoteSource(quote.source());
        trade.setCurrency(asset.getCurrency() == null ? "USD" : asset.getCurrency());
        trade.setQuantity(quantity);
        trade.setNotionalValue(notional);
        trade.setEntrySnapshot(writeSnapshot(snapshot(outlook, now)));
        trade.setClientRequestId(requestId);
        trade.setCreatedAt(now);
        trade.setUpdatedAt(now);
        return toTradeView(tradeRepository.saveAndFlush(trade), quote);
    }

    public TradeView close(User user, Long tradeId) {
        VirtualTrade open = owned(user, tradeId);
        if (open.getStatus() == VirtualTradeStatus.CLOSED) {
            return toTradeView(open, exitQuote(open));
        }
        Quote quote = liveQuote(open.getStockAsset().getTickerSymbol());
        TechnicalOutlookService.OutlookView outlook = outlookService.getOutlook(
                user, open.getStockAsset().getTickerSymbol(), interval(open.getAnalysisInterval()));
        return transactions.execute(status -> close(user, tradeId, quote, outlook));
    }

    private TradeView close(User user, Long tradeId, Quote quote, TechnicalOutlookService.OutlookView outlook) {
        VirtualTrade trade = ownedForUpdate(user, tradeId);
        if (trade.getStatus() == VirtualTradeStatus.CLOSED) {
            // Its stop or target was reached while the price was fetched.
            return toTradeView(trade, exitQuote(trade));
        }
        Instant now = Instant.now();
        trade.setStatus(VirtualTradeStatus.CLOSED);
        trade.setExitReason("MANUAL");
        trade.setExitPrice(quote.price());
        trade.setExitAt(now);
        trade.setExitQuoteTimestamp(quote.timestamp());
        trade.setExitQuoteSource(quote.source());
        trade.setExitSnapshot(writeSnapshot(snapshot(outlook, now)));
        trade.setUpdatedAt(now);
        return toTradeView(tradeRepository.saveAndFlush(trade), quote);
    }

    @Transactional
    public void delete(User user, Long tradeId) {
        VirtualTrade trade = ownedForUpdate(user, tradeId);
        Instant deletedAt = Instant.now();
        trade.markDeleted(deletedAt);
        trade.setUpdatedAt(deletedAt);
        tradeRepository.saveAndFlush(trade);
    }

    @Transactional(readOnly = true)
    public List<TradeView> companyTrades(User user, String symbol) {
        StockAsset asset = stockAssetRepository.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (asset == null) return List.of();
        Quote quote = cachedQuote(asset.getTickerSymbol());
        return tradeRepository.findAllForUserAndStockAsset(user, asset).stream()
                .map(trade -> toTradeView(trade, trade.getStatus() == VirtualTradeStatus.CLOSED
                        ? exitQuote(trade) : quote))
                .toList();
    }

    @Transactional(readOnly = true)
    public ArchiveView archive(User user, String rawSort, String rawDirection) { return archive(user, rawSort, rawDirection, 0); }

    @Transactional(readOnly = true)
    public ArchiveView archive(User user, String rawSort, String rawDirection, int requestedPage) {
        String sort = normalizeSort(rawSort);
        String direction = "asc".equalsIgnoreCase(rawDirection) ? "asc" : "desc";
        if (archiveQuery != null) {
            var result = archiveQuery.page(user.getId(), sort, direction, requestedPage);
            var byId = result.ids().isEmpty() ? Map.<Long, VirtualTrade>of() : tradeRepository.findOwnedIds(result.ids(), user).stream()
                    .collect(java.util.stream.Collectors.toMap(VirtualTrade::getId, trade -> trade));
            Map<String, Quote> prices = new LinkedHashMap<>();
            var trades = result.ids().stream().map(byId::get).filter(java.util.Objects::nonNull)
                    .map(trade -> toTradeView(trade, trade.getStatus() == VirtualTradeStatus.CLOSED ? exitQuote(trade)
                            : prices.computeIfAbsent(trade.getStockAsset().getTickerSymbol(), this::cachedQuote))).toList();
            return new ArchiveView(trades, sort, direction, (int) result.count(), result.page(), result.pages());
        }
        Map<String, Quote> quotes = new LinkedHashMap<>();
        List<TradeView> trades = tradeRepository.findAllForUser(user).stream()
                .map(trade -> toTradeView(trade, trade.getStatus() == VirtualTradeStatus.CLOSED
                        ? exitQuote(trade)
                        : quotes.computeIfAbsent(trade.getStockAsset().getTickerSymbol(), this::cachedQuote)))
                .sorted(tradeComparator(sort, direction))
                .toList();
        return new ArchiveView(trades, sort, direction, trades.size());
    }

    public DetailView detail(User user, Long tradeId) {
        VirtualTrade trade = owned(user, tradeId);
        Quote currentQuote = trade.getStatus() == VirtualTradeStatus.CLOSED
                ? exitQuote(trade)
                : liveQuote(trade.getStockAsset().getTickerSymbol());
        TechnicalSnapshot entry = readSnapshot(trade.getEntrySnapshot());
        TechnicalSnapshot comparison;
        if (trade.getStatus() == VirtualTradeStatus.CLOSED && trade.getExitSnapshot() != null) {
            comparison = readSnapshot(trade.getExitSnapshot());
        } else {
            TechnicalOutlookService.OutlookView outlook = outlookService.getOutlook(
                    user, trade.getStockAsset().getTickerSymbol(), interval(trade.getAnalysisInterval()));
            comparison = snapshot(outlook, Instant.now());
        }
        TradeView summary = toTradeView(trade, currentQuote);
        return new DetailView(summary, entry, comparison, indicatorComparisons(entry, comparison),
                results(trade, currentQuote));
    }

    private List<IndicatorComparisonView> indicatorComparisons(TechnicalSnapshot entry,
                                                               TechnicalSnapshot comparison) {
        Map<String, SnapshotIndicator> currentByKey = new LinkedHashMap<>();
        comparison.indicators().forEach(indicator -> currentByKey.put(indicator.key(), indicator));
        return entry.indicators().stream().map(start -> {
            SnapshotIndicator current = currentByKey.get(start.key());
            return new IndicatorComparisonView(start.key(), start.label(), start.category(), start.unit(),
                    start.value(), start.classification(), current == null ? null : current.value(),
                    current == null ? "UNAVAILABLE" : current.classification(), start.rule(),
                    current == null ? "Current value unavailable" : transition(start.classification(), current.classification()));
        }).toList();
    }

    private ResultsView results(VirtualTrade trade, Quote currentQuote) {
        String apiInterval = interval(trade.getAnalysisInterval());
        List<Candle> laterCandles = candleRepository
                .findBySymbolAndTimeIntervalOrderByTimestampAsc(trade.getStockAsset().getTickerSymbol(), apiInterval)
                .stream()
                .filter(candle -> candle.getTimestamp() > trade.getEntryCandleTimestamp())
                .filter(candle -> trade.getExitAt() == null || candle.getTimestamp() <= trade.getExitAt().getEpochSecond())
                .toList();
        List<ResultPointView> points = new ArrayList<>();
        points.add(resultPoint(trade, 0, trade.getEntryQuoteTimestamp(), trade.getEntryPrice()));
        int candleNumber = 1;
        for (Candle candle : laterCandles) {
            points.add(resultPoint(trade, candleNumber++, candle.getTimestamp(),
                    BigDecimal.valueOf(candle.getClosePrice())));
        }
        long lastTimestamp = points.getLast().timestamp();
        if (currentQuote.timestamp() > lastTimestamp || points.size() == 1) {
            points.add(resultPoint(trade, candleNumber, Math.max(currentQuote.timestamp(), lastTimestamp + 1),
                    currentQuote.price()));
        }
        ResultPointView best = points.stream().max(Comparator.comparingDouble(ResultPointView::directionalReturnPercent))
                .orElse(points.getFirst());
        ResultPointView worst = points.stream().min(Comparator.comparingDouble(ResultPointView::directionalReturnPercent))
                .orElse(points.getFirst());
        return new ResultsView(points.size() > 1, points.size() - 1, List.copyOf(points), best, worst,
                trade.getSide() == VirtualTradeSide.BUY ? "Best virtual exit" : "Best virtual re-entry",
                trade.getSide() == VirtualTradeSide.BUY ? "Gain / loss" : "Avoided loss / missed upside");
    }

    private ResultPointView resultPoint(VirtualTrade trade, int candleNumber, long timestamp, BigDecimal price) {
        double entry = trade.getEntryPrice().doubleValue();
        double difference = price.doubleValue() - entry;
        if (trade.getSide() == VirtualTradeSide.SELL) difference = -difference;
        double percent = entry == 0 ? 0 : difference / entry * 100.0;
        return new ResultPointView(candleNumber, timestamp, periodLabel(timestamp), price.doubleValue(), percent, difference);
    }

    private TechnicalSnapshot snapshot(TechnicalOutlookService.OutlookView outlook, Instant capturedAt) {
        List<SnapshotIndicator> indicators = outlook.indicators().stream()
                .map(indicator -> new SnapshotIndicator(indicator.key(), indicator.label(), indicator.category(),
                        indicator.unit(), indicator.currentValue(), indicator.vote(), indicator.classification(),
                        indicator.explanation(), indicator.rule()))
                .toList();
        List<SnapshotCategory> categories = outlook.categories().stream()
                .map(category -> new SnapshotCategory(category.key(), category.label(), category.vote(),
                        category.classification(), category.averageInputVote(), category.inputs()))
                .toList();
        List<SnapshotSignal> signals = outlook.recentSignals().stream()
                .map(signal -> new SnapshotSignal(signal.id(), signal.family(), signal.label(), signal.direction(),
                        signal.intervalLabel(), signal.timestamp(), signal.score(), signal.lifecycle(), signal.detailUrl()))
                .toList();
        return new TechnicalSnapshot(SNAPSHOT_VERSION, capturedAt.getEpochSecond(), outlook.interval(), outlook.intervalLabel(),
                outlook.candleTimestamp(), outlook.freshness(), outlook.headlineScore(), outlook.rawScore(),
                indicators, categories, signals);
    }

    private TradeView toTradeView(VirtualTrade trade, Quote quote) {
        BigDecimal evaluationPrice = trade.getStatus() == VirtualTradeStatus.CLOSED
                ? trade.getExitPrice()
                : quote.price().signum() > 0 ? quote.price() : trade.getEntryPrice();
        double entry = trade.getEntryPrice().doubleValue();
        double rawDifference = evaluationPrice.doubleValue() - entry;
        double directionalDifference = trade.getSide() == VirtualTradeSide.SELL ? -rawDifference : rawDifference;
        double percent = entry == 0 ? 0 : directionalDifference / entry * 100.0;
        BigDecimal monetary = trade.getNotionalValue() == null ? null
                : trade.getNotionalValue().multiply(BigDecimal.valueOf(percent / 100.0), MONEY_CONTEXT);
        BigDecimal evaluatedPositionValue = trade.getQuantity() == null ? null
                : trade.getQuantity().multiply(evaluationPrice, MONEY_CONTEXT)
                        .setScale(8, RoundingMode.HALF_UP);
        String outcome = outcomeLabel(trade.getSide(), percent);
        return new TradeView(trade.getId(), trade.getStockAsset().getTickerSymbol(),
                trade.getStockAsset().getCompanyName(), trade.getSide().name(), sideLabel(trade.getSide()),
                trade.getStatus().name(), statusLabel(trade.getStatus()), trade.getAnalysisInterval().name(),
                intervalLabel(trade.getAnalysisInterval()), trade.getEntryPrice(), trade.getEntryAt(),
                trade.getEntryQuoteTimestamp(), trade.getEntryCandleTimestamp(), trade.getEntryQuoteSource(),
                trade.getCurrency(), trade.getQuantity(), trade.getNotionalValue(), evaluatedPositionValue,
                evaluationPrice,
                trade.getStatus() == VirtualTradeStatus.CLOSED ? trade.getExitAt() : Instant.now(),
                trade.getStatus() == VirtualTradeStatus.CLOSED ? trade.getExitQuoteSource() : quote.source(),
                percent, directionalDifference, monetary, outcome,
                Duration.between(trade.getEntryAt(), trade.getStatus() == VirtualTradeStatus.CLOSED
                        ? trade.getExitAt() : Instant.now()).toDays(),
                "/virtual-trades/" + trade.getId(),
                trade.getStopPrice(), trade.getTargetPrice(), trade.getExitReason(), exitReasonLabel(trade.getExitReason()),
                trade.getSourceAlertEventId() == null ? null : "/alerts/signals/" + trade.getSourceAlertEventId());
    }

    private static String exitReasonLabel(String reason) {
        if (reason == null) return null;
        return switch (reason) {
            case "STOP" -> "Closed at the stop loss";
            case "TARGET" -> "Closed at the target";
            default -> "Closed by you";
        };
    }

    /**
     * A buy's stop lies below the entry and its target above; a sell (which tracks the loss avoided by selling)
     * is the mirror image: its target below the entry, its stop above.
     */
    private static void requirePlanAround(VirtualTradeSide side, BigDecimal entry, BigDecimal stop, BigDecimal target) {
        String price = entry.stripTrailingZeros().toPlainString();
        if (side == VirtualTradeSide.BUY) {
            if (stop != null && stop.compareTo(entry) >= 0)
                throw new UserInputException("For a demo buy, the stop loss must be below the current price of " + price + ".");
            if (target != null && target.compareTo(entry) <= 0)
                throw new UserInputException("For a demo buy, the target must be above the current price of " + price + ".");
        } else {
            if (stop != null && stop.compareTo(entry) <= 0)
                throw new UserInputException("For a demo sell, the stop loss must be above the current price of " + price + ".");
            if (target != null && target.compareTo(entry) >= 0)
                throw new UserInputException("For a demo sell, the target must be below the current price of " + price + ".");
        }
    }

    /** The signal a trade practises, when it is the account's own signal on the same stock. */
    private Long sourceSignal(User user, StockAsset asset, Long signalId) {
        if (signalId == null || alertEvents == null) return null;
        return alertEvents.findOwnedByIdsAndUser(List.of(signalId), user).stream()
                .filter(event -> event.getAlertRule().getStockAsset().getId().equals(asset.getId()))
                .map(org.example.stockwatch247.model.AlertEvent::getId)
                .findFirst()
                .orElseThrow(() -> new UserInputException("The signal for this trade plan was not found."));
    }

    /**
     * Closes an open trade at its stop or target on the first completed candle of its interval that opened after
     * the trade and reached a level. A gap through a level fills at the candle's open; when one candle reaches both,
     * the stop counts, since the order within the candle is unknown. Returns true when the trade was closed.
     */
    @Transactional
    public boolean closeAtPlanLevel(long tradeId) {
        // Locked, so a close or delete the user makes meanwhile is neither overwritten nor undone.
        VirtualTrade trade = tradeRepository.findByIdForUpdate(tradeId).orElse(null);
        if (trade == null || trade.getStatus() != VirtualTradeStatus.TRACKING || trade.getDeletedAt() != null
                || trade.getStopPrice() == null && trade.getTargetPrice() == null || completion == null) return false;
        String apiInterval = interval(trade.getAnalysisInterval());
        long completeBefore = completion.firstIncompleteCandleTimestamp(trade.getAnalysisInterval());
        List<Candle> candles = candleRepository.findBySymbolAndTimeIntervalAndTimestampGreaterThanAndTimestampLessThanOrderByTimestampAsc(
                trade.getStockAsset().getTickerSymbol(), apiInterval, lastCandleBeforeEntry(trade), completeBefore,
                org.springframework.data.domain.PageRequest.of(0, 1000));
        for (Candle candle : candles) {
            PlanExit exit = planExit(trade.getSide(), trade.getStopPrice(), trade.getTargetPrice(), candle);
            if (exit == null) continue;
            if (!onDailyPriceBasis(trade.getStockAsset().getTickerSymbol(), apiInterval, candle)) return false;
            Instant now = clock.instant();
            trade.setStatus(VirtualTradeStatus.CLOSED);
            trade.setExitReason(exit.reason());
            trade.setExitPrice(exit.price());
            trade.setExitAt(now);
            trade.setExitQuoteTimestamp(candle.getTimestamp());
            trade.setExitQuoteSource("STOP".equals(exit.reason()) ? "Stop loss" : "Target");
            try {
                trade.setExitSnapshot(writeSnapshot(snapshot(outlookService.getOutlook(
                        trade.getUser(), trade.getStockAsset().getTickerSymbol(), apiInterval), now)));
            } catch (RuntimeException unavailable) {
                // The exit price and reason are what matter; the comparison is shown when a snapshot exists.
            }
            trade.setUpdatedAt(now);
            tradeRepository.saveAndFlush(trade);
            return true;
        }
        return false;
    }

    /**
     * After a split a trade moves to the new prices with the daily candles, while the weekly and monthly candles are
     * rescaled by their own refresh, before or after. A longer candle that closed far from its last day is still on the
     * other price basis: it says nothing about the trade's levels, and the next check looks again.
     */
    private boolean onDailyPriceBasis(String symbol, String apiInterval, Candle candle) {
        if ("1d".equals(apiInterval) || candle.getClosePrice() == null) return true;
        LocalDate start = LocalDate.ofInstant(Instant.ofEpochSecond(candle.getTimestamp()), ZoneOffset.UTC);
        LocalDate end = "1mo".equals(apiInterval) ? start.plusMonths(1) : start.plusWeeks(1);
        List<Candle> days = candleRepository.findBySymbolAndTimeIntervalAndTimestampGreaterThanAndTimestampLessThanOrderByTimestampAsc(
                symbol, "1d", candle.getTimestamp() - 1, end.atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
                org.springframework.data.domain.PageRequest.of(0, 31));
        if (days == null || days.isEmpty() || days.getLast().getClosePrice() == null) return true;
        double ratio = candle.getClosePrice() / days.getLast().getClosePrice();
        return ratio > 1 - PRICE_BASIS_TOLERANCE && ratio < 1 + PRICE_BASIS_TOLERANCE;
    }

    /** The smallest split ratio recognised is 5:4; a missing last day of the period moves the close by far less. */
    private static final double PRICE_BASIS_TOLERANCE = 0.15;

    /** Entry prices taken while the market was shut: the close of the session before the trade. */
    static final java.util.Set<String> CLOSED_MARKET_SOURCES =
            java.util.Set.of("Last close (market closed)", "Latest stored daily close (no live quote)");

    /**
     * The timestamp of the last candle traded (at least partly) before the entry price was set; stop and target are
     * checked from the next candle on. Candles are stored at UTC midnight of their date, before their session opens.
     * A live price falls inside the current session, so that session's candle (on or before the entry) does not
     * count. A price taken while the market was shut is a finished session's close (its quote time is that session's
     * last trade), so every later session counts in full, including one that opened after a pre-market entry.
     */
    static long lastCandleBeforeEntry(VirtualTrade trade) {
        if (CLOSED_MARKET_SOURCES.contains(trade.getEntryQuoteSource()) && trade.getEntryQuoteTimestamp() != null) {
            long quotedSession = LocalDate.ofInstant(Instant.ofEpochSecond(trade.getEntryQuoteTimestamp()), ZoneOffset.UTC)
                    .atStartOfDay(ZoneOffset.UTC).toEpochSecond();
            Long latestCompleted = trade.getEntryCandleTimestamp();
            return latestCompleted == null ? quotedSession : Math.max(quotedSession, latestCompleted);
        }
        return trade.getEntryAt().getEpochSecond() - 1;
    }

    static PlanExit planExit(VirtualTradeSide side, BigDecimal stop, BigDecimal target, Candle candle) {
        BigDecimal open = BigDecimal.valueOf(candle.getOpenPrice());
        BigDecimal high = BigDecimal.valueOf(candle.getHighPrice());
        BigDecimal low = BigDecimal.valueOf(candle.getLowPrice());
        boolean buy = side == VirtualTradeSide.BUY;
        // A buy is stopped by falling prices and reaches its target by rising ones; a sell is the reverse.
        boolean stopGap = stop != null && (buy ? open.compareTo(stop) <= 0 : open.compareTo(stop) >= 0);
        boolean targetGap = target != null && (buy ? open.compareTo(target) >= 0 : open.compareTo(target) <= 0);
        if (stopGap) return new PlanExit("STOP", open);
        if (targetGap) return new PlanExit("TARGET", open);
        boolean stopHit = stop != null && (buy ? low.compareTo(stop) <= 0 : high.compareTo(stop) >= 0);
        boolean targetHit = target != null && (buy ? high.compareTo(target) >= 0 : low.compareTo(target) <= 0);
        if (stopHit) return new PlanExit("STOP", stop);
        if (targetHit) return new PlanExit("TARGET", target);
        return null;
    }

    record PlanExit(String reason, BigDecimal price) { }

    private VirtualTrade owned(User user, Long id) {
        if (id == null || id <= 0) throw new UserInputException("A valid demo trade is required.");
        return tradeRepository.findOwnedById(id, user)
                .orElseThrow(() -> new UserInputException("Demo trade was not found."));
    }

    /** The user's trade, locked for the rest of the transaction: a close or delete waits for the stop/target worker. */
    private VirtualTrade ownedForUpdate(User user, Long id) {
        if (id == null || id <= 0) throw new UserInputException("A valid demo trade is required.");
        return tradeRepository.findOwnedByIdForUpdate(id, user)
                .orElseThrow(() -> new UserInputException("Demo trade was not found."));
    }

    /**
     * Opening and closing use only prices a trader could have dealt at: a fresh quote while the market
     * trades, the session close while it is shut, or the latest finished daily close when no quote exists.
     * Anything older is refused rather than silently filling at a stale price.
     */
    private Quote liveQuote(String symbol) {
        Map<String, Object> values = livePricingService.getLatestPrice(symbol);
        Object rawPrice = values.get("price");
        if (!(rawPrice instanceof Number price) || !Double.isFinite(price.doubleValue()) || price.doubleValue() <= 0) {
            throw new ConflictException("A reliable current price is not available for this demo trade.");
        }
        long now = clock.instant().getEpochSecond();
        long timestamp = values.get("timestamp") instanceof Number value ? value.longValue() : now;
        String source = String.valueOf(values.getOrDefault("source", "Current market quote"));
        BigDecimal amount = BigDecimal.valueOf(price.doubleValue()).setScale(8, RoundingMode.HALF_UP);
        if ("Stored candle".equals(source)) {
            if (timestamp < oldestAcceptableSessionStart()) {
                throw new ConflictException("Only an outdated stored price is available for this demo trade. Try again later.");
            }
            return new Quote(amount, timestamp, "Latest stored daily close (no live quote)");
        }
        if (Boolean.FALSE.equals(values.get("marketOpen"))) {
            // The time of the session's last trade, whose UTC date is the session's own date on every exchange;
            // the quote's timestamp is when its session bar began. See lastCandleBeforeEntry.
            long lastTrade = values.get("quotedAt") instanceof Number quotedAt && quotedAt.longValue() > 0
                    ? quotedAt.longValue() : timestamp;
            return new Quote(amount, lastTrade, "Last close (market closed)");
        }
        if (now - timestamp > MAX_LIVE_QUOTE_AGE.toSeconds()) {
            throw new ConflictException("The latest quote for this demo trade is out of date. Try again in a minute.");
        }
        return new Quote(amount, timestamp, source);
    }

    /** Values open trades at the latest finished daily close, never at a candle that is still forming. */
    private Quote cachedQuote(String symbol) {
        List<Candle> candles = completion == null
                ? candleRepository.findTop1BySymbolAndTimeIntervalOrderByTimestampDesc(symbol, "1d")
                : candleRepository.findBySymbolAndTimeIntervalAndTimestampLessThanOrderByTimestampDesc(
                        symbol, "1d", completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY),
                        org.springframework.data.domain.PageRequest.of(0, 1));
        if (candles.isEmpty()) return new Quote(BigDecimal.ZERO, clock.instant().getEpochSecond(), "Price unavailable");
        Candle candle = candles.getFirst();
        return new Quote(BigDecimal.valueOf(candle.getClosePrice()).setScale(8, RoundingMode.HALF_UP),
                candle.getTimestamp(), "Latest completed daily candle");
    }

    /**
     * A stored daily close is acceptable only for the latest finished session. Up to three earlier
     * days are tolerated so that weekends and single holidays do not block demo trades.
     */
    private long oldestAcceptableSessionStart() {
        if (completion == null) return Long.MIN_VALUE;
        return completion.firstIncompleteCandleTimestamp(TimeInterval.DAILY) - Duration.ofDays(4).toSeconds();
    }

    private Quote exitQuote(VirtualTrade trade) {
        return new Quote(trade.getExitPrice(), trade.getExitQuoteTimestamp(), trade.getExitQuoteSource());
    }

    private String writeSnapshot(TechnicalSnapshot snapshot) {
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (JacksonException exception) {
            throw new IllegalStateException("The technical entry snapshot could not be stored.", exception);
        }
    }

    private TechnicalSnapshot readSnapshot(String payload) {
        try {
            return objectMapper.readValue(payload, TechnicalSnapshot.class);
        } catch (JacksonException exception) {
            throw new IllegalStateException("The stored technical snapshot could not be read.", exception);
        }
    }

    private Comparator<TradeView> tradeComparator(String sort, String direction) {
        Comparator<TradeView> comparator = switch (sort) {
            case "ticker" -> Comparator.comparing(TradeView::symbol, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(TradeView::entryAt);
            case "side" -> Comparator.comparing(TradeView::side).thenComparing(TradeView::entryAt);
            case "status" -> Comparator.comparing(TradeView::status).thenComparing(TradeView::entryAt);
            case "return" -> Comparator.comparingDouble(TradeView::resultPercent).thenComparing(TradeView::entryAt);
            default -> Comparator.comparing(TradeView::entryAt);
        };
        return "asc".equals(direction) ? comparator : comparator.reversed();
    }

    private String normalizeSort(String raw) {
        String value = raw == null ? "date" : raw.toLowerCase(Locale.ROOT);
        return List.of("date", "ticker", "side", "status", "return").contains(value) ? value : "date";
    }

    private String requireRequestId(String raw) {
        try {
            return UUID.fromString(raw).toString();
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("A valid virtual-trade request identifier is required.");
        }
    }

    private VirtualTradeSide requireSide(String raw) {
        try {
            return VirtualTradeSide.valueOf(raw == null ? "" : raw.toUpperCase(Locale.ROOT));
        } catch (RuntimeException exception) {
            throw new UserInputException("Choose Demo buy or Demo sell.");
        }
    }

    private BigDecimal optionalPositive(BigDecimal value, String label) {
        if (value == null) return null;
        if (value.signum() <= 0 || value.compareTo(MAX_SIZE) > 0) {
            throw new UserInputException(label + " must be greater than zero and no more than " + MAX_SIZE.toPlainString() + ".");
        }
        return value.setScale(8, RoundingMode.HALF_UP);
    }

    private static String transition(String entry, String current) {
        return entry.equals(current) ? "Still " + current.toLowerCase(Locale.ROOT)
                : entry + " → " + current;
    }

    private static String sideLabel(VirtualTradeSide side) {
        return side == VirtualTradeSide.BUY ? "Demo buy" : "Demo sell";
    }

    private static String statusLabel(VirtualTradeStatus status) {
        return status == VirtualTradeStatus.TRACKING ? "Tracking" : "Closed";
    }

    private static String outcomeLabel(VirtualTradeSide side, double percent) {
        if (Math.abs(percent) < 0.000001) return "No change";
        if (side == VirtualTradeSide.BUY) return percent > 0 ? "Gain" : "Loss";
        return percent > 0 ? "Avoided loss" : "Missed gain";
    }

    private static String interval(TimeInterval interval) {
        return interval == TimeInterval.WEEKLY ? "1wk" : interval == TimeInterval.MONTHLY ? "1mo" : "1d";
    }

    private static String intervalLabel(TimeInterval interval) {
        return interval == TimeInterval.WEEKLY ? "Weekly" : interval == TimeInterval.MONTHLY ? "Monthly" : "Daily";
    }

    private static String periodLabel(long timestamp) {
        return Instant.ofEpochSecond(timestamp).atZone(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("d MMM uuuu, HH:mm 'UTC'", Locale.ENGLISH));
    }

    private record Quote(BigDecimal price, long timestamp, String source) { }
    private record Interval(String apiValue, TimeInterval timeInterval) {
        private static Interval parse(String raw) {
            return switch (raw == null ? "1d" : raw.toLowerCase(Locale.ROOT)) {
                case "1d", "daily" -> new Interval("1d", TimeInterval.DAILY);
                case "1wk", "weekly" -> new Interval("1wk", TimeInterval.WEEKLY);
                case "1mo", "monthly" -> new Interval("1mo", TimeInterval.MONTHLY);
                default -> throw new UserInputException("Demo Trading supports daily, weekly, and monthly analysis.");
            };
        }
    }

    public record CreateCommand(String side, String interval, BigDecimal quantity,
                                BigDecimal notionalValue, String clientRequestId,
                                BigDecimal stopPrice, BigDecimal targetPrice, Long sourceSignalId) {
        public CreateCommand(String side, String interval, BigDecimal quantity, BigDecimal notionalValue, String clientRequestId) {
            this(side, interval, quantity, notionalValue, clientRequestId, null, null, null);
        }
    }

    public record TradeView(Long id, String symbol, String companyName, String side, String sideLabel,
                            String status, String statusLabel, String analysisInterval, String intervalLabel,
                            BigDecimal entryPrice, Instant entryAt, long entryQuoteTimestamp,
                            long entryCandleTimestamp, String entryQuoteSource, String currency,
                            BigDecimal quantity, BigDecimal notionalValue, BigDecimal evaluatedPositionValue,
                            BigDecimal evaluationPrice,
                            Instant evaluationAt, String evaluationSource, double resultPercent,
                            double directionalPriceDifference, BigDecimal monetaryResult, String outcomeLabel,
                            long trackingDays, String detailUrl, BigDecimal stopPrice, BigDecimal targetPrice,
                            String exitReason, String exitReasonLabel, String sourceSignalUrl) {
        /** Prices show two decimals, and four below 1.00 where cents would hide the moves. */
        public int priceDigits(BigDecimal price) {
            return price != null && price.abs().compareTo(BigDecimal.ONE) < 0 ? 4 : 2;
        }
    }

    public record ArchiveView(List<TradeView> trades, String sort, String direction, int totalTrades, int page, int totalPages) {
        public ArchiveView(List<TradeView> trades, String sort, String direction, int totalTrades) {
            this(trades, sort, direction, totalTrades, 0, totalTrades == 0 ? 0 : 1);
        }
        public String groupKey(TradeView trade) {
            return switch (sort) {
                case "ticker" -> trade.symbol();
                case "side" -> trade.side();
                case "status" -> trade.status();
                case "return" -> trade.resultPercent() >= 0 ? "POSITIVE" : "NEGATIVE";
                default -> trade.entryAt().atZone(ZoneOffset.UTC).toLocalDate().toString();
            };
        }
        public String groupLabel(TradeView trade) {
            return switch (sort) {
                case "ticker" -> trade.symbol() + " · " + trade.companyName();
                case "side" -> trade.sideLabel();
                case "status" -> trade.statusLabel();
                case "return" -> trade.resultPercent() >= 0 ? "Favorable outcomes" : "Adverse outcomes";
                default -> trade.entryAt().atZone(ZoneOffset.UTC).toLocalDate()
                        .format(DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.ENGLISH));
            };
        }
    }

    public record TechnicalSnapshot(String version, long capturedAt, String interval, String intervalLabel,
                                    Long candleTimestamp, String freshness,
                                    TechnicalOutlookService.ScoreView headlineScore,
                                    TechnicalOutlookService.ScoreView rawScore,
                                    List<SnapshotIndicator> indicators, List<SnapshotCategory> categories,
                                    List<SnapshotSignal> recentSignals) { }
    public record SnapshotIndicator(String key, String label, String category, String unit, Double value,
                                    int vote, String classification, String explanation, String rule) { }
    public record SnapshotCategory(String key, String label, int vote, String classification,
                                   double averageInputVote, List<String> inputs) { }
    public record SnapshotSignal(Long id, String family, String label, String direction,
                                 String intervalLabel, long timestamp, Integer score,
                                 String lifecycle, String detailUrl) { }
    public record IndicatorComparisonView(String key, String label, String category, String unit,
                                          Double entryValue, String entryClassification,
                                          Double comparisonValue, String comparisonClassification,
                                          String rule, String transition) { }
    public record ResultPointView(int candleNumber, long timestamp, String periodLabel, double close,
                                  double directionalReturnPercent, double directionalPriceDifference) { }
    public record ResultsView(boolean available, int availableForwardCandles, List<ResultPointView> points,
                              ResultPointView best, ResultPointView worst, String bestActionLabel,
                              String outcomeLabel) { }
    public record DetailView(TradeView trade, TechnicalSnapshot entrySnapshot,
                             TechnicalSnapshot comparisonSnapshot,
                             List<IndicatorComparisonView> indicatorComparisons,
                             ResultsView results) { }
}
