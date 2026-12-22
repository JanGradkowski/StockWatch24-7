package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.service.AlertNotificationService;
import org.example.stockwatch247.service.AnalysisPreferencesService;
import org.example.stockwatch247.service.BackgroundJobDispatcher;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.service.customalert.CustomAlertEvaluator.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Runs custom alerts.
 *
 * <p>The scheduled check of a symbol and interval calls {@link #evaluate} after refreshing its candles. For
 * every active alert covering the stock on that interval, each completed candle since the last check is evaluated
 * oldest first and the alert's trigger mode decides whether it fires. An alert checked on several intervals keeps
 * a state per stock and interval, and runs on each interval's candles alone. A stock newly covered by an alert, or an
 * alert whose rule changed, first gets a baseline: the latest candle is evaluated without triggering (unless
 * the user asked to hear about stocks that already match), so only later candles can trigger. Baselines are
 * also set in the background from stored candles, so "matching now" shows within moments of saving.</p>
 */
@Service
public class CustomAlertEngine {
    private static final Logger log = LoggerFactory.getLogger(CustomAlertEngine.class);
    /** Candles evaluated per stock in one check; older ones after a long outage are skipped. */
    static final int MAX_CATCH_UP = 60;
    static final int[] FORWARD_CANDLES = {1, 5, 10, 20};
    private static final DateTimeFormatter EMAIL_DATE = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH);

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final CustomAlertFactsLoader facts;
    private final ChartIndicatorCatalog catalog;
    private final StockAssetRepository assets;
    private final UserRepository users;
    private final TransactionTemplate transactions;
    private AlertNotificationService notifications;
    private AnalysisPreferencesService preferences;
    private BackgroundJobDispatcher dispatcher;
    private final boolean scheduleEnabled;
    private final long baselineSliceMillis;
    private final int baselineThreads;

    public CustomAlertEngine(JdbcTemplate db, ObjectMapper json, CustomAlertFactsLoader facts, ChartIndicatorCatalog catalog,
                             StockAssetRepository assets, UserRepository users, TransactionTemplate transactions,
                             @Value("${custom-alerts.background-enabled:${alerts.schedule.enabled:true}}") boolean scheduleEnabled,
                             @Value("${custom-alerts.baseline-slice-ms:120000}") long baselineSliceMillis,
                             @Value("${custom-alerts.baseline-threads:0}") int baselineThreads) {
        this.db = db;
        this.json = json;
        this.facts = facts;
        this.catalog = catalog;
        this.assets = assets;
        this.users = users;
        this.transactions = transactions;
        this.scheduleEnabled = scheduleEnabled;
        this.baselineSliceMillis = Math.max(1000, baselineSliceMillis);
        // 0 means a quarter of the processors, at most four: small machines keep one, so pages stay responsive.
        this.baselineThreads = baselineThreads > 0 ? baselineThreads
                : Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 4));
    }

    @Autowired(required = false)
    void configure(AlertNotificationService notifications, AnalysisPreferencesService preferences) {
        this.notifications = notifications;
        this.preferences = preferences;
    }

    @Autowired(required = false)
    void configureDispatcher(BackgroundJobDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    private org.example.stockwatch247.service.MarketDataService marketData;

    @Autowired(required = false)
    void configureMarketData(org.example.stockwatch247.service.MarketDataService marketData) {
        this.marketData = marketData;
    }

    public record EvaluationResult(int checked, int triggered) { }

    /** One alert covering one stock on one of its intervals, with where its state stands. */
    record Target(long alertId, TimeInterval interval, long userId, String name, String definition, int revision, String triggerMode,
                  int quietCandles, int outcomeCandles, boolean emailEnabled, Integer stateRevision, Long lastEvaluated,
                  Boolean lastResult, Long lastTriggered, boolean triggeredOnce, boolean notifyOnBaseline, String exitPlan) {
        boolean needsBaseline() {
            return stateRevision == null || stateRevision != revision || lastEvaluated == null;
        }
    }

    private static final String TARGETS = """
            select a.id, a.user_id, a.name, a.definition, a.revision, a.trigger_mode, a.quiet_candles, a.outcome_candles,
                   a.email_enabled, s.revision state_revision, s.last_evaluated_timestamp, s.last_result,
                   s.last_triggered_timestamp, coalesce(s.triggered_once, false) triggered_once,
                   coalesce(s.notify_on_baseline, false) notify_on_baseline, a.exit_plan
            from custom_alert_effective_targets t
            join custom_alerts a on a.id = t.alert_id
            left join custom_alert_states s on s.alert_id = t.alert_id and s.stock_asset_id = t.stock_asset_id and s.interval = ?
            where t.stock_asset_id = ? and ? = any(a.intervals) and a.active
            """;

    private List<Target> targets(long assetId, TimeInterval interval, Long alertId) {
        return db.query(TARGETS + (alertId == null ? "" : " and a.id = " + alertId) + " order by a.id", (row, index) -> new Target(
                row.getLong("id"), interval, row.getLong("user_id"), row.getString("name"), row.getString("definition"),
                row.getInt("revision"), row.getString("trigger_mode"), row.getInt("quiet_candles"), row.getInt("outcome_candles"),
                row.getBoolean("email_enabled"), (Integer) row.getObject("state_revision"),
                (Long) row.getObject("last_evaluated_timestamp"), (Boolean) row.getObject("last_result"),
                (Long) row.getObject("last_triggered_timestamp"), row.getBoolean("triggered_once"),
                row.getBoolean("notify_on_baseline"), row.getString("exit_plan")), interval.name(), assetId, interval.name());
    }

    // ------------------------------------------------------------------ scheduled checks

    /**
     * Called by the scheduled check after the symbol's candles were refreshed. {@code scheduledFor} limits
     * a missed check to the candles that existed at its original time.
     */
    public EvaluationResult evaluate(String symbol, TimeInterval interval, Instant scheduledFor) {
        return evaluate(symbol, interval, scheduledFor, null);
    }

    /**
     * As above, with the candles the check loaded for its built-in rules: wave counts and harmonic formations are
     * read from these, so the built-in and custom alerts share one scan of each (null: loaded the same way here).
     */
    public EvaluationResult evaluate(String symbol, TimeInterval interval, Instant scheduledFor, List<Candle> checkCandles) {
        if (interval != TimeInterval.DAILY && interval != TimeInterval.WEEKLY && interval != TimeInterval.MONTHLY) {
            return new EvaluationResult(0, 0);
        }
        StockAsset asset = assets.findByTickerSymbolIgnoreCase(symbol).orElse(null);
        if (asset == null) return new EvaluationResult(0, 0);
        List<Target> targets = targets(asset.getId(), interval, null);
        CustomAlertFactsLoader.StockData data = null;
        int triggered = 0;
        if (!targets.isEmpty()) {
            refreshHigherTimeframes(asset.getTickerSymbol(), targets, null);
            data = facts.load(asset, interval, scheduledFor == null ? null : scheduledFor.getEpochSecond(), checkCandles);
            // Elliott counts validate subdivisions on the next-lower timeframe, kept fresh as the built-in check does.
            if (targets.stream().anyMatch(target -> target.definition().contains("\"family\":\"ELLIOTT_WAVE\""))) data.refreshLowerDegree();
            triggered = evaluateTargets(data, targets, false);
        }
        updateOutcomes(asset, interval, data);
        // Every scheduled check is of a followed stock: its shared snapshot and Elliott histories follow the new candle.
        try (var stage = org.example.stockwatch247.service.CheckTimings.enter("custom alerts: shared store")) {
            if (sharedStore != null) sharedStore.followed(asset, interval);
        }
        return new EvaluationResult(targets.size(), triggered);
    }

    private SharedAnalysisStore sharedStore;

    @Autowired(required = false)
    void configureSharedStore(SharedAnalysisStore sharedStore) {
        this.sharedStore = sharedStore;
    }

    private CustomAlertTradePlans tradePlans;

    @Autowired(required = false)
    void configureTradePlans(CustomAlertTradePlans tradePlans) {
        this.tradePlans = tradePlans;
    }

    /**
     * The scheduled check refreshes only the alert's own interval. A rule that reads a weekly or monthly indicator
     * on daily candles needs those candles current too, or it would keep reading the last week that happened to be
     * stored (a weekly bar counts once the next one has started). A small delta refresh per check keeps them so.
     * {@code latest} is given for a baseline, which works from stored candles: only those that stop before the week or
     * month of that candle are refreshed then.
     */
    private void refreshHigherTimeframes(String symbol, List<Target> targets, Long latest) {
        if (marketData == null) return;
        // A top or bottom of all time is read from the monthly history, which goes back to the listing: it is downloaded
        // once in full and then kept current (split adjustments included). Rules saved with a "last N candles" top
        // also match here; refreshing their monthly candles costs a delta request at most once an hour.
        boolean allTime = latest == null && targets.stream().anyMatch(target -> target.definition().contains("\"operator\":\"DOWN_FROM_HIGH\"")
                || target.definition().contains("\"operator\":\"UP_FROM_LOW\""));
        for (String timeframe : List.of("1wk", "1mo")) {
            boolean monthlyHistory = allTime && "1mo".equals(timeframe);
            // A condition on longer candles reads them as an alert on that interval would, wave counts included, so it
            // needs as much history as one.
            boolean conditions = targets.stream().anyMatch(target -> CustomAlertDefinition.readsCandles(target.definition(), timeframe));
            if (!monthlyHistory && !conditions && targets.stream().noneMatch(target ->
                    target.definition().contains("\"timeframe\":\"" + timeframe + "\""))) continue;
            int needed = Math.max(monthlyHistory ? CustomAlertDefinition.ALL_LOADED_CANDLES : 300,
                    conditions ? facts.patternInputCandles(CustomAlertDefinition.TIMEFRAMES.get(timeframe)) : 0);
            if (latest != null && facts.current(symbol, CustomAlertDefinition.TIMEFRAMES.get(timeframe), latest, needed)) continue;
            try {
                marketData.syncCandlesForAnalysis(symbol, timeframe, needed);
            } catch (RuntimeException unavailable) {
                if (org.example.stockwatch247.service.InfrastructureRecovery.isDatabaseUnavailable(unavailable)) throw unavailable;
                log.warn("Custom alert {} candles could not be refreshed for {}: {}", timeframe, symbol, unavailable.getClass().getSimpleName());
            }
        }
    }

    private int evaluateTargets(CustomAlertFactsLoader.StockData data, List<Target> targets, boolean baselineOnly) {
        Map<Long, CustomAlertDefinition> definitions = new LinkedHashMap<>();
        for (Target target : targets) {
            try {
                definitions.put(target.alertId(), CustomAlertDefinition.parse(json.readTree(target.definition()), catalog, data.interval()));
            } catch (RuntimeException invalid) {
                log.warn("Custom alert {} has an unreadable rule", target.alertId(), invalid);
                saveState(target, data.asset().getId(), null, false, "FAILED", "The rule could not be read.", false);
            }
        }
        // A check of the latest candle alone does not need to know which waves the previous candle's count showed
        // (only a catch-up of earlier candles does), which saves an Elliott scan per stock.
        List<Candle> series = data.candles();
        long previousCandle = series.size() > 1 ? series.get(series.size() - 2).getTimestamp() : Long.MIN_VALUE;
        data.evaluatesLatestOnly(baselineOnly || targets.stream().allMatch(target -> target.needsBaseline()
                || target.lastEvaluated() >= previousCandle));
        // Every indicator setting of every alert on this stock, computed in one batch.
        try {
            if (!series.isEmpty()) data.prepareRules(definitions.values(), series.size() - MAX_CATCH_UP);
        } catch (RuntimeException unavailable) {
            log.warn("Custom alert indicators unavailable for {} {}", data.asset().getTickerSymbol(), data.interval(), unavailable);
        }
        Map<Long, User> owners = new HashMap<>();
        int triggered = 0;
        for (Target target : targets) {
            CustomAlertDefinition definition = definitions.get(target.alertId());
            if (definition == null) continue;
            if (baselineOnly && !target.needsBaseline()) continue;
            User owner = owners.computeIfAbsent(target.userId(), id -> users.findById(id).orElse(null));
            if (owner == null) continue;
            try {
                prepare(data, target, definition, owner);
                triggered += Optional.ofNullable(transactions.execute(status ->
                        evaluateTarget(data, target, definition, owner))).orElse(0);
            } catch (RuntimeException failure) {
                log.warn("Custom alert {} could not be evaluated for {}", target.alertId(), data.asset().getTickerSymbol(), failure);
            }
        }
        return triggered;
    }

    /**
     * Works out what {@link #evaluateTarget} will read for this alert (pattern scans, outlook, filings, indicators),
     * as judged from the state read with the targets, so its transaction holds the state row's lock without
     * running a scan. Earlier candles are asked for exactly where the evaluation would ask for them.
     */
    private void prepare(CustomAlertFactsLoader.StockData data, Target target, CustomAlertDefinition definition, User owner) {
        List<Candle> candles = data.candles();
        if (candles.size() < 2) return;
        if (!target.needsBaseline()) {
            int start = firstNewCandle(candles, target.lastEvaluated());
            if (start < 0) return;
            if (start < candles.size() - 1) data.needEarlierCandles();
        }
        data.prepareFor(definition, owner);
    }

    /** The first candle after {@code lastEvaluated} to evaluate (at most {@link #MAX_CATCH_UP} back), or -1 when none is new. */
    private static int firstNewCandle(List<Candle> candles, long lastEvaluated) {
        int last = candles.size() - 1;
        int start = last + 1;
        for (int index = last; index >= 0 && candles.get(index).getTimestamp() > lastEvaluated; index--) start = index;
        if (start > last) return -1;
        return Math.max(1, Math.max(start, last - MAX_CATCH_UP + 1));
    }

    private int evaluateTarget(CustomAlertFactsLoader.StockData data, Target target, CustomAlertDefinition definition, User owner) {
        long assetId = data.asset().getId();
        // The state row is locked so a background baseline and a scheduled check cannot both handle a candle
        // (saving the alert created it; it is created here only when it is missing).
        if (target.stateRevision() == null) {
            db.update("""
                    insert into custom_alert_states (alert_id, stock_asset_id, interval, revision) values (?, ?, ?, ?)
                    on conflict (alert_id, stock_asset_id, interval) do nothing
                    """, target.alertId(), assetId, target.interval().name(), target.revision());
        }
        Target current = db.query("""
                select s.revision, s.last_evaluated_timestamp, s.last_result, s.last_triggered_timestamp, s.triggered_once,
                       s.notify_on_baseline from custom_alert_states s
                where s.alert_id = ? and s.stock_asset_id = ? and s.interval = ? for update
                """, (row, index) -> new Target(target.alertId(), target.interval(), target.userId(), target.name(), target.definition(),
                target.revision(), target.triggerMode(), target.quietCandles(), target.outcomeCandles(), target.emailEnabled(),
                row.getInt("revision"), (Long) row.getObject("last_evaluated_timestamp"), (Boolean) row.getObject("last_result"),
                (Long) row.getObject("last_triggered_timestamp"), row.getBoolean("triggered_once"),
                row.getBoolean("notify_on_baseline"), target.exitPlan()), target.alertId(), assetId, target.interval().name())
                .stream().findFirst().orElse(null);
        // The stock stopped being covered since the targets were read.
        if (current == null) return 0;
        List<Candle> candles = data.candles();
        if (candles.size() < 2) {
            saveState(current, assetId, null, false, "INSUFFICIENT_HISTORY", "Not enough completed candles are stored yet.",
                    current.notifyOnBaseline() && current.stateRevision() == current.revision());
            return 0;
        }
        CustomAlertEvaluator.Facts ownerFacts = data.forOwner(owner);
        int last = candles.size() - 1;
        if (current.needsBaseline() && data.longerOutdated(definition)) {
            // A baseline read from an old week would report a match that is long over, or miss one that is there.
            saveState(current, assetId, null, false, "INSUFFICIENT_HISTORY", "The weekly or monthly candles are not up to date yet.",
                    current.notifyOnBaseline() && current.stateRevision() == current.revision());
            return 0;
        }
        if (current.needsBaseline()) {
            Result result = CustomAlertEvaluator.evaluate(definition, ownerFacts, last);
            int triggered = 0;
            if (result.matched() && current.notifyOnBaseline() && current.stateRevision() == current.revision()) {
                triggered = record(data, current, definition, result, last, "MATCHED_ON_APPLY") ? 1 : 0;
            }
            saveBaseline(current, assetId, candles.get(last).getTimestamp(), result, triggered > 0, progress(definition, result));
            return triggered;
        }
        int start = firstNewCandle(candles, current.lastEvaluated());
        if (start < 0) return 0;
        // Earlier candles read waves as their own counts showed them (the state may have moved since the targets were read).
        if (start < last) data.needEarlierCandles();
        boolean previous = Boolean.TRUE.equals(current.lastResult());
        Long lastTriggered = current.lastTriggered();
        boolean once = current.triggeredOnce();
        int triggered = 0;
        Result result = null;
        for (int index = start; index <= last; index++) {
            result = CustomAlertEvaluator.evaluate(definition, ownerFacts, index);
            if (!result.applicable()) {
                previous = false;
                continue;
            }
            boolean fire = switch (current.triggerMode()) {
                case "EVERY_CANDLE" -> result.matched();
                case "ONCE" -> result.matched() && !previous && !once;
                default -> result.matched() && !previous;
            };
            if (fire && lastTriggered != null && current.quietCandles() > 0
                    && candlesSince(candles, lastTriggered, index) <= current.quietCandles()) {
                fire = false;
            }
            if (fire && record(data, current, definition, result, index, "TRIGGERED")) {
                triggered++;
                lastTriggered = candles.get(index).getTimestamp();
                if ("ONCE".equals(current.triggerMode())) once = true;
            }
            previous = result.matched();
        }
        String status = result != null && !result.applicable() ? "SKIPPED" : "OK";
        db.update("""
                update custom_alert_states set last_evaluated_timestamp = ?, last_result = ?, status = ?, status_detail = ?,
                       last_triggered_timestamp = ?, triggered_once = ?, progress = ?, updated_at = current_timestamp
                where alert_id = ? and stock_asset_id = ? and interval = ?
                """, candles.get(last).getTimestamp(), previous, status,
                "SKIPPED".equals(status) ? "A condition does not apply to this instrument." : null,
                lastTriggered, once, progress(definition, result), current.alertId(), assetId, current.interval().name());
        return triggered;
    }

    /**
     * How far the furthest sequence got on the latest candle when the rule does not match, as JSON ({@code done},
     * {@code steps}, {@code candlesLeft} when the next step's allowance is still running); null when none is under way.
     */
    private String progress(CustomAlertDefinition definition, Result result) {
        if (result == null || result.matched() || !result.applicable()) return null;
        ObjectNode furthest = null;
        for (int index = 0; index < result.groups().size(); index++) {
            Map<String, Object> facts = result.groups().get(index).facts();
            if (!(facts.get("done") instanceof Integer done) || done < 1) continue;
            if (furthest != null && furthest.path("done").asInt() >= done) continue;
            furthest = json.createObjectNode();
            furthest.put("done", done);
            furthest.put("steps", definition.groups().get(index).conditions().size());
            if (facts.get("candlesLeft") instanceof Integer left) furthest.put("candlesLeft", left);
        }
        return furthest == null ? null : furthest.toString();
    }

    private static int candlesSince(List<Candle> candles, long timestamp, int index) {
        int count = 0;
        for (int at = index; at >= 0 && candles.get(at).getTimestamp() > timestamp; at--) count++;
        return count;
    }

    private void saveBaseline(Target target, long assetId, long candle, Result result, boolean triggered, String progress) {
        String status = result.applicable() ? "OK" : "SKIPPED";
        db.update("""
                update custom_alert_states set revision = ?, last_evaluated_timestamp = ?, last_result = ?, status = ?,
                       status_detail = ?, last_triggered_timestamp = case when ? then ? else null end, triggered_once = ?,
                       notify_on_baseline = false, progress = ?, updated_at = current_timestamp
                where alert_id = ? and stock_asset_id = ? and interval = ?
                """, target.revision(), candle, result.matched(), status,
                result.applicable() ? null : "A condition does not apply to this instrument.",
                triggered, candle, triggered && "ONCE".equals(target.triggerMode()), progress, target.alertId(), assetId,
                target.interval().name());
    }

    private void saveState(Target target, long assetId, Long candle, boolean result, String status, String detail, boolean keepNotify) {
        db.update("""
                insert into custom_alert_states (alert_id, stock_asset_id, interval, revision, last_evaluated_timestamp, last_result,
                                                 status, status_detail, notify_on_baseline)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (alert_id, stock_asset_id, interval) do update set revision = excluded.revision,
                    last_evaluated_timestamp = excluded.last_evaluated_timestamp,
                    last_result = excluded.last_result, status = excluded.status, status_detail = excluded.status_detail,
                    notify_on_baseline = excluded.notify_on_baseline, progress = null, updated_at = current_timestamp
                """, target.alertId(), assetId, target.interval().name(), target.revision(), candle, result, status, detail, keepNotify);
    }

    /** Stores a trigger once per alert, stock, interval and candle; true when it is new. */
    private boolean record(CustomAlertFactsLoader.StockData data, Target target, CustomAlertDefinition definition, Result result,
                           int index, String kind) {
        Candle candle = data.candles().get(index);
        ObjectNode evidence = json.createObjectNode();
        evidence.put("candle", candle.getTimestamp());
        evidence.put("close", candle.getClosePrice());
        evidence.set("definition", definition.toJson());
        ArrayNode conditions = evidence.putArray("conditions");
        for (var condition : result.conditions()) {
            ObjectNode node = conditions.addObject();
            node.put("id", condition.id());
            node.put("kind", condition.kind());
            node.put("passed", condition.passed());
            node.put("applicable", condition.applicable());
            node.set("facts", json.valueToTree(condition.facts()));
        }
        // Sequences also say when they completed.
        ArrayNode groups = null;
        for (var group : result.groups()) {
            if (group.facts().isEmpty()) continue;
            if (groups == null) groups = evidence.putArray("groups");
            ObjectNode node = groups.addObject();
            node.put("id", group.id());
            node.put("passed", group.passed());
            node.set("facts", json.valueToTree(group.facts()));
        }
        List<Long> inserted = db.queryForList("""
                insert into custom_alert_events (alert_id, stock_asset_id, interval, candle_timestamp, kind, close_price, revision,
                                                 rule_text, evidence, matched_conditions, total_conditions, outcome_candles, email_status)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (alert_id, stock_asset_id, interval, candle_timestamp) do nothing returning id
                """, Long.class, target.alertId(), data.asset().getId(), target.interval().name(), candle.getTimestamp(), kind,
                candle.getClosePrice(),
                target.revision(), CustomAlertText.rule(definition, catalog), json.writeValueAsString(evidence),
                result.matchedConditions(), result.totalConditions(), target.outcomeCandles(),
                target.emailEnabled() ? "PENDING" : "NONE");
        if (inserted.isEmpty()) return false;
        // With a trade plan the trigger is also followed as a paper trade, announced at this close.
        if (tradePlans != null && target.exitPlan() != null) {
            tradePlans.open(inserted.getFirst(), target.exitPlan(), target.outcomeCandles(), data.candles(), index, target.interval());
        }
        db.update("update custom_alerts set last_triggered_at = current_timestamp where id = ?", target.alertId());
        log.info("Custom alert {} triggered for {} on {} candle {}", target.alertId(), data.asset().getTickerSymbol(), target.interval(),
                candle.getTimestamp());
        return true;
    }

    // ------------------------------------------------------------------ outcomes

    /**
     * Fills in the price change after each pending trigger of this stock as later candles complete, and moves the
     * trades of triggers with a trade plan on: filled at the next open, then followed to the stop, target or window end.
     */
    private void updateOutcomes(StockAsset asset, TimeInterval interval, CustomAlertFactsLoader.StockData loaded) {
        List<Object[]> pending = db.query("""
                select e.id, e.candle_timestamp, e.close_price, e.outcome_candles from custom_alert_events e
                where e.stock_asset_id = ? and e.interval = ? and e.outcome_status = 'PENDING' and e.deleted_at is null
                order by e.id limit 500
                """, (row, index) -> new Object[]{row.getLong(1), row.getLong(2), row.getDouble(3), row.getInt(4)},
                asset.getId(), interval.name());
        boolean trades = tradePlans != null && tradePlans.hasOpen(asset.getId(), interval);
        if (pending.isEmpty() && !trades) return;
        CustomAlertFactsLoader.StockData data = loaded != null ? loaded : facts.load(asset, interval, null);
        List<Candle> candles = data.candles();
        measure(pending, candles);
        if (trades) {
            try (var stage = org.example.stockwatch247.service.CheckTimings.enter("custom alerts: trade plans")) {
                tradePlans.advance(asset, interval, candles);
            }
        }
    }

    private void measure(List<Object[]> pending, List<Candle> candles) {
        if (pending.isEmpty()) return;
        Map<Long, Integer> indexByTime = new HashMap<>();
        for (int at = 0; at < candles.size(); at++) indexByTime.put(candles.get(at).getTimestamp(), at);
        for (Object[] event : pending) {
            Integer start = indexByTime.get((Long) event[1]);
            if (start == null) continue;
            double entry = (Double) event[2];
            int window = (Integer) event[3];
            ObjectNode returns = json.createObjectNode();
            for (int offset : FORWARD_CANDLES) {
                if (start + offset < candles.size()) returns.put(String.valueOf(offset), change(entry, candles.get(start + offset).getClosePrice()));
            }
            int available = candles.size() - 1 - start;
            Double outcome = available > 0 ? change(entry, candles.get(Math.min(start + window, candles.size() - 1)).getClosePrice()) : null;
            boolean complete = available >= window;
            db.update("update custom_alert_events set forward_returns = ?, outcome_return = ?, outcome_status = ? where id = ?",
                    returns.isEmpty() ? null : json.writeValueAsString(returns), outcome, complete ? "COMPLETE" : "PENDING", event[0]);
        }
    }

    private static double change(double entry, Double close) {
        if (close == null || entry == 0) return 0;
        return Math.round((close - entry) / entry * 100 * 100.0) / 100.0;
    }

    // ------------------------------------------------------------------ background baselines

    @Scheduled(fixedDelayString = "${custom-alerts.baseline-delay-ms:5000}", initialDelayString = "${custom-alerts.baseline-initial-delay-ms:20000}")
    public void dispatchBaselines() {
        if (!scheduleEnabled || dispatcher == null) return;
        dispatcher.submit("custom-alerts", this::establishBaselines);
    }

    /** A saved alert gets its baselines as soon as the save is committed, not at the next tick. */
    @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
    public void onAlertsChanged(CustomAlertsChanged changed) {
        dispatchBaselines();
    }

    /**
     * Sets baselines for stocks newly covered by an alert (or after a rule change) from stored candles, so
     * the alert can say which stocks match right away. Stocks with no stored history wait for their check.
     * Works back to back, newest change first, until nothing is waiting or the run's time is up; a stock that
     * could not be handled is not taken again in the same run, so it cannot hold up the others.
     */
    public int establishBaselines() {
        long deadline = System.nanoTime() + baselineSliceMillis * 1_000_000L;
        java.util.Set<String> seen = new java.util.HashSet<>();
        int handled = 0;
        while (System.nanoTime() < deadline) {
            List<Object[]> pending = db.query("""
                    select t.stock_asset_id, i.interval from custom_alert_effective_targets t
                    join custom_alerts a on a.id = t.alert_id
                    cross join unnest(a.intervals) i(interval)
                    left join custom_alert_states s on s.alert_id = t.alert_id and s.stock_asset_id = t.stock_asset_id
                        and s.interval = i.interval
                    where a.active and (s.alert_id is null or s.revision <> a.revision
                        or (s.last_evaluated_timestamp is null and s.updated_at < current_timestamp - interval '6 hours')
                        or (s.last_evaluated_timestamp is null and s.status = 'OK'))
                    group by t.stock_asset_id, i.interval order by max(a.updated_at) desc, min(t.alert_id), t.stock_asset_id limit ?
                    """, (row, index) -> new Object[]{row.getLong(1), row.getString(2)}, 20 + seen.size()).stream()
                    .filter(item -> !seen.contains(item[0] + ":" + item[1])).toList();
            if (pending.isEmpty()) break;
            pending.forEach(item -> seen.add(item[0] + ":" + item[1]));
            handled += baselineBatch(pending, deadline);
        }
        return handled;
    }

    /**
     * Baselines for a batch of stocks. Each stock is independent (its own data, its own state rows), so on a machine
     * with cores to spare several are set at once ({@code custom-alerts.baseline-threads}; one on small machines).
     */
    private int baselineBatch(List<Object[]> pending, long deadline) {
        // A caller inside a transaction stays on its thread: other threads would not see its uncommitted work.
        if (baselineThreads <= 1 || pending.size() == 1
                || org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            int handled = 0;
            for (Object[] item : pending) {
                handled += baseline((Long) item[0], TimeInterval.valueOf((String) item[1]));
                if (System.nanoTime() >= deadline) break;
            }
            return handled;
        }
        List<java.util.concurrent.Future<Integer>> running = new ArrayList<>();
        for (Object[] item : pending) {
            running.add(baselineWorkers().submit(() -> System.nanoTime() >= deadline ? 0
                    : baseline((Long) item[0], TimeInterval.valueOf((String) item[1]))));
        }
        int handled = 0;
        for (var future : running) {
            try {
                handled += future.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException runtime
                        && org.example.stockwatch247.service.InfrastructureRecovery.isDatabaseUnavailable(runtime)) throw runtime;
                log.warn("Custom alert baseline failed", failure.getCause());
            }
        }
        return handled;
    }

    private java.util.concurrent.ExecutorService baselineWorkers;

    private synchronized java.util.concurrent.ExecutorService baselineWorkers() {
        if (baselineWorkers == null) {
            baselineWorkers = java.util.concurrent.Executors.newFixedThreadPool(baselineThreads,
                    Thread.ofPlatform().daemon(true).name("custom-alert-baseline-", 0).factory());
        }
        return baselineWorkers;
    }

    @jakarta.annotation.PreDestroy
    synchronized void stopBaselineWorkers() {
        if (baselineWorkers != null) baselineWorkers.shutdownNow();
    }

    private int baseline(long assetId, TimeInterval interval) {
        StockAsset asset = assets.findById(assetId).orElse(null);
        if (asset == null) return 0;
        List<Target> targets = targets(asset.getId(), interval, null).stream().filter(Target::needsBaseline).toList();
        if (targets.isEmpty()) return 0;
        try {
            CustomAlertFactsLoader.StockData data = facts.load(asset, interval, null);
            // Nobody may have opened the stock on weekly or monthly candles for months.
            if (!data.candles().isEmpty()) refreshHigherTimeframes(asset.getTickerSymbol(), targets, data.candles().getLast().getTimestamp());
            evaluateTargets(data, targets, true);
        } catch (RuntimeException failure) {
            log.warn("Custom alert baselines failed for {} {}", asset.getTickerSymbol(), interval, failure);
            // Retried after a pause, so one broken stock cannot hold up the others.
            targets.forEach(target -> saveState(target, asset.getId(), null, false, "FAILED",
                    "The stock could not be checked yet.", target.notifyOnBaseline()));
        }
        return targets.size();
    }

    // ------------------------------------------------------------------ email

    @Scheduled(fixedDelayString = "${custom-alerts.email-delay-ms:60000}", initialDelayString = "${custom-alerts.email-initial-delay-ms:45000}")
    public void dispatchEmails() {
        if (!scheduleEnabled || dispatcher == null) return;
        // Its own queue: a batch of baselines for a large watchlist can take a minute.
        dispatcher.submit("custom-alert-email", this::sendPendingEmails);
    }

    /**
     * One email per alert for the triggers of one check: an alert covering a large watchlist can trigger for
     * many stocks at once. Triggers wait until no new one arrived for {@code quietMinutes}, then go together.
     */
    public int sendPendingEmails() {
        return sendPendingEmails(3);
    }

    int sendPendingEmails(int quietMinutes) {
        List<Long> alerts = db.queryForList("""
                select alert_id from custom_alert_events where email_status = 'PENDING' and deleted_at is null
                group by alert_id having max(created_at) <= current_timestamp - (? * interval '1 minute') order by alert_id limit 50
                """, Long.class, quietMinutes);
        int sent = 0;
        for (long alertId : alerts) {
            try {
                Boolean queued = transactions.execute(status -> sendDigest(alertId));
                if (Boolean.TRUE.equals(queued)) sent++;
            } catch (RuntimeException failure) {
                log.warn("Custom alert {} email could not be queued", alertId, failure);
            }
        }
        return sent;
    }

    private boolean sendDigest(long alertId) {
        Map<String, Object> alert = db.queryForMap("select user_id, name, email_enabled from custom_alerts where id = ?", alertId);
        List<Map<String, Object>> events = db.queryForList("""
                select e.id, e.interval, e.candle_timestamp, e.close_price, e.matched_conditions, e.total_conditions, e.evidence,
                       e.rule_text, s.ticker_symbol, s.company_name, p.spec plan_spec, p.side plan_side, p.status plan_status,
                       p.reason plan_reason, p.horizon_candles plan_horizon, p.planned_entry, p.planned_stop, p.planned_target,
                       p.uncapped_target_price plan_uncapped, p.reward_risk plan_reward_risk, p.qualified plan_qualified,
                       p.qualification plan_qualification
                from custom_alert_events e join stock_assets s on s.id = e.stock_asset_id
                left join custom_alert_trade_plans p on p.event_id = e.id
                where e.alert_id = ? and e.email_status = 'PENDING' and e.deleted_at is null
                order by s.ticker_symbol, array_position(array['DAILY', 'WEEKLY', 'MONTHLY']::varchar[], e.interval),
                         e.candle_timestamp desc for update of e skip locked
                """, alertId);
        if (events.isEmpty()) return false;
        if (tradePlans != null) {
            events = events.stream().map(event -> {
                Map<String, Object> withPlan = new HashMap<>(event);
                withPlan.put("plan", tradePlans.plan((String) event.get("plan_spec")));
                return withPlan;
            }).toList();
        }
        Long[] ids = events.stream().map(row -> ((Number) row.get("id")).longValue()).toArray(Long[]::new);
        User owner = users.findById(((Number) alert.get("user_id")).longValue()).orElse(null);
        // The alert's own switch is "Notify me": it covers email and the account's alert channels. The account's
        // email choices then decide the email only.
        boolean notify = owner != null && Boolean.TRUE.equals(alert.get("email_enabled")) && notifications != null;
        boolean allowed = notify && (preferences == null || preferences.allowsCustomAlertEmail(owner));
        boolean channel = notify && notifications.customAlertChannelsWanted(owner);
        boolean sent = false;
        if (allowed || channel) {
            String name = (String) alert.get("name");
            // A check that caught up on missed candles can bring several triggers for one stock.
            long stocks = events.stream().map(row -> row.get("ticker_symbol")).distinct().count();
            String subject = stocks == 1
                    ? "Custom alert: " + name + " for " + events.getFirst().get("ticker_symbol")
                    : "Custom alert: " + name + " for " + stocks + " stocks";
            String body = digestBody(name, events);
            String path = events.size() == 1 ? "/custom-alerts/triggers/" + ids[0] : "/custom-alerts/" + alertId;
            String key = "custom-alert:" + alertId + ":" + ids[ids.length - 1];
            if (channel) sent = notifications.sendCustomAlertToChannels(owner, subject, body, path, key, ids[ids.length - 1],
                    direction(events), stocks == 1 ? planFacts(events.getFirst()) : Map.of());
            if (allowed) sent |= notifications.sendCustomAlertEmail(owner, subject, body, path, key);
        }
        boolean queued = sent;
        db.update(connection -> {
            var statement = connection.prepareStatement("""
                    update custom_alert_events set email_status = ?, email_queued_at = case when ? then current_timestamp else null end
                    where id = any(?)
                    """);
            statement.setString(1, queued ? "QUEUED" : "SKIPPED");
            statement.setBoolean(2, queued);
            statement.setArray(3, connection.createArrayOf("bigint", ids));
            return statement;
        });
        return queued;
    }

    /**
     * The channels' direction: the side every trigger's trade plan shares, so a channel taking buys only skips short
     * plans. Null when any trigger has no plan or the sides differ: such a digest goes to every channel, as before.
     */
    static String direction(List<Map<String, Object>> events) {
        java.util.Set<Object> sides = new java.util.HashSet<>();
        for (Map<String, Object> event : events) sides.add(event.get("plan_side"));
        return sides.size() == 1 && sides.iterator().next() instanceof String side ? side : null;
    }

    /**
     * A single stock's plan as structured facts for webhooks. None of the names is one {@code ChannelText.tradeFields}
     * prints, so no channel shows the trigger close labelled as an entry: the entry is the next open.
     */
    static Map<String, Object> planFacts(Map<String, Object> event) {
        if (!(event.get("plan") instanceof org.example.stockwatch247.service.ExitPlan plan)) return Map.of();
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("planSide", plan.side().name());
        facts.put("planStopRule", plan.stop().code());
        facts.put("planTargetRule", plan.target().code());
        if (event.get("planned_stop") instanceof Number stop) facts.put("planStopAtClose", stop.doubleValue());
        if (event.get("planned_target") instanceof Number target) facts.put("planTarget", target.doubleValue());
        if (event.get("plan_qualified") instanceof Boolean qualified) facts.put("planQualified", qualified);
        if (event.get("plan_status") instanceof String status) facts.put("planStatus", status);
        facts.put("entryReference", "NEXT_OPEN");
        if (event.get("plan_horizon") instanceof Number horizon) facts.put("horizonCandles", horizon.intValue());
        return facts;
    }

    /**
     * A trigger's trade plan in plain lines for the email and the channels: the side, the stop as a rule with its level
     * at the trigger close as an example (the trade enters at the next open), the target and whether it qualified.
     */
    static List<String> planLines(Map<String, Object> event) {
        if (!(event.get("plan") instanceof org.example.stockwatch247.service.ExitPlan plan)) return List.of();
        boolean buy = plan.side() == org.example.stockwatch247.service.ExitPlan.Side.LONG;
        List<String> lines = new ArrayList<>();
        lines.add(buy ? "Trade plan: buy at the next open" : "Trade plan: sell short at the next open");
        if ("UNAVAILABLE".equals(event.get("plan_status"))) {
            lines.add(switch (String.valueOf(event.get("plan_reason"))) {
                case "NO_ATR_HISTORY" -> "No trade for this trigger: not enough history for the 14-candle ATR.";
                case "NO_POSITIVE_TARGET" -> "No trade for this trigger: the target would be below zero.";
                case "INVALID_STOP" -> "No trade for this trigger: the stop would be below zero.";
                default -> "No trade for this trigger: the candles for the stop are incomplete.";
            });
            return lines;
        }
        String stop = event.get("planned_stop") instanceof Number value ? CustomAlertText.number(value.doubleValue()) : "?";
        String close = event.get("planned_entry") instanceof Number value ? CustomAlertText.number(value.doubleValue()) : "?";
        lines.add(switch (plan.stop()) {
            case org.example.stockwatch247.service.ExitPlan.AtrStop atr -> (buy ? "Stop: {0} × ATR below the entry ({1} if it opens at {2})"
                    : "Stop: {0} × ATR above the entry ({1} if it opens at {2})")
                    .replace("{0}", CustomAlertText.number(atr.multiple())).replace("{1}", stop).replace("{2}", close);
            case org.example.stockwatch247.service.ExitPlan.PercentStop percent -> (buy ? "Stop: {0}% below the entry ({1} if it opens at {2})"
                    : "Stop: {0}% above the entry ({1} if it opens at {2})")
                    .replace("{0}", CustomAlertText.number(percent.percent())).replace("{1}", stop).replace("{2}", close);
            case org.example.stockwatch247.service.ExitPlan.StructureStop structure -> (buy ? "Stop: below the lowest low of the last {0} candles ({1})"
                    : "Stop: above the highest high of the last {0} candles ({1})")
                    .replace("{0}", String.valueOf(structure.candles())).replace("{1}", stop);
        });
        if (plan.target() instanceof org.example.stockwatch247.service.ExitPlan.RewardRiskTarget rr) {
            String target = event.get("planned_target") instanceof Number value ? CustomAlertText.number(value.doubleValue()) : "?";
            if (event.get("plan_uncapped") instanceof Number) {
                String reward = event.get("plan_reward_risk") instanceof Number value ? CustomAlertText.number(Math.round(value.doubleValue() * 100) / 100.0) : "?";
                lines.add((buy ? "Target: {0}, capped by a nearer resistance ({1} R)" : "Target: {0}, capped by a nearer support ({1} R)")
                        .replace("{0}", target).replace("{1}", reward));
            } else {
                lines.add("Target: {0} R ({1} if it opens at {2})".replace("{0}", CustomAlertText.number(rr.multiple()))
                        .replace("{1}", target).replace("{2}", close));
            }
        } else {
            int horizon = event.get("plan_horizon") instanceof Number value ? value.intValue() : 0;
            lines.add("Target: none, the trade closes at the close of candle {0} after the trigger".replace("{0}", String.valueOf(horizon)));
        }
        lines.add(switch (String.valueOf(event.get("plan_qualification"))) {
            case "QUALIFIED" -> "Within the interval's risk limits.";
            case "TOO_CLOSE" -> "Projection only: the stop is closer than one price increment.";
            case "NO_ATR" -> "Projection only: not enough history for the 14-candle ATR.";
            case "RISK_PERCENT" -> "Projection only: the stop is further away than the interval's percent limit.";
            case "RISK_ATR" -> "Projection only: the stop is further away than the interval's ATR limit.";
            default -> "Projection only: the capped target is below the reward/risk you chose.";
        });
        return lines;
    }

    static String digestBody(String name, List<Map<String, Object>> events) {
        // An alert checked on several intervals can bring triggers of each: the interval then shows per stock.
        List<TimeInterval> intervals = events.stream().map(event -> TimeInterval.valueOf((String) event.get("interval")))
                .distinct().sorted().toList();
        boolean mixed = intervals.size() > 1;
        StringBuilder body = new StringBuilder()
                .append("Custom alert: ").append(name).append('\n')
                .append(mixed ? "Intervals: " : "Interval: ")
                .append(String.join(", ", intervals.stream().map(TimeInterval::analysisLabel).toList())).append('\n');
        String rule = (String) events.getFirst().get("rule_text");
        body.append('\n').append("Rule:").append('\n').append(rule).append('\n').append('\n');
        // Events arrive by stock and interval, newest candle first: each shows its latest trigger in full and the
        // dates of earlier ones (a check that caught up on missed candles).
        Map<Object, List<Map<String, Object>>> byStock = new LinkedHashMap<>();
        for (Map<String, Object> event : events) {
            byStock.computeIfAbsent(event.get("ticker_symbol") + ":" + event.get("interval"), key -> new ArrayList<>()).add(event);
        }
        int shown = 0;
        for (List<Map<String, Object>> triggers : byStock.values()) {
            if (shown++ == 25) {
                body.append("And ").append(byStock.size() - 25).append(" more").append('\n');
                break;
            }
            Map<String, Object> latest = triggers.getFirst();
            String symbol = (String) latest.get("ticker_symbol");
            String company = (String) latest.get("company_name");
            body.append(symbol);
            if (company != null && !company.isBlank() && !company.equalsIgnoreCase(symbol)) body.append(" · ").append(company);
            if (mixed) body.append(" · ").append(TimeInterval.valueOf((String) latest.get("interval")).analysisLabel());
            body.append('\n')
                    .append("Completed candle: ").append(emailDate(latest)).append('\n')
                    .append("Close: ").append(CustomAlertText.number(((Number) latest.get("close_price")).doubleValue())).append('\n')
                    .append("Conditions met: ").append(latest.get("matched_conditions")).append(" of ").append(latest.get("total_conditions"))
                    .append('\n');
            longerCandleLines(latest).forEach(line -> body.append(line).append('\n'));
            waveLines(latest).forEach(line -> body.append(line).append('\n'));
            divergenceLines(latest).forEach(line -> body.append(line).append('\n'));
            planLines(latest).forEach(line -> body.append(line).append('\n'));
            if (triggers.size() > 1) {
                List<String> dates = triggers.subList(1, Math.min(triggers.size(), 9)).stream().map(CustomAlertEngine::emailDate).toList();
                body.append("Earlier triggers (").append(triggers.size() - 1).append("): ").append(String.join(", ", dates))
                        .append(triggers.size() > 9 ? ", …" : "").append('\n');
            }
            body.append('\n');
        }
        body.append("Informational only, not financial advice.");
        return body.toString();
    }

    private static String emailDate(Map<String, Object> event) {
        return emailDate(((Number) event.get("candle_timestamp")).longValue());
    }

    private static String emailDate(long candle) {
        return EMAIL_DATE.format(LocalDate.ofInstant(Instant.ofEpochSecond(candle), ZoneOffset.UTC));
    }

    private static final tools.jackson.databind.json.JsonMapper EVIDENCE = tools.jackson.databind.json.JsonMapper.builder().build();

    /** The weekly and monthly candles that conditions of the trigger read: "Weekly candle read: 14 Dec 2026". */
    static List<String> longerCandleLines(Map<String, Object> event) {
        java.util.Set<String> lines = new java.util.LinkedHashSet<>();
        for (JsonNode facts : evidenceFacts(event, "\"timeframe\"", null)) {
            if (!facts.path("candle").isNumber()) continue;
            String timeframe = facts.path("timeframe").asString("");
            if (!CustomAlertDefinition.TIMEFRAMES.containsKey(timeframe)) continue;
            lines.add(("1wk".equals(timeframe) ? "Weekly" : "Monthly") + " candle read: " + emailDate(facts.path("candle").asLong()));
        }
        return List.copyOf(lines);
    }

    /** Each Elliott wave under way the trigger met: "Bullish wave III under way since 5 Oct 2026". */
    static List<String> waveLines(Map<String, Object> event) {
        List<String> lines = new ArrayList<>();
        for (JsonNode facts : evidenceFacts(event, "\"startType\"", "PATTERN")) {
            if (facts.path("negated").asBoolean(false) || !facts.path("startType").isString() || !facts.path("anchorAt").isNumber()) continue;
            lines.add((facts.path("bullish").asBoolean(true) ? "Bullish " : "Bearish ") + CustomAlertText.waveName(facts.path("type").asString(""))
                    + " under way since " + emailDate(facts.path("anchorAt").asLong()));
        }
        return lines;
    }

    /** What was found for the conditions of a trigger that were met, of one {@code kind} (null: any), when its evidence mentions {@code marker}. */
    private static List<JsonNode> evidenceFacts(Map<String, Object> event, String marker, String kind) {
        Object raw = event.get("evidence");
        if (raw == null || !String.valueOf(raw).contains(marker)) return List.of();
        List<JsonNode> found = new ArrayList<>();
        try {
            for (JsonNode condition : EVIDENCE.readTree(String.valueOf(raw)).path("conditions")) {
                if (!condition.path("passed").asBoolean(false) || kind != null && !kind.equals(condition.path("kind").asString(""))) continue;
                found.add(condition.path("facts"));
            }
        } catch (RuntimeException unreadable) {
            return List.of();
        }
        return found;
    }

    /**
     * Each divergence the trigger met, in plain lines: "Bullish regular divergence", "Lows: 50 on 3 Mar 2026, then 48.1
     * on 2 Apr 2026", "RSI: 27.4, then 34.9", "Confirmed on 7 Apr 2026: close above 49.2". Nothing for other triggers.
     */
    static List<String> divergenceLines(Map<String, Object> event) {
        Object raw = event.get("evidence");
        if (raw == null || !String.valueOf(raw).contains("\"DIVERGENCE\"")) return List.of();
        List<String> lines = new ArrayList<>();
        try {
            for (JsonNode condition : EVIDENCE.readTree(String.valueOf(raw)).path("conditions")) {
                JsonNode facts = condition.path("facts");
                if (!"DIVERGENCE".equals(condition.path("kind").asString("")) || !condition.path("passed").asBoolean(false)
                        || facts.path("negated").asBoolean(false) || !facts.path("first").isObject()) continue;
                boolean bullish = facts.path("bullish").asBoolean(true);
                lines.add((bullish ? "Bullish " : "Bearish ") + facts.path("type").asString("REGULAR").toLowerCase(Locale.ROOT)
                        + " divergence");
                JsonNode first = facts.path("first");
                JsonNode second = facts.path("second");
                lines.add((bullish ? "Lows: " : "Highs: ") + CustomAlertText.number(first.path("price").asDouble()) + " on "
                        + emailDate(first.path("at").asLong()) + ", then " + CustomAlertText.number(second.path("price").asDouble()) + " on "
                        + emailDate(second.path("at").asLong()));
                lines.add("RSI: " + reading(first.path("rsi").asDouble()) + ", then " + reading(second.path("rsi").asDouble()));
                if (facts.path("confirmedAt").isNumber() && facts.path("level").isNumber()) {
                    lines.add("Confirmed on " + emailDate(facts.path("confirmedAt").asLong()) + (bullish ? ": close above " : ": close below ")
                            + CustomAlertText.number(facts.path("level").asDouble()));
                }
            }
        } catch (RuntimeException unreadable) {
            return List.of();
        }
        return lines;
    }

    /** An RSI reading to one decimal, as charts show it. */
    private static String reading(double value) {
        return CustomAlertText.number(Math.round(value * 10) / 10.0);
    }
}
