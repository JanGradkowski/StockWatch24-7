package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.InstrumentType;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.example.stockwatch247.service.ExitPlan;
import org.example.stockwatch247.service.ExitPlanPolicy;
import org.example.stockwatch247.service.MarketDataService;
import org.example.stockwatch247.service.TrackedInstrumentGuard;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.WatchlistService;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.ConditionResult;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.Result;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The builder's preview: how a draft rule reads on a test stock now, when it would have triggered over the
 * stored history, and what applying it would cost in monitoring capacity. Nothing is saved.
 *
 * <p>The history is a replay with the same evaluator and the same trigger mode as the live alert, over
 * candles already stored; it is a guide to how often the rule fires, not a promise of returns.</p>
 */
@Service
public class CustomAlertPreview {
    /** Candles replayed for the history strip: about two years of daily candles. */
    static final int HISTORY = 500;

    private final ChartIndicatorCatalog catalog;
    private final CustomAlertFactsLoader facts;
    private final StockAssetRepository assets;
    private final JdbcTemplate db;
    private final WatchlistService watchlists;
    private MarketDataService marketData;
    private TrackedInstrumentGuard guard;
    /** Time an Elliott replay may spend reading counts as they stood on each candle (newest candles first). */
    private long elliottBudgetMillis = 6000;

    public CustomAlertPreview(ChartIndicatorCatalog catalog, CustomAlertFactsLoader facts, StockAssetRepository assets,
                              JdbcTemplate db, WatchlistService watchlists) {
        this.catalog = catalog;
        this.facts = facts;
        this.assets = assets;
        this.db = db;
        this.watchlists = watchlists;
    }

    @Autowired
    void configureBudget(@org.springframework.beans.factory.annotation.Value("${custom-alerts.preview-elliott-budget-ms:6000}") long elliottBudgetMillis) {
        this.elliottBudgetMillis = Math.max(500, elliottBudgetMillis);
    }

    @Autowired(required = false)
    void configure(MarketDataService marketData, TrackedInstrumentGuard guard) {
        this.marketData = marketData;
        this.guard = guard;
    }

    /**
     * {@code interval}: the one the test replays; {@code intervals}: all the alert will be checked on, so the rule is
     * validated for each (null: only {@code interval}).
     */
    public record PreviewCommand(String interval, JsonNode definition, String symbol, String triggerMode, Integer quietCandles,
                                 Integer outcomeCandles, List<CustomAlertService.TargetCommand> targets, Long alertId,
                                 List<String> intervals, JsonNode exitPlan) {
        public PreviewCommand(String interval, JsonNode definition, String symbol, String triggerMode, Integer quietCandles,
                              Integer outcomeCandles, List<CustomAlertService.TargetCommand> targets, Long alertId,
                              List<String> intervals) {
            this(interval, definition, symbol, triggerMode, quietCandles, outcomeCandles, targets, alertId, intervals, null);
        }
    }

    public record HistoryPoint(long timestamp, double close, Double outcomeReturn) { }

    /**
     * The trade plan on the test stock: its levels if a trigger came at the latest close (or why there would be none),
     * and how the replayed triggers would have gone in counts only — triggers, entered, within the risk limits, not
     * entered. No results: R on one stock's past is hindsight the builder does not offer.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record PlanPreview(String unavailable, Double stop, Double target, Double uncappedTarget, Double riskPercent, Double riskAtr,
                              Double rewardRisk, String check, int triggers, int entered, int qualified, int notEntered, int noTrade,
                              int waiting) { }

    public record Coverage(long stocks, long newToMonitoring, long tracked, int maximum, long nonStocks) { }

    /**
     * {@code conditions} and {@code groups} are the latest candle's results; {@code history} the replayed triggers with
     * the price change after the outcome window where it is known.
     */
    public record PreviewView(String symbol, String companyName, boolean available, String unavailableReason, Long latestCandle,
                              Double latestClose, boolean matched, boolean applicable, int matchedConditions, int totalConditions,
                              List<ConditionResult> conditions, List<CustomAlertEvaluator.GroupResult> groups, List<HistoryPoint> history,
                              long firstReplayed, long replayedCandles,
                              Double medianReturn, Double positiveShare, Coverage coverage, String shortenedBy,
                              String elliottHistory, PlanPreview plan) { }

    public PreviewView preview(User user, PreviewCommand command) {
        if (command == null) throw new UserInputException("Add at least one condition.");
        TimeInterval interval = CustomAlertService.interval(command.interval());
        CustomAlertDefinition definition = CustomAlertDefinition.parse(command.definition(), catalog, interval);
        ExitPlan exitPlan = ExitPlan.parse(command.exitPlan());
        if (command.intervals() != null) {
            for (TimeInterval other : CustomAlertService.intervals(command.intervals())) CustomAlertDefinition.parse(command.definition(), catalog, other);
        }
        Coverage coverage = coverage(user, command.targets(), definition);
        if (command.symbol() == null || command.symbol().isBlank()) {
            return empty(null, null, "Choose a stock to test the rule on.", coverage);
        }
        String symbol = SecurityInputValidator.requireMarketSymbol(command.symbol().trim().toUpperCase(Locale.ROOT));
        StockAsset asset = assets.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (asset == null) return empty(symbol, null, "Open this stock's chart once so its history is stored, then test again.", coverage);
        CustomAlertFactsLoader.StockData data = facts.load(asset, interval, null);
        if (data.candles().size() < 2 && marketData != null) {
            // A stock nobody has opened yet: load its history once, as opening its chart would.
            try {
                marketData.syncCandles(symbol, CustomAlertFactsLoader.apiInterval(interval), null);
                data = facts.load(asset, interval, null);
            } catch (RuntimeException unavailable) {
                // Reported below as unavailable.
            }
        }
        List<Candle> candles = data.candles();
        if (candles.size() < 2) {
            return empty(symbol, asset.getCompanyName(), "No completed candles are stored for this stock yet.", coverage);
        }
        if (definition.usesAllTimePrice() && marketData != null && interval != TimeInterval.MONTHLY && !hasMonthlyHistory(symbol)) {
            // An all-time top is read from the monthly history, back to the listing: downloaded once, as the alert's checks keep it.
            try {
                marketData.syncCandlesForAnalysis(symbol, "1mo", CustomAlertDefinition.ALL_LOADED_CANDLES);
            } catch (RuntimeException unavailable) {
                // The top is then the highest of the history stored so far.
            }
        }
        for (TimeInterval timeframe : definition.timeframes()) refreshLonger(symbol, timeframe, candles.getLast().getTimestamp());
        int first = Math.max(1, candles.size() - HISTORY);
        data.rememberScans();
        data.prepareRules(List.of(definition), first);
        // The rule's wave counts share the time a preview may take, one share for each candle size that has some.
        long counted = definition.timeframes().stream().filter(definition::usesElliott).count() + (definition.usesElliott(null) ? 1 : 0);
        long budget = elliottBudgetMillis / Math.max(1, counted);
        data.replayFrom(first, budget);
        for (TimeInterval timeframe : definition.timeframes()) {
            // Longer candles are replayed from the first one a replayed candle's window reaches.
            data.at(timeframe).replayFrom(Math.max(1, data.finishedAt(timeframe, first) - definition.patternLookbackCandles(timeframe) + 1), budget);
        }
        CustomAlertEvaluator.Facts ownerFacts = data.forOwner(user);
        int last = candles.size() - 1;
        Result latest = CustomAlertEvaluator.evaluate(definition, ownerFacts, last);
        // An Elliott count is replayed as it stood on each candle, within a time budget: replay only what it covered.
        int covered = coveredFrom(data, definition, first);
        boolean shortened = covered > first;
        first = covered;

        String mode = command.triggerMode() == null ? "BECOMES_TRUE" : command.triggerMode().trim().toUpperCase(Locale.ROOT);
        int quiet = command.quietCandles() == null ? 0 : Math.max(0, Math.min(60, command.quietCandles()));
        int window = command.outcomeCandles() == null ? 10 : Math.max(1, Math.min(60, command.outcomeCandles()));
        List<HistoryPoint> history = new ArrayList<>();
        List<Integer> fired = new ArrayList<>();
        boolean previous = CustomAlertEvaluator.evaluate(definition, ownerFacts, first - 1).matched();
        Integer lastTrigger = null;
        boolean once = false;
        for (int index = first; index <= last; index++) {
            boolean matched = CustomAlertEvaluator.evaluate(definition, ownerFacts, index).matched();
            boolean fire = switch (mode) {
                case "EVERY_CANDLE" -> matched;
                case "ONCE" -> matched && !previous && !once;
                default -> matched && !previous;
            };
            if (fire && lastTrigger != null && quiet > 0 && index - lastTrigger <= quiet) fire = false;
            if (fire) {
                double close = candles.get(index).getClosePrice();
                Double outcome = index + window <= last
                        ? Math.round((candles.get(index + window).getClosePrice() - close) / close * 10_000.0) / 100.0 : null;
                history.add(new HistoryPoint(candles.get(index).getTimestamp(), close, outcome));
                fired.add(index);
                lastTrigger = index;
                once = true;
            }
            previous = matched;
        }
        List<Double> outcomes = history.stream().map(HistoryPoint::outcomeReturn).filter(java.util.Objects::nonNull).sorted().toList();
        Double median = outcomes.isEmpty() ? null : outcomes.size() % 2 == 1 ? outcomes.get(outcomes.size() / 2)
                : Math.round((outcomes.get(outcomes.size() / 2 - 1) + outcomes.get(outcomes.size() / 2)) * 50.0) / 100.0;
        Double positive = outcomes.isEmpty() ? null
                : Math.round(outcomes.stream().filter(value -> value > 0).count() * 1000.0 / outcomes.size()) / 10.0;
        return new PreviewView(symbol, asset.getCompanyName(), true, null, candles.get(last).getTimestamp(),
                candles.get(last).getClosePrice(), latest.matched(), latest.applicable(), latest.matchedConditions(),
                latest.totalConditions(), latest.conditions(), latest.groups(), history, candles.get(first).getTimestamp(), last - first + 1L,
                median, positive, coverage, shortened ? "ELLIOTT_WAVE" : null, elliottHistory(data, definition),
                planPreview(exitPlan, candles, fired, interval, window));
    }

    /**
     * The weekly or monthly candles some conditions read, brought up to date before a test as the alert's checks keep them:
     * downloaded when they stop before the latest candle's own week or month, or when the stored history is short.
     */
    private void refreshLonger(String symbol, TimeInterval timeframe, long latest) {
        if (marketData == null) return;
        int needed = facts.patternInputCandles(timeframe);
        if (facts.current(symbol, timeframe, latest, needed)) return;
        try {
            marketData.syncCandlesForAnalysis(symbol, CustomAlertFactsLoader.apiInterval(timeframe), needed);
        } catch (RuntimeException unavailable) {
            // The test then reads the finished candles stored so far.
        }
    }

    /**
     * The first candle from {@code first} on that every wave count of the rule was replayed for. On longer candles the whole
     * window must have been read as it stood: a wave that ended since would be missing from a window read only in part.
     */
    private static int coveredFrom(CustomAlertFactsLoader.StockData data, CustomAlertDefinition definition, int first) {
        List<Candle> candles = data.candles();
        int last = candles.size() - 1;
        int from = first;
        Long own = data.elliottReplayedFrom();
        while (own != null && from < last && candles.get(from).getTimestamp() < own) from++;
        for (TimeInterval timeframe : definition.timeframes()) {
            Long read = data.at(timeframe).elliottReplayedFrom();
            if (read == null) continue;
            List<Candle> longer = data.at(timeframe).candles();
            int needed = definition.patternLookbackCandles(timeframe) - 1;
            while (from < last) {
                // A stock listed recently has fewer candles than the window: the replay then starts at its second one.
                int start = Math.max(Math.min(1, longer.size() - 1), data.finishedAt(timeframe, from) - needed);
                if (longer.get(start).getTimestamp() >= read) break;
                from++;
            }
        }
        return from;
    }

    /** How the rule's wave histories stand together: one still being prepared, then one cut short, decides (null: no waves). */
    private static String elliottHistory(CustomAlertFactsLoader.StockData data, CustomAlertDefinition definition) {
        List<String> states = new ArrayList<>();
        states.add(String.valueOf(data.elliottHistoryStatus()));
        definition.timeframes().forEach(timeframe -> states.add(String.valueOf(data.at(timeframe).elliottHistoryStatus())));
        for (String state : List.of("PREPARING", "SHORT", "READY")) if (states.contains(state)) return state;
        return null;
    }

    /** The plan at the latest close, and the replayed triggers in counts (see {@link PlanPreview}). */
    static PlanPreview planPreview(ExitPlan plan, List<Candle> candles, List<Integer> fired, TimeInterval interval, int window) {
        if (plan == null || candles.isEmpty()) return null;
        int last = candles.size() - 1;
        var built = ExitPlanPolicy.levels(plan, candles, last, interval, candles.get(last).getClosePrice());
        int entered = 0, qualified = 0, notEntered = 0, noTrade = 0, waiting = 0;
        for (int index : fired) {
            var followed = ExitPlanPolicy.followThrough(plan, candles, index, interval, window, ExitPlanPolicy.PARENT_BARS);
            switch (followed.status()) {
                case UNAVAILABLE -> noTrade++;
                case NOT_FILLED -> notEntered++;
                case AWAITING_FILL -> waiting++;
                default -> {
                    entered++;
                    if (followed.qualified()) qualified++;
                }
            }
        }
        if (!built.available()) {
            return new PlanPreview(built.unavailable().name(), null, null, null, null, null, null, null, fired.size(), entered,
                    qualified, notEntered, noTrade, waiting);
        }
        var levels = built.levels();
        return new PlanPreview(null, levels.stop(), levels.target(), levels.uncappedTarget(), levels.riskPercent(), levels.riskAtr(),
                levels.rewardRisk(), levels.check().name(), fired.size(), entered, qualified, notEntered, noTrade, waiting);
    }

    private boolean hasMonthlyHistory(String symbol) {
        return Boolean.TRUE.equals(db.queryForObject("select exists (select 1 from candles where symbol = ? and time_interval = '1mo')",
                Boolean.class, symbol));
    }

    private static PreviewView empty(String symbol, String company, String reason, Coverage coverage) {
        return new PreviewView(symbol, company, false, reason, null, null, false, true, 0, 0, List.of(), List.of(), List.of(), 0, 0,
                null, null, coverage, null, null, null);
    }

    /** How many stocks the draft would cover, how many are new to monitoring, and the room left. */
    Coverage coverage(User user, List<CustomAlertService.TargetCommand> targets, CustomAlertDefinition definition) {
        Set<Long> covered = new LinkedHashSet<>();
        if (targets != null) {
            for (CustomAlertService.TargetCommand target : targets) {
                if (target == null || target.watchlistId() == null) continue;
                watchlists.requireOwned(user, target.watchlistId());
                if ("SELECTED".equalsIgnoreCase(target.scope())) {
                    for (String raw : target.symbols() == null ? List.<String>of() : target.symbols()) {
                        String symbol = SecurityInputValidator.requireMarketSymbol(raw);
                        covered.addAll(db.queryForList("""
                                select m.stock_asset_id from watchlist_members m join stock_assets s on s.id = m.stock_asset_id
                                where m.watchlist_id = ? and upper(s.ticker_symbol) = ?
                                """, Long.class, target.watchlistId(), symbol));
                    }
                } else {
                    covered.addAll(db.queryForList("select stock_asset_id from watchlist_members where watchlist_id = ?",
                            Long.class, target.watchlistId()));
                }
            }
        }
        long tracked = guard == null ? 0 : guard.trackedCount(user);
        int maximum = guard == null ? 0 : guard.maximumPerUser();
        long newToMonitoring = 0;
        long nonStocks = 0;
        if (!covered.isEmpty()) {
            Long[] ids = covered.toArray(Long[]::new);
            newToMonitoring = count("""
                    select count(*) from unnest(?) id where id not in (
                        select stock_asset_id from alert_rules where user_id = ? and is_active
                        union select stock_asset_id from technical_outlook_subscriptions where user_id = ? and is_active
                        union select t.stock_asset_id from custom_alert_effective_targets t join custom_alerts a on a.id = t.alert_id
                              where a.user_id = ? and a.active)
                    """, ids, user.getId(), 3);
            if (definition.usesActivity()) {
                nonStocks = count("select count(*) from stock_assets where id = any(?) and coalesce(instrument_type, 'EQUITY') <> '"
                        + InstrumentType.EQUITY.name() + "'", ids, user.getId(), 0);
            }
        }
        return new Coverage(covered.size(), newToMonitoring, tracked, maximum, nonStocks);
    }

    private long count(String sql, Long[] ids, long userId, int userParameters) {
        Long value = db.query(connection -> {
            var statement = connection.prepareStatement(sql);
            statement.setArray(1, connection.createArrayOf("bigint", ids));
            for (int index = 0; index < userParameters; index++) statement.setLong(index + 2, userId);
            return statement;
        }, result -> result.next() ? result.getLong(1) : 0L);
        return value == null ? 0 : value;
    }
}
